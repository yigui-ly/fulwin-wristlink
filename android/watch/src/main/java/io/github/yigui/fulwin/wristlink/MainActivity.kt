package io.github.yigui.fulwin.wristlink

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import io.github.yigui.fulwin.digitalkey.BleEnvironmentChecker
import io.github.yigui.fulwin.digitalkey.BleLinkState
import io.github.yigui.fulwin.digitalkey.BleVehicleContext
import io.github.yigui.fulwin.digitalkey.KeyAction
import io.github.yigui.fulwin.digitalkey.KeyOperationStatus
import io.github.yigui.fulwin.digitalkey.KeySnapshot
import io.github.yigui.fulwin.digitalkey.WatchDigitalKeyController
import io.github.yigui.fulwin.wristlink.ui.CarPickerPageView
import io.github.yigui.fulwin.wristlink.ui.ChargingCockpitPage
import io.github.yigui.fulwin.wristlink.ui.CircularConfirmOverlay
import io.github.yigui.fulwin.wristlink.ui.ClimateCockpitPage
import io.github.yigui.fulwin.wristlink.ui.CockpitState
import io.github.yigui.fulwin.wristlink.ui.ConnectionChannel
import io.github.yigui.fulwin.wristlink.ui.ControlSubSheetOverlay
import io.github.yigui.fulwin.wristlink.ui.HomeCockpitPage
import io.github.yigui.fulwin.wristlink.ui.LoginPageView
import io.github.yigui.fulwin.wristlink.ui.PendingReceiptOverlay
import io.github.yigui.fulwin.wristlink.ui.QuickControlsDrawer
import io.github.yigui.fulwin.wristlink.ui.SeatComfortDrawer
import io.github.yigui.fulwin.wristlink.ui.SeatDetailOverlay
import io.github.yigui.fulwin.wristlink.ui.SeatUiState
import io.github.yigui.fulwin.wristlink.ui.SettingsCockpitPage
import io.github.yigui.fulwin.wristlink.ui.StartPageView
import io.github.yigui.fulwin.wristlink.ui.SubSheetActionItem
import io.github.yigui.fulwin.wristlink.ui.ToastCapsuleView
import io.github.yigui.fulwin.wristlink.ui.TopDownDiagnosticView
import io.github.yigui.fulwin.wristlink.ui.WatchCarouselView
import io.github.yigui.fulwin.wristlink.ui.WatchDigitalKeySheet
import io.github.yigui.fulwin.wristlink.ui.WatchHaptics
import io.github.yigui.fulwin.wristlink.ui.WatchIcon
import io.github.yigui.fulwin.wristlink.ui.WatchTheme
import kotlin.math.roundToInt

/**
 * Process-scoped UI projection surviving Activity recreation.
 * Real vehicle state, permissions, and command tickets come from [WatchCloudSession].
 */
private object CockpitStore {
    var state = CockpitState()
    var activePageIndex = 1 // 0=设置(-1页), 1=主页, 2=空调, 3=充电
    var activeVin: String? = null
    var lastSnapshot: CloudSnapshot? = null
    var lastConfirmedSeq: Long = 0L
    var confirmedOverlayAction: CloudAction? = null
    var confirmedOverlayBaseEpochMs: Long? = null
}

class MainActivity : Activity() {
    private lateinit var rootFrame: FrameLayout
    private lateinit var startPage: StartPageView
    private lateinit var loginPage: LoginPageView
    private lateinit var carPickerPage: CarPickerPageView
    private lateinit var carousel: WatchCarouselView
    private lateinit var homePage: HomeCockpitPage
    private lateinit var climatePage: ClimateCockpitPage
    private lateinit var chargingPage: ChargingCockpitPage
    private lateinit var settingsPage: SettingsCockpitPage
    private lateinit var topDownDiagnostic: TopDownDiagnosticView
    private lateinit var quickControlsDrawer: QuickControlsDrawer
    private lateinit var seatComfortDrawer: SeatComfortDrawer
    private lateinit var seatDetailOverlay: SeatDetailOverlay
    private lateinit var controlSubSheet: ControlSubSheetOverlay
    private lateinit var digitalKeySheet: WatchDigitalKeySheet
    private lateinit var pendingReceiptOverlay: PendingReceiptOverlay
    private lateinit var confirmOverlay: CircularConfirmOverlay
    private lateinit var toastCapsule: ToastCapsuleView

    private lateinit var digitalKeyController: WatchDigitalKeyController
    private var backCallback: OnBackInvokedCallback? = null
    private var continuousTempC = 24.0f
    private var bleSupported = false
    private var currentSession = SessionUiModel()
    private var currentKeySnapshot = KeySnapshot()
    private var probeHandler: Handler? = null
    private var lastNotifiedKeyOpKey: String? = null

    private val sessionListener: (SessionUiModel) -> Unit = { model ->
        applySessionModel(model)
    }

    private val digitalKeyListener: (KeySnapshot) -> Unit = { snapshot ->
        applyDigitalKeySnapshot(snapshot)
    }

    private val proximityListener: (ProximityRuntimeState) -> Unit = { prox ->
        CockpitStore.state = CockpitStore.state.copy(proximity = prox)
        settingsPage.render(CockpitStore.state)
        if (digitalKeySheet.isShowing()) {
            digitalKeySheet.render(currentKeySnapshot, prox, currentSession.demo)
        }
    }

    companion object {
        private const val REQ_BLE_PERMISSIONS = 2001
        private const val REQ_BG_LOCATION_PERMISSION = 2002
        private const val REQ_NOTIFICATION_PERMISSION = 2003
        private const val CROWN_TEMP_SENSITIVITY = 0.025f
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bleSupported = packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        loadSavedColor()
        buildUi()

        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = OnBackInvokedCallback { handleBack() }.also {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(0, it)
            }
        }

        digitalKeyController = WatchDigitalKeyRuntime.controller(applicationContext)
        digitalKeyController.addListener(digitalKeyListener)
        BleProximityRuntime.addListener(proximityListener)
        BleProximityRuntime.checkRetentionHealth(this)

        WatchCloudSession.onNotice = { text, isError, isSuccess ->
            when {
                isError -> WatchHaptics.error(this)
                isSuccess -> WatchHaptics.confirm(this)
            }
            toast(text, error = isError, success = isSuccess)
        }
        WatchCloudSession.addListener(sessionListener)
        WatchCloudSession.init(this)
        if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            val handler = Handler(Looper.getMainLooper()).also { probeHandler = it }
            if (intent?.getBooleanExtra("probe_ingeek", false) == true) {
                for (delay in longArrayOf(8_000L, 16_000L, 26_000L)) {
                    handler.postDelayed({
                        Log.i("IngeekProbe", "trigger probe")
                        digitalKeyController.probeInitialize()
                    }, delay)
                }
            }
            if (intent?.getBooleanExtra("probe_snb", false) == true) {
                val vinOverride = intent?.getStringExtra("probe_vin")
                val token = intent?.getStringExtra("probe_snb_token")
                for (delay in longArrayOf(6_000L, 18_000L, 30_000L, 45_000L)) {
                    handler.postDelayed({
                        Log.i("SnbpsProbe", "trigger probe")
                        digitalKeyController.probeSnbps(vinOverride, token)
                    }, delay)
                }
            }
            if (intent?.getBooleanExtra("probe_snb_reg", false) == true) {
                handler.postDelayed({
                    Log.i("SnbpsProbe", "trigger enroll probe")
                    digitalKeyController.probeSnbpsEnroll(intent?.getStringExtra("probe_vin"))
                }, 10_000)
            }
            if (intent?.getBooleanExtra("probe_relay", false) == true) {
                // 不在仓库里内置真实车端 MAC，必须由调用方注入。
                val mac = intent?.getStringExtra("relay_mac").orEmpty()
                if (mac.length != 17) {
                    Log.i("HceRelay", "trigger relay skipped: relay_mac missing or malformed")
                } else {
                    val selfTest = intent?.getBooleanExtra("relay_selftest", false) == true
                    val seconds = intent?.getIntExtra("relay_seconds", 300)?.toLong() ?: 300L
                    handler.postDelayed({
                        Log.i("HceRelay", "trigger relay")
                        digitalKeyController.startHceRelay(mac, null, seconds, selfTest)
                    }, 8_000)
                }
            }
            if (intent?.getBooleanExtra("probe_hce", false) == true) {
                val cardJson = try {
                    sequenceOf(
                        java.io.File(filesDir, "card.json"),
                        java.io.File(getExternalFilesDir(null), "card.json"),
                    ).firstOrNull { it.isFile }?.readText()
                } catch (_: Throwable) { null }
                val apdu = intent?.getStringExtra("probe_apdu")?.let { raw ->
                    if (raw.startsWith("b64:")) {
                        try { String(android.util.Base64.decode(raw.removePrefix("b64:"), android.util.Base64.NO_WRAP)) }
                        catch (_: Throwable) { raw }
                    } else raw
                }
                val step = intent?.getStringExtra("probe_step")
                val params = intent?.getStringExtra("probe_params")
                    ?: intent?.getStringExtra("probe_param_b64")?.let {
                        try { String(android.util.Base64.decode(it, android.util.Base64.NO_WRAP)) }
                        catch (_: Throwable) { null }
                    }
                handler.postDelayed({
                    Log.i("HceProbe", "trigger probe step=$step")
                    digitalKeyController.probeHce(cardJson, apdu, step, params)
                }, 6_000)
            }
            if (intent?.getBooleanExtra("probe_vck", false) == true) {
                handler.postDelayed({
                    Log.i("VckProbe", "trigger probe")
                    digitalKeyController.probeVck()
                }, 8_000)
            }
            if (intent?.getBooleanExtra("probe_issue", false) == true) {
                // 开卡会在服务端替换同 deviceNo 的既有钥匙，且不可回退：必须显式二次确认。
                if (intent?.getBooleanExtra("probe_issue_confirm", false) != true) {
                    Log.i("SnbpsProvision", "refused: 需要 --ez probe_issue_confirm true，开卡不可回退")
                } else {
                    val vinOverride = intent?.getStringExtra("probe_vin")
                    val token = intent?.getStringExtra("probe_snb_token")
                    handler.postDelayed({
                        Log.i("SnbpsProvision", "trigger issue (confirmed)")
                        digitalKeyController.provisionSnbpsCard(vinOverride, token)
                    }, 8_000)
                }
            }
            intent?.getStringExtra("probe_config_b64")?.let { b64 ->
                try {
                    val json = String(android.util.Base64.decode(b64, android.util.Base64.NO_WRAP))
                    val authMode = intent?.getIntExtra("probe_auth", 0) ?: 0
                    handler.postDelayed({
                        Log.i("IngeekProbe", "inject config auth=$authMode")
                        digitalKeyController.probeInitializeWithConfig(json, authMode)
                    }, 3_000)
                } catch (t: Throwable) { Log.i("IngeekProbe", "config decode failed $t") }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        rootFrame.requestFocus()
        WatchCloudSession.refreshIfStale()
        digitalKeyController.logEvent("UI", "MainActivity onResume")
        digitalKeyController.refreshKeyStatus()
        BleProximityRuntime.checkRetentionHealth(this)
        if (currentSession.stage == AuthStage.COCKPIT) {
            BleProximityRuntime.syncWithSettings(this)
        }
    }

    override fun onStop() {
        digitalKeyController.logEvent("UI", "MainActivity onStop")
        // Do not unconditionally disconnect the shared WatchDigitalKeyRuntime controller here,
        // because screen-off / backgrounding must not abort an active BLE key connection or proximity action.
        super.onStop()
    }

    override fun onDestroy() {
        probeHandler?.removeCallbacksAndMessages(null)
        probeHandler = null
        WatchCloudSession.removeListener(sessionListener)
        WatchCloudSession.onNotice = null
        BleProximityRuntime.removeListener(proximityListener)
        digitalKeyController.removeListener(digitalKeyListener)
        digitalKeyController.onRelayLog = null
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backCallback = null
        }
        super.onDestroy()
    }

    private fun buildUi() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(WatchTheme.PURE_BLACK)
            isFocusable = true
            isFocusableInTouchMode = true
        }

        // Auth Layer — Start / Login / Car Picker (non-blocking; default opens main cockpit)
        startPage = StartPageView(this).apply {
            onLoginClick = { WatchCloudSession.openLogin() }
            onBackToCockpit = { WatchCloudSession.enterOfflineCockpit() }
        }

        loginPage = LoginPageView(this).apply {
            onSubmit = { phone, password -> WatchCloudSession.login(phone, password) }
            onBack = { WatchCloudSession.backToStart() }
        }

        carPickerPage = CarPickerPageView(this).apply {
            onSelectCar = { car -> WatchCloudSession.selectCar(car) }
            onRefreshCars = { WatchCloudSession.refreshVehicles() }
            onBackToCockpit = { WatchCloudSession.enterOfflineCockpit() }
            onLogout = { confirmLogout() }
        }

        // Page 1 — Home Cockpit (Default center page)
        homePage = HomeCockpitPage(this).apply {
            onRefreshTap = {
                if (currentSession.loggedIn) {
                    WatchCloudSession.refreshSnapshot()
                } else {
                    carousel.setPage(0, animate = true)
                }
            }
            onCarTap = { openTopDownDiagnostics() }
            onSwipeCueTap = { openQuickControls() }
            onLockTap = { wantUnlock ->
                val st = CockpitStore.state
                val action = if (wantUnlock) CloudAction.Unlock else CloudAction.Lock
                val useBle = WatchDigitalKeyRuntime.canUseBle(action)
                if (wantUnlock && !useBle) {
                    showConfirm(
                        title = "确认解锁车门？",
                        detail = vehicleShortDetail(st),
                        accent = WatchTheme.SIGNAL_EMERALD,
                    ) {
                        val channel = WatchDigitalKeyRuntime.submitAction(this@MainActivity, action)
                        if (channel == CommandChannel.UNAVAILABLE) {
                            toast("请先连接蓝牙钥匙或登录账号", error = true)
                        }
                    }
                } else {
                    val channel = WatchDigitalKeyRuntime.submitAction(this@MainActivity, action)
                    if (channel == CommandChannel.UNAVAILABLE) {
                        toast("请先连接蓝牙钥匙或登录账号", error = true)
                    }
                }
            }
            onTrunkHold = { open ->
                if (open) {
                    val st = CockpitStore.state
                    showConfirm(
                        title = "确认开启尾门？",
                        detail = vehicleShortDetail(st),
                        accent = WatchTheme.ELECTRIC_CYAN,
                    ) {
                        WatchCloudSession.submitAction(CloudAction.Tailgate(true))
                    }
                } else {
                    WatchCloudSession.submitAction(CloudAction.Tailgate(false))
                }
            }
        }

        // Page 1 — Climate Main Control
        climatePage = ClimateCockpitPage(this).apply {
            onTempDelta = { delta -> adjustTemperature(delta) }
            onToggleAc = {
                val st = CockpitStore.state
                val action = if (st.acRunning == true) {
                    CloudAction.AirOff
                } else {
                    val temp = if (st.capabilities.canAirTemp) st.targetTempC else 24.0f
                    CloudAction.AirOn(temperatureC = temp, minutes = 10)
                }
                WatchCloudSession.submitAction(action)
            }
            onRapidToggle = { modeKey ->
                val st = CockpitStore.state
                val active = st.rapidMode
                val action = when {
                    active == "cool" -> CloudAction.RapidCool(false)
                    active == "heat" -> CloudAction.RapidHeat(false)
                    modeKey == "heat" -> CloudAction.RapidHeat(true)
                    else -> CloudAction.RapidCool(true)
                }
                WatchCloudSession.submitAction(action)
            }
            onOpenSeatDrawer = {
                if (CockpitStore.state.capabilities.hasSeats) {
                    openSeatComfortDrawer()
                }
            }
        }

        // Page 2 — Charging & Scheduled Charging
        chargingPage = ChargingCockpitPage(this).apply {
            onChargeToggleHold = {
                val st = CockpitStore.state
                val start = st.charging != true
                showConfirm(
                    title = if (start) "确认开始充电？" else "确认停止充电？",
                    detail = vehicleShortDetail(st),
                    accent = if (start) WatchTheme.SIGNAL_EMERALD else WatchTheme.THERMAL_CORAL,
                ) {
                    WatchCloudSession.submitAction(CloudAction.ChargeStartStop(start))
                }
            }
            onChargeLimitSelect = { soc ->
                WatchCloudSession.submitAction(CloudAction.ChargeLimit(soc))
            }
            onToggleSchedule = {
                val st = CockpitStore.state
                val nextEnabled = !st.chargeScheduleEnabled
                if (st.platform == 2 && !nextEnabled && st.chargeLimitPercent == null) {
                    toast("未获取到充电上限，请先设置上限或刷新车况", error = true)
                } else {
                    val (startMin, durationMin) = scheduleWindowToMinutes(st.chargeScheduleWindow)
                    val repeatDays = scheduleCycleToDays(st.chargeScheduleCycle)
                    val targetSoc = st.chargeLimitPercent ?: 90
                    WatchCloudSession.submitAction(
                        CloudAction.ChargeSchedule(
                            enabled = nextEnabled,
                            startMinute = startMin,
                            durationMinutes = durationMin,
                            repeatDays = repeatDays,
                            targetSoc = targetSoc,
                        ),
                    )
                }
            }
            onCycleScheduleWindow = {
                val windows = listOf("23:00 - 07:00", "00:00 - 06:00", "22:00 - 06:00")
                val nextIdx = (windows.indexOf(CockpitStore.state.chargeScheduleWindow) + 1) % windows.size
                val nextWin = windows[nextIdx]
                updateLocalState { it.copy(chargeScheduleWindow = nextWin) }
                toast("预约时段：$nextWin")
            }
            onCycleScheduleCycle = {
                val cycles = if (CockpitStore.state.platform == 2) {
                    listOf("每天", "仅一次")
                } else {
                    listOf("每天", "工作日", "仅一次")
                }
                val curIdx = cycles.indexOf(CockpitStore.state.chargeScheduleCycle)
                val nextCycle = cycles[(curIdx + 1) % cycles.size]
                updateLocalState { it.copy(chargeScheduleCycle = nextCycle) }
            }
        }

        // Page -1 (Carousel Index 0, swipe right from Home) — Vehicle Info, Large Digital Key Entry & Settings
        settingsPage = SettingsCockpitPage(this).apply {
            onColorSelect = { color ->
                saveColor(color)
                updateLocalState { it.copy(bodyColor = color) }
                toast("已切换为${color.label}")
            }
            onTogglePrimaryHold = { enabled ->
                savePrimaryHold(enabled)
                updateLocalState { it.copy(primaryHoldToExecute = enabled) }
                toast(if (enabled) "一级页面已设为长按蓄力执行" else "一级页面已设为单击执行")
            }
            onOpenDigitalKey = { openDigitalKeySheet() }
            onOpenLogin = { WatchCloudSession.openLogin() }
            onRefreshSnapshot = { WatchCloudSession.refreshSnapshot() }
            onSwitchCar = { WatchCloudSession.openCarPicker() }
            onLogout = { confirmLogout() }
        }

        // Unified 1:1 Horizontal Carousel: [0=Settings(-1), 1=Home(default), 2=Climate, 3=Charging]
        carousel = WatchCarouselView(this).apply {
            setPages(listOf(settingsPage, homePage, climatePage, chargingPage))
            setPage(CockpitStore.activePageIndex, animate = false)
            swipeUpEnabledPages = setOf(1, 2)
            swipeDownEnabledPages = setOf(1)
            onPageChanged = { idx ->
                CockpitStore.activePageIndex = idx
                continuousTempC = CockpitStore.state.targetTempC
                if (idx == 0) settingsPage.render(CockpitStore.state)
                if (idx == 1) homePage.render(CockpitStore.state)
                if (idx == 2) climatePage.render(CockpitStore.state)
            }
            onSwipeUp = { idx ->
                when (idx) {
                    1 -> { openQuickControls(); true }
                    2 -> {
                        if (CockpitStore.state.capabilities.hasSeats) {
                            openSeatComfortDrawer()
                            true
                        } else false
                    }
                    else -> false
                }
            }
            onSwipeDown = { idx ->
                if (idx == 1) {
                    if (currentSession.loggedIn) {
                        WatchCloudSession.refreshSnapshot()
                    } else {
                        toast("未登录云端，右滑进入设置可登录")
                    }
                    true
                } else false
            }
        }

        // Full-Screen Top-Down Diagnostic Overlay (Tap Car on Home)
        topDownDiagnostic = TopDownDiagnosticView(this).apply {
            onDismiss = { syncCarouselLock() }
        }

        // Swipe-Up Quick Controls Drawer (Home)
        quickControlsDrawer = QuickControlsDrawer(this).apply {
            onOpenWindowSheet = { openWindowControlSheet() }
            onOpenSunroofSheet = { openSunroofControlSheet() }
            onFindCarTap = {
                val channel = WatchDigitalKeyRuntime.submitAction(this@MainActivity, CloudAction.FindCar)
                if (channel == CommandChannel.UNAVAILABLE) {
                    toast("请先连接蓝牙钥匙或登录账号", error = true)
                }
            }
            onSentryToggle = {
                val next = !CockpitStore.state.sentryMode
                WatchCloudSession.submitAction(CloudAction.SentryMode(next))
            }
            onSentryForce = { currentEnabled ->
                WatchCloudSession.submitAction(CloudAction.SentryMode(currentEnabled))
            }
            onOpenDiagnostic = {
                dismiss()
                openTopDownDiagnostics()
            }
            onDismiss = { syncCarouselLock() }
        }

        controlSubSheet = ControlSubSheetOverlay(this).apply {
            onDismiss = { syncCarouselLock() }
        }

        // Swipe-Up Seats & Steering Wheel Drawer (Climate)
        seatComfortDrawer = SeatComfortDrawer(this).apply {
            onToggleSteeringHeat = {
                val next = !CockpitStore.state.steeringWheelHeat
                WatchCloudSession.submitAction(CloudAction.SteeringWheelHeat(next))
            }
            onSteeringForce = { currentEnabled ->
                WatchCloudSession.submitAction(CloudAction.SteeringWheelHeat(currentEnabled))
            }
            onSeatTap = { zone ->
                val st = CockpitStore.state
                val caps = st.capabilities
                val cur = st.seats[zone] ?: SeatUiState()
                val canVent = caps.canVent(zone)
                val canHeat = caps.canHeat(zone)
                val preferHeat = st.preferHeating
                val nextMode = when (cur.mode) {
                    SeatMode.OFF -> when {
                        preferHeat && canHeat -> SeatMode.HEAT
                        !preferHeat && canVent -> SeatMode.VENT
                        canHeat -> SeatMode.HEAT
                        canVent -> SeatMode.VENT
                        else -> SeatMode.OFF
                    }
                    SeatMode.HEAT -> if (preferHeat && canVent) SeatMode.VENT else SeatMode.OFF
                    SeatMode.VENT -> if (!preferHeat && canHeat) SeatMode.HEAT else SeatMode.OFF
                }
                val action = if (nextMode == SeatMode.OFF) {
                    caps.seatOffAction(zone, cur.mode)
                } else {
                    CloudAction.Seat(zone, nextMode, cur.level.coerceIn(1, 3))
                }
                if (action == null) {
                    toast("当前座椅不支持此操作", error = true)
                } else {
                    WatchCloudSession.submitAction(action)
                }
            }
            onSeatLongPress = { zone ->
                val st = CockpitStore.state
                if (st.capabilities.canControlSeat(zone)) {
                    seatDetailOverlay.show(
                        zone = zone,
                        state = st.seats[zone] ?: SeatUiState(),
                        capabilities = st.capabilities,
                        canInteract = st.controlsInteractive,
                        preferHeatingDefault = st.preferHeating,
                    )
                    syncCarouselLock()
                }
            }
            onDismiss = { syncCarouselLock() }
        }

        seatDetailOverlay = SeatDetailOverlay(this).apply {
            onDispatchSeatAction = { action ->
                WatchCloudSession.submitAction(action)
                dismiss()
            }
            onDismiss = { syncCarouselLock() }
        }

        digitalKeySheet = WatchDigitalKeySheet(this).apply {
            onRequestPermissions = { requestBlePermissions() }
            onRefreshStatus = {
                WatchHaptics.tap(this@MainActivity)
                digitalKeyController.refreshKeyStatus()
            }
            onConnectBleKey = {
                if (!currentKeySnapshot.demoSimulation && currentKeySnapshot.missingPermissions.isNotEmpty()) {
                    requestBlePermissions()
                } else {
                    WatchHaptics.tap(this@MainActivity)
                    digitalKeyController.connectBleKey()
                }
            }
            onDisconnect = {
                WatchHaptics.tick(this@MainActivity)
                digitalKeyController.disconnect()
            }
            onActivateKey = {
                WatchHaptics.tap(this@MainActivity)
                digitalKeyController.activateInvitedKey()
            }
            onDeleteLocalKey = {
                val st = CockpitStore.state
                showConfirm(
                    title = "删除本表蓝牙钥匙？",
                    detail = "${st.vehicleName} · 仅清除本表，不影响手机原钥匙",
                    accent = WatchTheme.THERMAL_CORAL,
                ) {
                    digitalKeyController.deleteLocalKey()
                }
            }
            onToggleDemoSim = { enabled ->
                WatchHaptics.tick(this@MainActivity)
                digitalKeyController.setDemoSimulation(enabled)
            }
            onTogglePassiveMode = { enabled ->
                WatchHaptics.tick(this@MainActivity)
                val wasPaused = currentKeySnapshot.passiveModeEnabled && currentKeySnapshot.autoConnectPaused
                digitalKeyController.setPassiveMode(enabled)
                if (enabled && currentKeySnapshot.missingPermissions.isNotEmpty()) {
                    BleProximityRuntime.checkRetentionHealth(this@MainActivity)
                    requestBlePermissions()
                    toast("请先授予蓝牙/定位权限以启动后台自动连接")
                } else {
                    BleProximityRuntime.syncWithSettings(this@MainActivity)
                    toast(
                        when {
                            !enabled -> "已关闭后台自动连接"
                            wasPaused -> "已恢复后台自动连接"
                            else -> "已开启后台自动连接"
                        },
                        success = enabled,
                    )
                }
            }
            onToggleProximityEnabled = { enabled ->
                if (!enabled) {
                    BleProximityRuntime.disableAndStop(this@MainActivity)
                    toast("已关闭接近自动控车", success = false)
                } else {
                    val cur = BleProximityPrefs.read(this@MainActivity)
                    BleProximityPrefs.write(this@MainActivity, cur.copy(enabled = true))
                    if (currentKeySnapshot.missingPermissions.isNotEmpty()) {
                        BleProximityRuntime.checkRetentionHealth(this@MainActivity)
                        requestBlePermissions()
                        toast("请先授予蓝牙/定位权限以启动接近自动控车")
                    } else {
                        BleProximityRuntime.syncWithSettings(this@MainActivity)
                        toast("已开启接近自动控车", success = true)
                    }
                }
            }
            onToggleProximityUnlock = { enabled ->
                val cur = BleProximityPrefs.read(this@MainActivity)
                BleProximityPrefs.write(this@MainActivity, cur.copy(autoUnlockOnApproach = enabled))
                BleProximityRuntime.syncWithSettings(this@MainActivity)
                toast(if (enabled) "已开启靠近自动解锁" else "已关闭靠近自动解锁")
            }
            onToggleProximityLock = { enabled ->
                val cur = BleProximityPrefs.read(this@MainActivity)
                BleProximityPrefs.write(this@MainActivity, cur.copy(autoLockOnLeave = enabled))
                BleProximityRuntime.syncWithSettings(this@MainActivity)
                toast(if (enabled) "已开启远离自动上锁" else "已关闭远离自动上锁")
            }
            onCycleProximitySensitivity = {
                val cur = BleProximityPrefs.read(this@MainActivity)
                val all = ProximitySensitivity.entries
                val next = all[(all.indexOf(cur.sensitivity) + 1) % all.size]
                BleProximityPrefs.write(this@MainActivity, cur.copy(sensitivity = next))
                BleProximityRuntime.syncWithSettings(this@MainActivity)
                val label = when (next) {
                    ProximitySensitivity.CLOSE -> "近距"
                    ProximitySensitivity.STANDARD -> "标准"
                    ProximitySensitivity.FAR -> "远距"
                }
                toast("感应距离已切至：$label")
            }
            onRequestBackgroundLocation = { requestBackgroundLocationPermission() }
            onRequestIgnoreBatteryOptimization = { requestIgnoreBatteryOptimizations() }
            onDismiss = { syncCarouselLock() }
        }

        pendingReceiptOverlay = PendingReceiptOverlay(this).apply {
            onQueryReceipt = { WatchCloudSession.queryReceipt() }
            onAcknowledgeUnknown = {
                showConfirm(
                    title = "已核实车辆状态？",
                    detail = "仅在人工核对车辆后解除待确认状态",
                    accent = WatchTheme.AMBER_GOLD,
                ) {
                    WatchCloudSession.acknowledgeUnknown()
                }
            }
            onRelogin = {
                showConfirm(
                    title = "重新登录账号？",
                    detail = "未决回执会保留至下次登录",
                    accent = WatchTheme.THERMAL_CORAL,
                ) {
                    WatchCloudSession.logout()
                }
            }
        }

        confirmOverlay = CircularConfirmOverlay(this)
        toastCapsule = ToastCapsuleView(this)

        val match = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        rootFrame.addView(startPage, match)
        rootFrame.addView(loginPage, match)
        rootFrame.addView(carPickerPage, match)
        rootFrame.addView(carousel, match)
        rootFrame.addView(quickControlsDrawer, match)
        rootFrame.addView(seatComfortDrawer, match)
        rootFrame.addView(topDownDiagnostic, match)
        rootFrame.addView(seatDetailOverlay, match)
        rootFrame.addView(controlSubSheet, match)
        rootFrame.addView(digitalKeySheet, match)
        rootFrame.addView(pendingReceiptOverlay, match)
        rootFrame.addView(confirmOverlay, match)
        rootFrame.addView(
            toastCapsule,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = WatchTheme.dpInt(this@MainActivity, 24f)
                marginStart = WatchTheme.dpInt(this@MainActivity, 28f)
                marginEnd = WatchTheme.dpInt(this@MainActivity, 28f)
            },
        )

        setContentView(rootFrame)
        rootFrame.requestFocus()
    }

    private fun applySessionModel(model: SessionUiModel) {
        currentSession = model

        // Switch top-level stage visibility
        startPage.visibility = if (model.stage == AuthStage.START) View.VISIBLE else View.GONE
        loginPage.visibility = if (model.stage == AuthStage.LOGIN) View.VISIBLE else View.GONE
        carPickerPage.visibility = if (model.stage == AuthStage.CAR_PICKER) View.VISIBLE else View.GONE
        carousel.visibility = if (model.stage == AuthStage.COCKPIT) View.VISIBLE else View.GONE

        startPage.update(bleSupported = bleSupported, busy = model.busy)
        loginPage.setBusy(model.busy)
        carPickerPage.update(cars = model.cars, busy = model.busy)

        if (model.stage != AuthStage.COCKPIT) {
            dismissCockpitOverlays()
            if (model.stage == AuthStage.START) {
                CockpitStore.lastConfirmedSeq = 0L
                CockpitStore.confirmedOverlayAction = null
                CockpitStore.confirmedOverlayBaseEpochMs = null
            }
        }

        // Project real CloudCar + CloudSnapshot + VehicleCapabilities into CockpitState
        val car = model.selectedCar
        val snap = model.snapshot
        val vinChanged = car?.vin != CockpitStore.activeVin
        val snapshotChanged = snap !== CockpitStore.lastSnapshot
        val prev = if (vinChanged) {
            CockpitStore.confirmedOverlayAction = null
            CockpitStore.confirmedOverlayBaseEpochMs = null
            CockpitState(
                bodyColor = CockpitStore.state.bodyColor,
                primaryHoldToExecute = CockpitStore.state.primaryHoldToExecute,
            )
        } else {
            CockpitStore.state
        }
        CockpitStore.activeVin = car?.vin
        CockpitStore.lastSnapshot = snap

        val caps = snap?.capabilities ?: VehicleCapabilities(car?.supportControl == true)
        val bleCanControl = WatchDigitalKeyRuntime.canUseBle(CloudAction.Lock) ||
            WatchDigitalKeyRuntime.canUseBle(CloudAction.Unlock) ||
            (currentKeySnapshot.canConnectLocally && !currentKeySnapshot.commandInFlight)
        val channel = when {
            currentKeySnapshot.link == BleLinkState.AUTHENTICATED -> ConnectionChannel.BLE
            model.demo -> ConnectionChannel.DEMO
            model.loggedIn && car != null -> ConnectionChannel.CLOUD_4G
            else -> ConnectionChannel.OFFLINE
        }
        val targetTemp = when {
            !caps.canAirTemp -> 24.0f
            snapshotChanged && snap?.status?.acTargetTempC != null ->
                ((snap.status.acTargetTempC.toFloat() * 2f).roundToInt() / 2f).coerceIn(16.0f, 32.0f)
            else -> prev.targetTempC.coerceIn(16.0f, 32.0f)
        }
        val scheduleCycle = if (car?.platform == 2 && prev.chargeScheduleCycle == "工作日") {
            "每天"
        } else {
            prev.chargeScheduleCycle
        }

        // Apply receipt-confirmed state updates immediately and keep until server snapshot advances
        var base = prev
        if (model.lastConfirmedSeq > CockpitStore.lastConfirmedSeq) {
            CockpitStore.lastConfirmedSeq = model.lastConfirmedSeq
            val confirmed = model.lastConfirmedAction
            CockpitStore.confirmedOverlayAction = confirmed
            CockpitStore.confirmedOverlayBaseEpochMs = prev.reportEpochMs
            when (confirmed) {
                is CloudAction.FindCar -> {
                    if (quickControlsDrawer.isShowing()) quickControlsDrawer.dismiss()
                    homePage.flashCarFeedback()
                }
                is CloudAction.AirOn -> {
                    base = base.copy(rapidMode = null, acRunning = true, targetTempC = confirmed.temperatureC)
                }
                is CloudAction.AirOff -> {
                    base = base.copy(rapidMode = null, acRunning = false)
                }
                is CloudAction.RapidCool -> {
                    base = base.copy(rapidMode = if (confirmed.enabled) "cool" else null, acRunning = confirmed.enabled)
                }
                is CloudAction.RapidHeat -> {
                    base = base.copy(rapidMode = if (confirmed.enabled) "heat" else null, acRunning = confirmed.enabled)
                }
                is CloudAction.Lock -> base = base.copy(locked = true)
                is CloudAction.Unlock -> base = base.copy(locked = false)
                is CloudAction.Tailgate -> base = base.copy(trunkOpen = confirmed.open)
                is CloudAction.WindowClose -> base = base.copy(windowsOpen = false, lastWindowMode = "close")
                is CloudAction.WindowOpen -> base = base.copy(windowsOpen = true, lastWindowMode = "open")
                is CloudAction.WindowVent -> base = base.copy(windowsOpen = true, lastWindowMode = "vent")
                is CloudAction.Sunroof -> base = base.copy(sunroofOpen = confirmed.mode != "close")
                is CloudAction.ChargeStartStop -> base = base.copy(charging = confirmed.start)
                is CloudAction.ChargeLimit -> base = base.copy(chargeLimitPercent = confirmed.soc)
                is CloudAction.SentryMode -> base = base.copy(sentryMode = confirmed.enabled)
                is CloudAction.SteeringWheelHeat -> base = base.copy(steeringWheelHeat = confirmed.enabled)
                is CloudAction.ChargeSchedule -> base = base.copy(chargeScheduleEnabled = confirmed.enabled)
                is CloudAction.Seat -> {
                    val curSeat = base.seats[confirmed.zone] ?: SeatUiState()
                    val updatedSeat = if (confirmed.level == 0 || confirmed.mode == SeatMode.OFF) {
                        curSeat.copy(mode = SeatMode.OFF)
                    } else {
                        curSeat.copy(mode = confirmed.mode, level = confirmed.level.coerceIn(1, 3))
                    }
                    base = base.copy(seats = base.seats.toMutableMap().apply { put(confirmed.zone, updatedSeat) })
                }
                else -> Unit
            }
        }

        val baseEpoch = CockpitStore.confirmedOverlayBaseEpochMs
        if (CockpitStore.confirmedOverlayAction != null &&
            snap?.reportEpochMs != null && baseEpoch != null && snap.reportEpochMs > baseEpoch
        ) {
            CockpitStore.confirmedOverlayAction = null
            CockpitStore.confirmedOverlayBaseEpochMs = null
        }
        val holdConfirmedOverlay = CockpitStore.confirmedOverlayAction != null
        val st = snap?.status
        val syncedSentry = if (holdConfirmedOverlay && CockpitStore.confirmedOverlayAction is CloudAction.SentryMode) {
            base.sentryMode
        } else {
            st?.sentryMode ?: base.sentryMode
        }
        val syncedSteering = if (holdConfirmedOverlay && CockpitStore.confirmedOverlayAction is CloudAction.SteeringWheelHeat) {
            base.steeringWheelHeat
        } else {
            st?.steeringWheelHeat ?: base.steeringWheelHeat
        }
        val confirmedSeatZone = (CockpitStore.confirmedOverlayAction as? CloudAction.Seat)?.takeIf { holdConfirmedOverlay }?.zone
        val syncedSeats = SeatZone.entries.associateWith { zone ->
            val curSeat = base.seats[zone] ?: SeatUiState()
            val cloudSeat = st?.seats?.get(zone)
            when {
                confirmedSeatZone == zone -> curSeat
                cloudSeat != null -> curSeat.copy(
                    mode = cloudSeat.mode,
                    level = if (cloudSeat.mode == SeatMode.OFF) curSeat.level else cloudSeat.level.coerceIn(1, 3),
                )
                else -> curSeat
            }
        }
        val syncedRapidMode = if (holdConfirmedOverlay &&
            (CockpitStore.confirmedOverlayAction is CloudAction.RapidCool || CockpitStore.confirmedOverlayAction is CloudAction.RapidHeat)
        ) {
            base.rapidMode
        } else {
            when {
                st?.rapidCool == true -> "cool"
                st?.rapidHeat == true -> "heat"
                st?.rapidCool == false && st.rapidHeat == false -> null
                st?.acRunning == false -> null
                else -> base.rapidMode
            }
        }
        val primaryPlan = st?.chargePlans?.firstOrNull { it.enabled == true } ?: st?.chargePlans?.firstOrNull()
        val syncedScheduleEnabled = if (holdConfirmedOverlay && CockpitStore.confirmedOverlayAction is CloudAction.ChargeSchedule) {
            base.chargeScheduleEnabled
        } else {
            st?.chargeScheduleEnabled ?: primaryPlan?.enabled ?: base.chargeScheduleEnabled
        }
        val syncedScheduleWindow = if (primaryPlan?.startMinute != null && primaryPlan.durationMinutes != null) {
            formatScheduleWindow(primaryPlan.startMinute, primaryPlan.durationMinutes)
        } else {
            base.chargeScheduleWindow
        }
        val syncedScheduleCycle = primaryPlan?.repeatDays?.let { days ->
            daysToScheduleCycle(days, car?.platform ?: -1)
        } ?: scheduleCycle
        val syncedChargeLimit = if (holdConfirmedOverlay && CockpitStore.confirmedOverlayAction is CloudAction.ChargeLimit) {
            base.chargeLimitPercent
        } else {
            st?.chargeLimitPercent ?: primaryPlan?.targetSoc
        }

        CockpitStore.state = base.copy(
            vehicleName = car?.displayModelName
                ?: currentKeySnapshot.vehicle?.vehicleName?.takeIf { it.isNotBlank() }
                ?: prev.vehicleName,
            licensePlate = car?.licensePlate.orEmpty(),
            vinLast4 = (car?.vin ?: currentKeySnapshot.vehicle?.vin)?.takeLast(4).orEmpty(),
            loggedIn = model.loggedIn,
            bleCanControl = bleCanControl,
            platform = car?.platform ?: -1,
            platformLabel = snap?.platformLabel.orEmpty(),
            channel = channel,
            busy = model.busy,
            pending = model.pending,
            autoPolling = model.autoPolling,
            hasSnapshot = snap != null,
            permissionsSummary = snap?.permissions ?: "权限未知",
            reportTime = snap?.reportTime ?: "未知",
            reportEpochMs = snap?.reportEpochMs,
            capabilities = caps,
            evPercent = snap?.batteryPercent?.roundToInt(),
            evRangeKm = snap?.electricRangeKm?.roundToInt(),
            fuelPercent = snap?.fuelPercent?.roundToInt(),
            fuelRangeKm = snap?.fuelRangeKm?.roundToInt(),
            totalRangeKm = snap?.totalRangeKm?.roundToInt(),
            hasDualEnergy = snap?.hasDualEnergy == true,
            cabinTempC = snap?.cabinTempC?.toFloat(),
            locked = if (holdConfirmedOverlay && (CockpitStore.confirmedOverlayAction is CloudAction.Lock || CockpitStore.confirmedOverlayAction is CloudAction.Unlock)) base.locked else st?.locked,
            trunkOpen = if (holdConfirmedOverlay && CockpitStore.confirmedOverlayAction is CloudAction.Tailgate) base.trunkOpen else st?.trunkOpen,
            hoodOpen = st?.hoodOpen,
            sunroofOpen = if (holdConfirmedOverlay && CockpitStore.confirmedOverlayAction is CloudAction.Sunroof) base.sunroofOpen else st?.sunroofOpen,
            windowsOpen = if (holdConfirmedOverlay && (CockpitStore.confirmedOverlayAction is CloudAction.WindowClose || CockpitStore.confirmedOverlayAction is CloudAction.WindowOpen || CockpitStore.confirmedOverlayAction is CloudAction.WindowVent)) base.windowsOpen else st?.anyWindowOpen,
            sentryMode = syncedSentry,
            driverDoorOpen = st?.driverDoorOpen,
            passengerDoorOpen = st?.passengerDoorOpen,
            rearLeftDoorOpen = st?.rearLeftDoorOpen,
            rearRightDoorOpen = st?.rearRightDoorOpen,
            tyres = snap?.tyres ?: TyreTelemetry(),
            acRunning = if (holdConfirmedOverlay && (CockpitStore.confirmedOverlayAction is CloudAction.AirOn || CockpitStore.confirmedOverlayAction is CloudAction.AirOff || CockpitStore.confirmedOverlayAction is CloudAction.RapidCool || CockpitStore.confirmedOverlayAction is CloudAction.RapidHeat)) base.acRunning else st?.acRunning,
            targetTempC = if (holdConfirmedOverlay && CockpitStore.confirmedOverlayAction is CloudAction.AirOn) base.targetTempC else targetTemp,
            rapidMode = syncedRapidMode,
            steeringWheelHeat = syncedSteering,
            seats = syncedSeats,
            charging = if (holdConfirmedOverlay && CockpitStore.confirmedOverlayAction is CloudAction.ChargeStartStop) base.charging else st?.charging,
            chargePowerKw = st?.chargePowerKw?.toFloat(),
            chargeRemainMinutes = st?.chargeRemainMinutes,
            chargeLimitPercent = syncedChargeLimit,
            chargeScheduleEnabled = syncedScheduleEnabled,
            chargeScheduleWindow = syncedScheduleWindow,
            chargeScheduleCycle = syncedScheduleCycle,
            hasBleConfig = car?.hasBleConfig == true,
            digitalKeyBadge = WatchDigitalKeySheet.badgeSummary(currentKeySnapshot),
            digitalKeyAuthenticated = currentKeySnapshot.link == BleLinkState.AUTHENTICATED,
            proximity = BleProximityRuntime.currentState(),
        )
        continuousTempC = CockpitStore.state.targetTempC

        if (model.stage == AuthStage.COCKPIT) {
            BleProximityRuntime.syncWithSettings(this)
        }
        if (!model.demo && currentKeySnapshot.demoSimulation) {
            digitalKeyController.setDemoSimulation(false)
        }

        // Show manual receipt overlay ONLY when auto-polling is not active (timeout / unknown seq / restored ticket)
        pendingReceiptOverlay.update(
            pending = model.pending && !model.autoPolling && model.stage in setOf(AuthStage.CAR_PICKER, AuthStage.COCKPIT),
            pendingLabel = model.pendingLabel,
            canQueryReceipt = model.canQueryReceipt,
            busy = model.busy,
        )

        renderAll()
        syncCarouselLock()
    }

    private fun confirmLogout() {
        showConfirm(
            title = "确认退出登录？",
            detail = "退出后将返回登录入口",
            accent = WatchTheme.THERMAL_CORAL,
        ) {
            WatchCloudSession.logout()
        }
    }

    private fun dismissCockpitOverlays() {
        if (controlSubSheet.isShowing()) controlSubSheet.dismiss()
        if (seatDetailOverlay.isShowing()) seatDetailOverlay.dismiss()
        if (digitalKeySheet.isShowing()) digitalKeySheet.dismiss()
        if (topDownDiagnostic.isShowing()) topDownDiagnostic.dismiss()
        if (quickControlsDrawer.isShowing()) quickControlsDrawer.dismiss()
        if (seatComfortDrawer.isShowing()) seatComfortDrawer.dismiss()
    }

    private fun openDigitalKeySheet() {
        digitalKeyController.logEvent("UI", "Open digital key sheet")
        digitalKeyController.refreshKeyStatus()
        digitalKeySheet.render(currentKeySnapshot, CockpitStore.state.proximity, currentSession.demo)
        digitalKeySheet.showAnimated()
        syncCarouselLock()
    }

    private fun applyDigitalKeySnapshot(snapshot: KeySnapshot) {
        currentKeySnapshot = snapshot
        val authenticated = snapshot.link == BleLinkState.AUTHENTICATED
        val bleCanControl = WatchDigitalKeyRuntime.canUseBle(CloudAction.Lock) ||
            WatchDigitalKeyRuntime.canUseBle(CloudAction.Unlock) ||
            (snapshot.canConnectLocally && !snapshot.commandInFlight)
        val nextChannel = when {
            authenticated -> ConnectionChannel.BLE
            currentSession.demo -> ConnectionChannel.DEMO
            currentSession.loggedIn && currentSession.selectedCar != null -> ConnectionChannel.CLOUD_4G
            else -> ConnectionChannel.OFFLINE
        }
        val op = snapshot.lastOperation
        var nextState = CockpitStore.state.copy(
            vehicleName = if (!currentSession.loggedIn && !snapshot.vehicle?.vehicleName.isNullOrBlank()) {
                snapshot.vehicle!!.vehicleName
            } else {
                CockpitStore.state.vehicleName
            },
            vinLast4 = if (CockpitStore.state.vinLast4.isBlank() && !snapshot.vehicle?.vin.isNullOrBlank()) {
                snapshot.vehicle!!.vin.takeLast(4)
            } else {
                CockpitStore.state.vinLast4
            },
            channel = nextChannel,
            bleCanControl = bleCanControl,
            digitalKeyBadge = WatchDigitalKeySheet.badgeSummary(snapshot),
            digitalKeyAuthenticated = authenticated,
        )
        val opKey = op?.let { "${it.action}:${it.submittedAtEpochMs}:${it.status}" }
        val isNewOp = opKey != null && opKey != lastNotifiedKeyOpKey
        if (isNewOp && op!!.status == KeyOperationStatus.VEHICLE_ACKED) {
            when (op.action) {
                KeyAction.UNLOCK.name -> nextState = nextState.copy(locked = false)
                KeyAction.LOCK.name -> nextState = nextState.copy(locked = true)
                KeyAction.FIND_VEHICLE.name -> {
                    if (quickControlsDrawer.isShowing()) quickControlsDrawer.dismiss()
                    homePage.flashCarFeedback()
                }
            }
        }
        CockpitStore.state = nextState
        homePage.render(CockpitStore.state)
        settingsPage.render(CockpitStore.state)
        if (quickControlsDrawer.isShowing()) {
            quickControlsDrawer.render(CockpitStore.state)
        }
        if (digitalKeySheet.isShowing()) {
            digitalKeySheet.render(snapshot, CockpitStore.state.proximity, currentSession.demo)
        }
        if (isNewOp) {
            lastNotifiedKeyOpKey = opKey
            when (op!!.status) {
                KeyOperationStatus.REJECTED -> {
                    WatchHaptics.error(this)
                    toast(op.detail, error = true)
                }
                KeyOperationStatus.VERIFIED, KeyOperationStatus.VEHICLE_ACKED -> {
                    WatchHaptics.confirm(this)
                    toast(op.detail, success = true)
                }
                else -> toast(op.detail)
            }
        }
    }

    private fun requestBlePermissions() {
        val required = BleEnvironmentChecker(this).requiredRuntimePermissions()
        if (required.isEmpty()) {
            digitalKeyController.refreshKeyStatus()
            requestNotificationPermissionIfNeeded()
            return
        }
        requestPermissions(required, REQ_BLE_PERMISSIONS)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION_PERMISSION)
        }
    }

    private fun requestBackgroundLocationPermission() {
        if (Build.VERSION.SDK_INT !in 29..30) {
            BleProximityRuntime.checkRetentionHealth(this)
            toast("当前系统无需单独申请后台位置")
            return
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestBlePermissions()
            toast("请先授予精确位置权限")
            return
        }
        requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQ_BG_LOCATION_PERMISSION)
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        val pkgUri = Uri.parse("package:$packageName")
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
        val opened = runCatching {
            startActivity(direct)
            true
        }.getOrElse {
            runCatching {
                startActivity(fallback)
                true
            }.getOrDefault(false)
        }
        if (!opened) {
            toast("请在手表系统设置中允许后台运行", error = true)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BLE_PERMISSIONS) {
            digitalKeyController.refreshKeyStatus()
            val allGranted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            digitalKeyController.logEvent("PERM", "BLE permission result allGranted=$allGranted count=${grantResults.size}")
            if (allGranted) {
                BleProximityRuntime.syncWithSettings(this)
                WatchHaptics.confirm(this)
                toast("蓝牙权限已授予", success = true)
                requestNotificationPermissionIfNeeded()
            } else {
                BleProximityRuntime.checkRetentionHealth(this)
                WatchHaptics.error(this)
                toast("未获得完整蓝牙/定位权限", error = true)
            }
        } else if (requestCode == REQ_BG_LOCATION_PERMISSION) {
            val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            digitalKeyController.logEvent("PERM", "Background location result granted=$granted")
            BleProximityRuntime.checkRetentionHealth(this)
            if (granted) {
                BleProximityRuntime.syncWithSettings(this)
                WatchHaptics.confirm(this)
                toast("已授予后台位置权限", success = true)
            } else {
                WatchHaptics.error(this)
                toast("未授予始终允许位置，熄屏扫描可能受限", error = true)
            }
        }
    }

    private fun vehicleShortDetail(st: CockpitState): String = buildString {
        append(st.vehicleName)
        if (st.licensePlate.isNotBlank()) append(" · ${st.licensePlate}")
        else if (st.vinLast4.isNotBlank()) append(" · 尾号 ${st.vinLast4}")
    }

    private fun openWindowControlSheet() {
        val st = CockpitStore.state
        val caps = st.capabilities
        val items = buildList {
            if (caps.canWindowClose) {
                add(
                    SubSheetActionItem(
                        icon = WatchIcon.WINDOW_CLOSE,
                        label = "一键关窗",
                        subLabel = if (st.windowsOpen == false) "当前已关闭" else "关闭全部车窗",
                        accentColor = WatchTheme.SIGNAL_EMERALD,
                        active = st.windowsOpen == false,
                        onClick = { WatchCloudSession.submitAction(CloudAction.WindowClose) },
                    ),
                )
            }
            if (caps.canWindowVent) {
                add(
                    SubSheetActionItem(
                        icon = WatchIcon.WINDOW_VENT,
                        label = "车窗透气",
                        subLabel = "留缝通风换气",
                        accentColor = WatchTheme.AMBER_GOLD,
                        active = st.windowsOpen == true && st.lastWindowMode != "open",
                        onClick = {
                            showConfirm(
                                title = "确认车窗透气？",
                                detail = vehicleShortDetail(st),
                                accent = WatchTheme.AMBER_GOLD,
                            ) {
                                WatchCloudSession.submitAction(CloudAction.WindowVent)
                            }
                        },
                    ),
                )
            }
            if (caps.canWindowOpen) {
                add(
                    SubSheetActionItem(
                        icon = WatchIcon.WINDOW_VENT,
                        label = "全部开窗",
                        subLabel = "降下全部车窗",
                        accentColor = WatchTheme.THERMAL_CORAL,
                        active = st.windowsOpen == true && st.lastWindowMode == "open",
                        onClick = {
                            showConfirm(
                                title = "确认打开全部车窗？",
                                detail = vehicleShortDetail(st),
                                accent = WatchTheme.THERMAL_CORAL,
                            ) {
                                WatchCloudSession.submitAction(CloudAction.WindowOpen)
                            }
                        },
                    ),
                )
            }
        }
        if (items.isNotEmpty()) {
            controlSubSheet.show("车窗控制", items)
            syncCarouselLock()
        }
    }

    private fun openSunroofControlSheet() {
        val st = CockpitStore.state
        val modes = st.capabilities.supportedSunroofModes()
        val items = buildList {
            if ("close" in modes) {
                add(
                    SubSheetActionItem(
                        icon = WatchIcon.SUNROOF,
                        label = "关闭天窗",
                        accentColor = WatchTheme.SIGNAL_EMERALD,
                        active = st.sunroofOpen == false,
                        onClick = { WatchCloudSession.submitAction(CloudAction.Sunroof("close")) },
                    ),
                )
            }
            if ("vent" in modes) {
                add(
                    SubSheetActionItem(
                        icon = WatchIcon.SUNROOF,
                        label = "天窗透气",
                        accentColor = WatchTheme.AMBER_GOLD,
                        onClick = {
                            showConfirm(
                                title = "确认开启天窗透气？",
                                detail = vehicleShortDetail(st),
                                accent = WatchTheme.AMBER_GOLD,
                            ) {
                                WatchCloudSession.submitAction(CloudAction.Sunroof("vent"))
                            }
                        },
                    ),
                )
            }
            if ("open" in modes) {
                add(
                    SubSheetActionItem(
                        icon = WatchIcon.SUNROOF,
                        label = "打开天窗",
                        accentColor = WatchTheme.THERMAL_CORAL,
                        active = st.sunroofOpen == true,
                        onClick = {
                            showConfirm(
                                title = "确认打开天窗？",
                                detail = vehicleShortDetail(st),
                                accent = WatchTheme.THERMAL_CORAL,
                            ) {
                                WatchCloudSession.submitAction(CloudAction.Sunroof("open"))
                            }
                        },
                    ),
                )
            }
        }
        if (items.isNotEmpty()) {
            controlSubSheet.show("天窗控制", items)
            syncCarouselLock()
        }
    }

    private fun openTopDownDiagnostics() {
        topDownDiagnostic.show(CockpitStore.state)
        syncCarouselLock()
    }

    private fun openQuickControls() {
        quickControlsDrawer.render(CockpitStore.state)
        quickControlsDrawer.showAnimated()
        syncCarouselLock()
    }

    private fun openSeatComfortDrawer() {
        seatComfortDrawer.render(CockpitStore.state)
        seatComfortDrawer.showAnimated()
        syncCarouselLock()
    }

    private fun syncCarouselLock() {
        carousel.swipeLocked = currentSession.stage != AuthStage.COCKPIT ||
            pendingReceiptOverlay.visibility == View.VISIBLE ||
            confirmOverlay.isShowing() ||
            controlSubSheet.isShowing() ||
            seatDetailOverlay.isShowing() ||
            digitalKeySheet.isShowing() ||
            topDownDiagnostic.isShowing() ||
            quickControlsDrawer.isShowing() ||
            seatComfortDrawer.isShowing()
    }

    private fun updateLocalState(transform: (CockpitState) -> CockpitState) {
        CockpitStore.state = transform(CockpitStore.state)
        renderAll()
        continuousTempC = CockpitStore.state.targetTempC
    }

    private fun renderAll() {
        val st = CockpitStore.state
        homePage.render(st)
        climatePage.render(st)
        chargingPage.render(st)
        settingsPage.render(st)
        quickControlsDrawer.render(st)
        seatComfortDrawer.render(st)
        if (topDownDiagnostic.isShowing()) topDownDiagnostic.render(st)
    }

    private fun adjustTemperature(deltaC: Float) {
        val st = CockpitStore.state
        if (!st.capabilities.canAirTemp || !st.controlsInteractive) return
        val next = ((st.targetTempC + deltaC) * 2f).roundToInt() / 2f
        val clamped = next.coerceIn(16.0f, 32.0f)
        continuousTempC = clamped
        if (clamped != st.targetTempC) {
            WatchHaptics.tick(this)
            CockpitStore.state = st.copy(targetTempC = clamped)
            climatePage.updateTemperatureFast(clamped, continuousTempC, st.acRunning == true)
        }
    }

    /** Continuous 60fps crown handler: zero view rebuilds, gated by [VehicleCapabilities.canAirTemp]. */
    private fun handleCrownTempDelta(rawDelta: Float) {
        val st = CockpitStore.state
        if (!st.capabilities.canAirTemp || !st.controlsInteractive) return
        val nextContinuous = (continuousTempC + rawDelta * CROWN_TEMP_SENSITIVITY).coerceIn(16.0f, 32.0f)
        if (nextContinuous == continuousTempC) return
        continuousTempC = nextContinuous
        val snapped = (continuousTempC * 2f).roundToInt() / 2f
        if (snapped != st.targetTempC) {
            CockpitStore.state = st.copy(targetTempC = snapped)
            WatchHaptics.crownDetent(this)
        }
        climatePage.updateTemperatureFast(CockpitStore.state.targetTempC, continuousTempC, CockpitStore.state.acRunning == true)
    }

    private fun showConfirm(title: String, detail: String, accent: Int, onConfirm: () -> Unit) {
        carousel.swipeLocked = true
        confirmOverlay.show(
            title = title,
            detail = detail,
            accentColor = accent,
            onConfirm = {
                syncCarouselLock()
                onConfirm()
            },
            onCancel = { syncCarouselLock() },
        )
    }

    private fun toast(text: String, error: Boolean = false, success: Boolean = false) {
        toastCapsule.showMessage(text, isError = error, isSuccess = success)
    }

    @SuppressLint("GestureBackNavigation")
    @Suppress("DEPRECATION")
    @Deprecated("Legacy back callback for Android 26–32")
    override fun onBackPressed() = handleBack()

    private fun handleBack() {
        when {
            confirmOverlay.isShowing() -> { confirmOverlay.dismiss(confirmed = false); syncCarouselLock() }
            pendingReceiptOverlay.visibility == View.VISIBLE -> finish()
            currentSession.stage == AuthStage.LOGIN -> WatchCloudSession.backToStart()
            currentSession.stage != AuthStage.COCKPIT -> finish()
            controlSubSheet.isShowing() -> controlSubSheet.dismiss()
            seatDetailOverlay.isShowing() -> seatDetailOverlay.dismiss()
            digitalKeySheet.isShowing() -> digitalKeySheet.dismiss()
            topDownDiagnostic.isShowing() -> topDownDiagnostic.dismiss()
            quickControlsDrawer.isShowing() -> quickControlsDrawer.dismiss()
            seatComfortDrawer.isShowing() -> seatComfortDrawer.dismiss()
            carousel.currentIndex != 1 -> carousel.setPage(1, animate = true)
            else -> finish()
        }
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL &&
            (event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER) || event.isFromSource(InputDevice.SOURCE_CLASS_POINTER))
        ) {
            val rawAxis = event.getAxisValue(MotionEvent.AXIS_SCROLL).takeIf { it != 0f }
                ?: event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (rawAxis != 0f) {
                val delta = -rawAxis
                val factor = ViewConfiguration.get(this).scaledVerticalScrollFactor
                val scrollPx = (delta * factor).roundToInt()
                when {
                    confirmOverlay.isShowing() || pendingReceiptOverlay.visibility == View.VISIBLE -> return true
                    currentSession.stage == AuthStage.START -> { startPage.smoothScrollBy(0, scrollPx); return true }
                    currentSession.stage == AuthStage.LOGIN -> { loginPage.smoothScrollBy(0, scrollPx); return true }
                    currentSession.stage == AuthStage.CAR_PICKER -> { carPickerPage.smoothScrollBy(0, scrollPx); return true }
                    controlSubSheet.isShowing() || seatDetailOverlay.isShowing() || topDownDiagnostic.isShowing() -> return true
                    digitalKeySheet.isShowing() -> { digitalKeySheet.scrollByCrown(scrollPx); return true }
                    quickControlsDrawer.isShowing() -> { quickControlsDrawer.scrollByCrown(scrollPx); return true }
                    seatComfortDrawer.isShowing() -> { seatComfortDrawer.scrollByCrown(scrollPx); return true }
                    carousel.currentIndex == 0 -> { settingsPage.scrollView.smoothScrollBy(0, scrollPx); return true }
                    carousel.currentIndex == 1 -> return true
                    carousel.currentIndex == 2 -> { handleCrownTempDelta(delta); return true }
                    carousel.currentIndex == 3 -> { chargingPage.scrollView.smoothScrollBy(0, scrollPx); return true }
                    else -> return false
                }
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_STEM_1 || keyCode == KeyEvent.KEYCODE_STEM_2) {
            if (event.repeatCount > 0) return true
            if (confirmOverlay.isShowing()) {
                if (confirmOverlay.canConfirmViaKey()) {
                    confirmOverlay.dismiss(confirmed = true)
                    syncCarouselLock()
                }
                return true
            }
            if (pendingReceiptOverlay.visibility == View.VISIBLE || currentSession.stage != AuthStage.COCKPIT) {
                return true
            }
            if (controlSubSheet.isShowing() || seatDetailOverlay.isShowing() || digitalKeySheet.isShowing() || topDownDiagnostic.isShowing() ||
                quickControlsDrawer.isShowing() || seatComfortDrawer.isShowing()
            ) {
                handleBack()
                return true
            }
            when (carousel.currentIndex) {
                1 -> {
                    WatchHaptics.tap(this)
                    if (currentSession.loggedIn) {
                        WatchCloudSession.refreshSnapshot()
                    } else {
                        digitalKeyController.refreshKeyStatus()
                    }
                }
                2 -> {
                    val st = CockpitStore.state
                    if (st.capabilities.canAirControl && st.controlsInteractive) {
                        WatchHaptics.tap(this)
                        val action = if (st.acRunning == true) {
                            CloudAction.AirOff
                        } else {
                            val temp = if (st.capabilities.canAirTemp) st.targetTempC else 24.0f
                            CloudAction.AirOn(temperatureC = temp, minutes = 10)
                        }
                        WatchCloudSession.submitAction(action)
                    }
                }
                else -> carousel.setPage(1, animate = true)
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun scheduleWindowToMinutes(window: String): Pair<Int, Int> {
        val m = Regex("""^(\d{1,2}):(\d{2})\s*-\s*(\d{1,2}):(\d{2})$""").matchEntire(window.trim())
        if (m != null) {
            val sh = m.groupValues[1].toIntOrNull() ?: 23
            val sm = m.groupValues[2].toIntOrNull() ?: 0
            val eh = m.groupValues[3].toIntOrNull() ?: 7
            val em = m.groupValues[4].toIntOrNull() ?: 0
            if (sh in 0..23 && sm in 0..59 && eh in 0..23 && em in 0..59) {
                val start = sh * 60 + sm
                val end = eh * 60 + em
                val dur = ((end - start) + 1440) % 1440
                if (dur > 0) return start to dur
            }
        }
        return when (window) {
            "00:00 - 06:00" -> 0 to 360
            "22:00 - 06:00" -> 22 * 60 to 480
            else -> 23 * 60 to 480
        }
    }

    private fun formatScheduleWindow(startMinute: Int, durationMinutes: Int): String {
        val start = ((startMinute % 1440) + 1440) % 1440
        val end = ((start + durationMinutes.coerceAtLeast(1)) % 1440 + 1440) % 1440
        return String.format(java.util.Locale.ROOT, "%02d:%02d - %02d:%02d", start / 60, start % 60, end / 60, end % 60)
    }

    private fun daysToScheduleCycle(days: List<Int>, platform: Int): String {
        val uniq = days.toSet()
        return when {
            uniq.size >= 7 -> "每天"
            platform != 2 && uniq == setOf(1, 2, 3, 4, 5) -> "工作日"
            else -> "仅一次"
        }
    }

    private fun scheduleCycleToDays(cycle: String): List<Int> = when (cycle) {
        "每天" -> listOf(1, 2, 3, 4, 5, 6, 7)
        "工作日" -> listOf(1, 2, 3, 4, 5)
        else -> emptyList()
    }

    private fun loadSavedColor() {
        val prefs = getSharedPreferences("wristlink_prefs", Context.MODE_PRIVATE)
        val savedId = prefs.getString("body_color", null)
        val color = CarBodyColor.entries.firstOrNull { it.id == savedId } ?: CarBodyColor.BASALT_GRAY
        val primaryHold = prefs.getBoolean("primary_hold_to_execute", true)
        CockpitStore.state = CockpitStore.state.copy(bodyColor = color, primaryHoldToExecute = primaryHold)
    }

    private fun saveColor(color: CarBodyColor) {
        getSharedPreferences("wristlink_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("body_color", color.id)
            .apply()
    }

    private fun savePrimaryHold(enabled: Boolean) {
        getSharedPreferences("wristlink_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("primary_hold_to_execute", enabled)
            .apply()
    }
}
