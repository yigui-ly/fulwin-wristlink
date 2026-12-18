package io.github.yigui.fulwin.wristlink

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

enum class AuthStage { START, LOGIN, CAR_PICKER, COCKPIT }

data class SessionUiModel(
    val stage: AuthStage = AuthStage.COCKPIT,
    val busy: Boolean = false,
    val submittingCommand: Boolean = false,
    val demo: Boolean = false,
    val loggedIn: Boolean = false,
    val offlineBleMode: Boolean = true,
    val accountScope: String = "",
    val cars: List<CloudCar> = emptyList(),
    val selectedCar: CloudCar? = null,
    val snapshot: CloudSnapshot? = null,
    val pending: Boolean = false,
    val canQueryReceipt: Boolean = false,
    val pendingLabel: String = "",
    val autoPolling: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val lastConfirmedAction: CloudAction? = null,
    val lastConfirmedSeq: Long = 0L
) {
    override fun toString(): String {
        val maskedScope = when {
            accountScope.isBlank() -> ""
            accountScope == "demo" -> "demo"
            else -> "••••${accountScope.takeLast(4)}"
        }
        return "SessionUiModel(stage=$stage, busy=$busy, demo=$demo, loggedIn=$loggedIn, offlineBle=$offlineBleMode, account=$maskedScope, cars=${cars.size}, selected=$selectedCar, pending=$pending)"
    }
}

/** UI entry points run on the main thread. Remove listeners and clear onNotice on detach. */
object WatchCloudSession {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val listeners = mutableSetOf<(SessionUiModel) -> Unit>()
    private lateinit var app: Context
    // Only accessed on the worker.
    private var service: WatchCloud? = null
    private var pendingAction: CloudAction? = null
    private var initialized = false
    private var lastFetchWallMs = 0L
    private var followUpToken = 0L
    private var followUpBaseEpochMs: Long? = null
    private val followUpRunnables = mutableListOf<Runnable>()
    private var receiptPollToken = 0L
    private var receiptPollRunnable: Runnable? = null
    private val receiptPollDelaysMs = longArrayOf(1_500L, 2_000L, 2_500L, 3_000L, 4_000L, 5_000L)
    @Volatile var digitalKeyCredentials: DigitalKeySessionCredentials? = null
        private set
    @Volatile var state = SessionUiModel()
        private set
    var onNotice: ((text: String, isError: Boolean, isSuccess: Boolean) -> Unit)? = null

    fun addListener(listener: (SessionUiModel) -> Unit) {
        listeners.add(listener)
        listener(state)
    }

    fun removeListener(listener: (SessionUiModel) -> Unit) {
        listeners.remove(listener)
    }

    private fun publish(value: SessionUiModel) {
        state = value
        listeners.toList().forEach { it(value) }
    }

    private class Operation(val cloud: WatchCloud, var model: SessionUiModel) {
        var message: String? = null
        var success = false
        var failedReceipt = false

        fun loadVehicles() {
            model = model.copy(stage = AuthStage.CAR_PICKER, selectedCar = null, snapshot = null, cars = emptyList())
            val cars = cloud.vehicles().toList()
            model = model.copy(cars = cars)
            val chosen = cars.singleOrNull() ?: cars.find { it.vin == cloud.lastSelectedVin }
            if (chosen != null) select(chosen)
        }

        fun select(car: CloudCar) {
            val current = model.cars.find { it.vin == car.vin } ?: throw CloudProblem("请重新选择车辆。")
            val snapshot = cloud.snapshot(current)
            lastFetchWallMs = System.currentTimeMillis()
            model = model.copy(stage = AuthStage.COCKPIT, selectedCar = current, snapshot = snapshot)
        }

        fun refresh() {
            val car = model.selectedCar ?: throw CloudProblem("请先选择车辆。")
            val snapshot = cloud.snapshot(car)
            lastFetchWallMs = System.currentTimeMillis()
            model = model.copy(snapshot = snapshot)
        }
    }

    private fun runOperation(
        silent: Boolean = false,
        submittingCommand: Boolean = false,
        completed: (() -> Unit)? = null,
        execute: Operation.() -> Unit
    ) {
        if (state.busy) {
            if (!silent) onNotice?.invoke("正在处理上一项操作，请稍候。", false, false)
            return
        }
        val initial = state.copy(errorMessage = null, statusMessage = null)
        publish(initial.copy(busy = true, submittingCommand = submittingCommand))
        worker.execute {
            var op: Operation? = null
            var error: String? = null
            try {
                val cloud = service ?: WatchCloud(app).also { service = it }
                op = Operation(cloud, initial)
                op.execute()
            } catch (failure: Exception) {
                error = (failure as? CloudProblem)?.message ?: "无法读取或更新云控会话，请解锁手表后重试。"
            }
            val cloud = service
            val ready = cloud != null
            val isLoggedIn = cloud?.loggedIn == true
            val base = (op?.model ?: initial).let { model ->
                when {
                    !isLoggedIn && model.stage == AuthStage.CAR_PICKER -> SessionUiModel()
                    isLoggedIn && model.stage in setOf(AuthStage.START, AuthStage.LOGIN) -> model.copy(stage = AuthStage.CAR_PICKER)
                    else -> model
                }
            }.copy(
                demo = cloud?.demo == true,
                loggedIn = isLoggedIn,
                offlineBleMode = !isLoggedIn || ((op?.model ?: initial).let { it.stage == AuthStage.COCKPIT && it.selectedCar == null }),
                accountScope = cloud?.accountScope.orEmpty(),
                statusMessage = op?.message,
            )
            digitalKeyCredentials = if (cloud?.loggedIn == true && !cloud.demo) {
                runCatching { cloud.digitalKeyCredentials() }.getOrNull()
            } else {
                null
            }
            val next = try {
                base.copy(pending = cloud?.pending == true, canQueryReceipt = cloud?.canQueryReceipt == true,
                    pendingLabel = cloud?.pendingLabel.orEmpty(), errorMessage = error)
            } catch (_: Exception) {
                error = "无法读取本机待确认指令，请核对车辆状态。"
                base.copy(pending = true, canQueryReceipt = false, pendingLabel = "未知指令", errorMessage = error)
            }
            main.post {
                initialized = ready
                val published = if (error != null && next.autoPolling) next.copy(autoPolling = false) else next
                publish(published)
                op?.message?.let { onNotice?.invoke(it, op.failedReceipt, op.success) }
                if (error != null) {
                    if (!silent) onNotice?.invoke(error, true, false)
                } else completed?.invoke()
            }
        }
    }

    fun init(context: Context) {
        app = context.applicationContext
        if (!initialized && !state.busy) {
            runOperation(silent = true) {
                if (cloud.loggedIn) {
                    try {
                        loadVehicles()
                    } catch (_: Exception) {
                        // Offline or unreachable cloud must never block main cockpit / BLE channel.
                        model = model.copy(stage = AuthStage.COCKPIT, offlineBleMode = true)
                        message = "当前无网络，已进入蓝牙通道"
                    }
                } else {
                    model = model.copy(stage = AuthStage.COCKPIT, offlineBleMode = true)
                }
            }
        }
    }

    fun openLogin() {
        if (!state.busy && state.stage in setOf(AuthStage.START, AuthStage.COCKPIT)) {
            publish(state.copy(stage = AuthStage.LOGIN, errorMessage = null))
        }
    }

    fun enterOfflineCockpit() {
        if (!state.busy) {
            publish(state.copy(stage = AuthStage.COCKPIT, offlineBleMode = true, errorMessage = null))
        }
    }

    fun backToStart() {
        if (!state.busy && state.stage == AuthStage.LOGIN) {
            publish(state.copy(stage = AuthStage.COCKPIT, errorMessage = null))
        }
    }

    fun login(phone: String, password: String) = runOperation {
        cloud.login(phone, password)
        loadVehicles()
    }

    fun startDemo() = runOperation {
        cloud.useDemo()
        loadVehicles()
    }

    fun refreshVehicles() = runOperation { loadVehicles() }
    fun selectCar(car: CloudCar) {
        cancelFollowUpRefreshes()
        runOperation { select(car) }
    }

    fun openCarPicker() {
        cancelFollowUpRefreshes()
        if (!state.busy && state.stage == AuthStage.COCKPIT) publish(state.copy(stage = AuthStage.CAR_PICKER))
    }

    private fun cancelFollowUpRefreshes() {
        followUpToken++
        followUpBaseEpochMs = null
        followUpRunnables.forEach { main.removeCallbacks(it) }
        followUpRunnables.clear()
    }

    private fun scheduleFollowUpRefreshes(baseEpochMs: Long?, vin: String) {
        cancelFollowUpRefreshes()
        val token = followUpToken
        followUpBaseEpochMs = baseEpochMs
        for (delayMs in listOf(4_000L, 10_000L)) {
            val task = Runnable {
                if (token != followUpToken) return@Runnable
                val cur = state
                if (cur.stage != AuthStage.COCKPIT || cur.busy || cur.pending || cur.selectedCar?.vin != vin) return@Runnable
                val curEpoch = cur.snapshot?.reportEpochMs
                if (baseEpochMs != null && curEpoch != null && curEpoch > baseEpochMs) {
                    cancelFollowUpRefreshes()
                    return@Runnable
                }
                refreshSnapshot(silent = true)
            }
            followUpRunnables += task
            main.postDelayed(task, delayMs)
        }
    }

    fun refreshSnapshot(silent: Boolean = false) = runOperation(silent) {
        refresh()
        if (!silent) {
            message = "车况已刷新"
            success = true
        }
    }

    fun refreshIfStale(maxAgeMs: Long = 20_000L) {
        val cur = state
        if (cur.stage != AuthStage.COCKPIT || cur.busy || cur.pending || cur.selectedCar == null) return
        if (System.currentTimeMillis() - lastFetchWallMs >= maxAgeMs) {
            refreshSnapshot(silent = true)
        }
    }

    private fun cancelReceiptPolling() {
        receiptPollToken++
        receiptPollRunnable?.let { main.removeCallbacks(it) }
        receiptPollRunnable = null
    }

    private fun startAutoReceiptPoll(attempt: Int = 0) {
        cancelReceiptPolling()
        val token = receiptPollToken
        if (attempt >= receiptPollDelaysMs.size) {
            if (state.pending) {
                publish(state.copy(autoPolling = false))
                onNotice?.invoke("回执等待超时，请手动查询或核对车辆", false, false)
            }
            return
        }
        val task = Runnable {
            if (token != receiptPollToken) return@Runnable
            val cur = state
            if (!cur.pending || !cur.canQueryReceipt || cur.stage != AuthStage.COCKPIT) {
                if (cur.autoPolling) publish(cur.copy(autoPolling = false))
                return@Runnable
            }
            if (cur.busy) {
                startAutoReceiptPoll(attempt)
                return@Runnable
            }
            queryReceiptInternal(autoAttempt = attempt)
        }
        receiptPollRunnable = task
        main.postDelayed(task, receiptPollDelaysMs[attempt])
    }

    fun submitAction(action: CloudAction) {
        cancelFollowUpRefreshes()
        cancelReceiptPolling()
        runOperation(submittingCommand = true, completed = {
            if (state.pending && state.canQueryReceipt) {
                startAutoReceiptPoll(0)
            }
        }) {
            val car = model.selectedCar ?: throw CloudProblem("请先选择车辆。")
            if (cloud.pending) throw CloudProblem("已有待确认指令，请先核对原回执。")
            cloud.submit(car, action)
            pendingAction = action
            model = model.copy(autoPolling = cloud.canQueryReceipt)
            message = "${action.label}已发送，等待回执..."
        }
    }

    fun queryReceipt() = queryReceiptInternal(autoAttempt = null)

    private fun queryReceiptInternal(autoAttempt: Int?) {
        val isAuto = autoAttempt != null
        val preEpoch = state.snapshot?.reportEpochMs
        val targetVin = state.selectedCar?.vin
        var shouldFollowUp = false
        var stillPending = false
        runOperation(silent = isAuto, completed = {
            if (shouldFollowUp && targetVin != null) {
                cancelReceiptPolling()
                if (state.autoPolling) publish(state.copy(autoPolling = false))
                val postEpoch = state.snapshot?.reportEpochMs
                if (preEpoch == null || postEpoch == null || postEpoch <= preEpoch) {
                    scheduleFollowUpRefreshes(preEpoch, targetVin)
                }
            } else if (stillPending && isAuto) {
                startAutoReceiptPoll(autoAttempt + 1)
            } else if (!state.pending) {
                cancelReceiptPolling()
                if (state.autoPolling) publish(state.copy(autoPolling = false))
            }
        }) {
            val result = cloud.receipt()
            success = result == "执行成功"
            failedReceipt = result == "执行失败"
            stillPending = !success && !failedReceipt
            if (!stillPending || !isAuto) {
                message = if (success && pendingAction != null) "${pendingAction!!.label}成功" else result
            }
            if (success) {
                val confirmed = pendingAction
                pendingAction = null
                model = model.copy(autoPolling = false)
                if (confirmed != null) {
                    model = model.copy(
                        lastConfirmedAction = confirmed,
                        lastConfirmedSeq = model.lastConfirmedSeq + 1L
                    )
                }
                if (model.selectedCar != null) {
                    refresh()
                    shouldFollowUp = true
                }
            } else if (failedReceipt) {
                pendingAction = null
                model = model.copy(autoPolling = false)
            } else if (isAuto) {
                model = model.copy(autoPolling = true)
            }
        }
    }

    fun acknowledgeUnknown() {
        cancelFollowUpRefreshes()
        cancelReceiptPolling()
        runOperation {
            if (!cloud.pending) throw CloudProblem("没有待确认指令。")
            cloud.acknowledgeUnknown()
            pendingAction = null
            model = model.copy(autoPolling = false)
            if (model.selectedCar != null) refresh()
        }
    }

    fun logout() {
        if (!state.busy && !state.demo) BleProximityRuntime.disableAndStop(app)
        cancelFollowUpRefreshes()
        cancelReceiptPolling()
        runOperation {
            cloud.logout()
            pendingAction = null
            lastFetchWallMs = 0L
            model = SessionUiModel()
        }
    }
}
