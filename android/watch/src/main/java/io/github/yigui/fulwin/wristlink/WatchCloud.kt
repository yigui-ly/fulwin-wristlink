package io.github.yigui.fulwin.wristlink

import android.content.Context
import io.github.yigui.fulwin.digitalkey.BleDiagLogger
import io.github.yigui.fulwin.digitalkey.WatchDigitalKeyController
import io.github.cheryvehiclesdk.CheryClient
import io.github.cheryvehiclesdk.CheryException
import io.github.cheryvehiclesdk.CheryFeatures
import io.github.cheryvehiclesdk.CommandTicket
import io.github.cheryvehiclesdk.Config
import io.github.cheryvehiclesdk.DTSPParameterException
import io.github.cheryvehiclesdk.DTSPWakeupException
import io.github.cheryvehiclesdk.Session
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal

class CloudProblem(message: String) : Exception(message)

/** In-memory session credentials passed to the digital key controller; never logged. */
class DigitalKeySessionCredentials(
    val phone: String?,
    val sdkToken: String?,
    val dtspUserId: String?,
    val accessToken: String? = null,
) {
    override fun toString(): String = "DigitalKeySessionCredentials(<redacted>)"
}

/** All calls are serialized by the watch UI's application-scoped worker. */
class WatchCloud internal constructor(
    private val context: Context,
    vaultAlias: String,
    private val newClient: ((CommandTicket) -> Unit) -> CheryClient
) {
    constructor(context: Context) : this(context, "wristlink.cloud.v1", { beforeSubmit ->
        CheryClient(Config.bundled(context), beforeSubmit = beforeSubmit)
    })
    private val vault = CloudVault(context, vaultAlias)
    private val saved = try { vault.read() } catch (_: Exception) {
        throw CloudProblem("无法读取本机加密记录。请解锁手表后重试。")
    }
    private val tickets = saved.optJSONObject("outstanding") ?: JSONObject()
    private var client = liveClient()
    private var phone = ""
    private var carsByVin = emptyMap<String, JSONObject>()
    private val lastStateByVin = mutableMapOf<String, JSONObject>()
    private var demoTicket: CommandTicket? = null
    private var submittingLabel: String? = null
    var demo = false
        private set
    val loggedIn get() = demo || phone.isNotEmpty()
    val accountScope: String get() = when {
        demo -> WatchDigitalKeyController.DEMO_ACCOUNT_SCOPE
        phone.isNotEmpty() -> phone
        else -> ""
    }

    @Synchronized fun digitalKeyCredentials(): DigitalKeySessionCredentials? {
        if (demo || phone.isEmpty()) return null
        val session = client.exportSession()
        val sdkToken = session.sdk.optString("sdk_token").takeIf { it.isNotBlank() }
        val dtspUserId = session.sdk.optString("dtspUserId").takeIf { it.isNotBlank() }
            ?: session.sdk.optString("userId").takeIf { it.isNotBlank() }
        return DigitalKeySessionCredentials(
            phone = phone.takeIf { it.isNotBlank() },
            sdkToken = sdkToken,
            dtspUserId = dtspUserId,
            accessToken = session.app.optString("accessToken").takeIf { it.isNotBlank() },
        )
    }
    private val ticket get() = if (demo) demoTicket else tickets.optJSONObject(phone)?.let {
        CommandTicket(it.getString("vin"), it.getString("seq"), it.getString("action"),
            it.getBoolean("accepted"), it.getInt("platform"))
    }
    internal val lastSelectedVin: String? get() = if (demo) null else saved.opt("selectedVin") as? String
    val pending get() = ticket != null
    val canQueryReceipt get() = !ticket?.seq.isNullOrBlank()
    val pendingLabel: String get() = ticket?.let {
        val name = when (it.action) {
            "find_car" -> "寻车"
            "air" -> "空调"
            "lock" -> "锁车"
            "unlock" -> "解锁"
            "air_on" -> "开启空调"
            "air_off" -> "关闭空调"
            "rapid_cool", "cooling_control" -> "一键降温"
            "rapid_heat", "heating_control" -> "一键升温"
            "window" -> "车窗"
            "window_close" -> "关闭车窗"
            "window_open" -> "开启车窗"
            "window_vent" -> "车窗通风"
            "tailgate" -> "尾门"
            "sunroof" -> "天窗"
            "seat" -> "座椅"
            "steering_wheel_control" -> "方向盘加热"
            "sentinel_mode" -> "哨兵模式"
            "charge_start_stop_control" -> "充电启停"
            "charge_limit", "charge_depth_control" -> "设置充电上限"
            "charge_schedule", "charge_appoint_control" -> "预约充电"
            else -> it.action
        }
        "$name · 尾号 ${it.vin.takeLast(4)}"
    }.orEmpty()

    init {
        saved.optString("session").takeIf { it.isNotEmpty() }?.let {
            val session = Session.fromJson(it)
            client.importSession(session)
            phone = session.phone
        }
    }

    private fun liveClient() = newClient(::recordTicket)

    private fun save() {
        if (demo) return
        if (phone.isEmpty()) saved.remove("session") else saved.put("session", client.exportSession().toJson())
        saved.put("outstanding", tickets)
        try { vault.write(saved) } catch (_: Exception) {
            throw CloudProblem("手表无法保存加密记录，请检查存储空间后重试。")
        }
    }

    private fun recordTicket(ticket: CommandTicket?) {
        val value = ticket?.let { current ->
            submittingLabel?.let { current.copy(action = it) } ?: current
        }
        if (demo) {
            demoTicket = value
            return
        }
        val previous = tickets.optJSONObject(phone)
        if (value == null) tickets.remove(phone)
        else tickets.put(phone, JSONObject().put("vin", value.vin).put("seq", value.seq)
            .put("action", value.action).put("platform", value.platform).put("accepted", value.accepted))
        try {
            save()
        } catch (failure: CloudProblem) {
            // A failed clear must keep blocking duplicate commands. If the server has
            // already issued a sequence, retain it in memory for a receipt lookup.
            if (value == null) tickets.put(phone, previous)
            else if (previous == null && !value.accepted) tickets.remove(phone)
            throw failure
        }
    }

    @Synchronized fun login(phone: String, password: String) {
        if (loggedIn) throw CloudProblem("请先退出当前账号。")
        val number = phone.trim()
        if (!number.matches(Regex("[0-9]{11}")) || password.isEmpty()) throw CloudProblem("请输入 11 位手机号和密码。")
        val next = liveClient()
        sdkCall { next.login(number, password) }
        this.phone = number
        client = next
        save()
    }

    @Synchronized fun useDemo() {
        if (loggedIn) throw CloudProblem("请先退出当前账号。")
        client = DemoCloud.create(context, ::recordTicket)
        demo = true
    }

    @Synchronized fun logout() {
        val wasDemo = demo
        client.clearSession()
        client = liveClient()
        demo = false
        phone = ""
        demoTicket = null
        carsByVin = emptyMap()
        lastStateByVin.clear()
        if (!wasDemo) {
            saved.remove("selectedVin")
            save()
        }
    }

    @Synchronized fun vehicles(): List<CloudCar> {
        carsByVin = emptyMap()
        val rows = sdkCall { client.vehicles() }
        carsByVin = rows.filter { it.optString("vin").matches(VIN) }.associateBy { it.getString("vin") }
        save()
        return carsByVin.map { (vin, row) ->
            val series = vehicleName(
                row,
                "standardName", "seriesName", "vehicleSeriesName", "carSeriesName", "carName", "vehicleName",
            ).orEmpty()
            val rawModel = vehicleName(row, "modelName", "vehicleTypeName", "seriesName") ?: series.ifBlank { "授权车辆" }
            val name = series.ifBlank { rawModel }
            val plate = vehiclePlate(
                row,
                "licensenum", "licensePlate", "plateNo", "plateNumber", "carNumber", "licenseNo", "vehiclePlate", "plate", "carLicense",
            ).orEmpty()
            val profile = CheryFeatures.profile(row)
            val ble = profile.getJSONObject("vehicle_configuration").getJSONObject("bluetooth_key")
            val dkType = ble.opt("dk_type")?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf { it.isNotBlank() }
            val dkVersion = ble.opt("dk_version")?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf { it.isNotBlank() }
            val bleMac = (row.opt("bleMac") as? String)?.trim()?.takeIf { it.isNotEmpty() && it != "0" }
            val hostName = (row.opt("hostName") as? String)?.trim()?.takeIf { it.isNotEmpty() && it != "0" }
            CloudCar(
                vin = vin,
                label = if (plate.isNotEmpty()) "$name · $plate" else "$name · ${vin.takeLast(4)}",
                modelName = name,
                platform = profile.optInt("platform", -1),
                supportControl = row.declaresRemoteControl(),
                hasBleConfig = ble.optBoolean("configuration_present"),
                dkType = dkType,
                dkVersion = dkVersion,
                bleMac = bleMac,
                hostName = hostName,
                seriesName = series.ifBlank { name },
                licensePlate = plate,
            )
        }
    }

    private fun vehicleName(row: JSONObject, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key ->
            (row.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        }?.replace(VIN, "车辆")?.take(28)

    private fun vehiclePlate(row: JSONObject, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key ->
            (row.opt(key) as? String)?.trim()?.takeIf {
                it.isNotEmpty() && it != "0" && !it.equals("null", ignoreCase = true) && !VIN.matches(it)
            }
        }?.take(16)

    @Synchronized fun snapshot(car: CloudCar): CloudSnapshot {
        val row = carsByVin[car.vin] ?: throw CloudProblem("请重新选择车辆。")
        val state = sdkCall { client.state(car.vin) }
        lastStateByVin[car.vin] = state
        val capabilities = readCapabilities(row, car.vin, state)
        if (!demo) saved.put("selectedVin", car.vin)
        save()
        val platform = row.optInt("platform", -1)
        val schedule = if (platform == 0 && capabilities.canChargeSchedule) try {
            (sdkCall { client.qqChargeSchedule(car.vin) } as? JSONObject)?.takeIf {
                !it.has("vin") || it.opt("vin") == car.vin
            }
        } catch (_: CloudProblem) {
            null // Optional read. The main vehicle snapshot remains usable.
        } else null
        BleDiagLogger.forApp(context).log("STATE_RAW", controlStateDiagnostic(state, platform, schedule))
        return cloudSnapshot(state, platform, capabilities, schedule)
    }

    private fun readCapabilities(
        row: JSONObject,
        vin: String,
        state: JSONObject? = lastStateByVin[vin]
    ): VehicleCapabilities {
        val raw = try {
            sdkCall { client.permissions(vin) }
        } catch (failure: CloudProblem) {
            return vehicleCapabilities(row, null, failure.message, state)
        }
        return vehicleCapabilities(row, raw, state = state)
    }

    @Synchronized fun submit(car: CloudCar, action: CloudAction) {
        if (pending) throw CloudProblem("已有待确认指令，请先核对原回执。")
        val row = carsByVin[car.vin] ?: throw CloudProblem("请重新选择车辆。")
        if (!row.declaresRemoteControl()) throw CloudProblem(UNSUPPORTED)
        val capabilities = readCapabilities(row, car.vin)
        if (!capabilities.supports(action)) throw CloudProblem(UNSUPPORTED)
        submittingLabel = action.label
        val platform = row.optInt("platform", -1)
        try {
            val issued = try {
                issue(row, car.vin, action, capabilities)
            } catch (error: Exception) {
                val detail = when (error) {
                    is CheryException -> "CheryException(kind=${error.kind}, code=${error.code})"
                    else -> error::class.java.simpleName
                }
                if (!demo) runCatching {
                    BleDiagLogger.forApp(context).log("CMD", "submit failed action=${action.label} platform=$platform err=$detail")
                }
                throw submissionProblem(error)
            }
            if (!demo) runCatching {
                BleDiagLogger.forApp(context).log("CMD", "submit ok action=${action.label} platform=$platform accepted=${issued.accepted} hasSeq=${issued.seq.isNotBlank()}")
            }
            recordTicket(issued)
        } finally {
            submittingLabel = null
        }
    }

    private fun submissionProblem(error: Exception): CloudProblem {
        if (error is CheryException && error.ticket != null) recordTicket(error.ticket)
        else if (error is DTSPParameterException || error is DTSPWakeupException ||
            (error is CheryException && (error.kind in setOf("business", "authentication") ||
                (error.kind == "http" && error.code.toIntOrNull() in 400..499)))) recordTicket(null)
        return if (pending) CloudProblem("执行结果待确认，请核对原指令。") else problem(error)
    }

    private fun issue(row: JSONObject, vin: String, action: CloudAction, capabilities: VehicleCapabilities): CommandTicket {
        val platform = row.optInt("platform", -1)
        val controls = client.controls
        return when (action) {
            CloudAction.FindCar -> controls.findCar(JSONObject().put("controlType", 3), vin, true)
            CloudAction.Lock -> client.lock(vin)
            CloudAction.Unlock -> client.unlock(vin, true)
            is CloudAction.AirOn, CloudAction.AirOff -> {
                val params = JSONObject().put("airControlType", if (action is CloudAction.AirOn) "1" else "0")
                if (action is CloudAction.AirOn) {
                    require(action.temperatureC in 16f..32f && action.minutes > 0)
                    params.put("temperature", BigDecimal(action.temperatureC.toString()).stripTrailingZeros().toPlainString())
                        .put("times", action.minutes.toString())
                }
                if (platform == 0) params.put("airType", row.optString("airType").takeIf { it in setOf("0", "1") } ?: "0")
                controls.air(params, vin, true)
            }
            is CloudAction.RapidCool -> if (platform == 2) {
                stspFeature(row, vin, "rapid_cool", JSONObject().put("enabled", action.enabled.wireInt()))
            } else controls.coolingControl(JSONObject().put("mainSwitch", action.enabled.wireInt()), vin, true)
            is CloudAction.RapidHeat -> if (platform == 2) {
                stspFeature(row, vin, "rapid_heat", JSONObject().put("enabled", action.enabled.wireInt()))
            } else controls.heatingControl(JSONObject().put("mainSwitch", action.enabled.wireInt()), vin, true)
            CloudAction.WindowClose -> client.controlWindows("close", vin)
            CloudAction.WindowOpen -> client.controlWindows("open", vin)
            CloudAction.WindowVent -> client.controlWindows("vent", vin)
            is CloudAction.Tailgate -> client.controlTailgate(if (action.open) "open" else "close", vin, true)
            is CloudAction.Sunroof -> {
                val mode = when (action.mode) {
                    "close" -> "0"
                    "open" -> "1"
                    "vent" -> "2"
                    else -> throw CloudProblem(UNSUPPORTED)
                }
                val type = if (platform == 0 && row.optString("sunroofType") == "1") "1" else "0"
                controls.sunroof(JSONObject().put("skylightType", type).put("controlType", mode), vin, true)
            }
            is CloudAction.Seat -> {
                require(action.level in 0..3 && (action.mode != SeatMode.OFF || action.level == 0))
                val params = JSONObject()
                if (action.mode == SeatMode.HEAT || (action.mode == SeatMode.OFF && action.zone in capabilities.heatZones)) {
                    params.put("${action.zone.wirePrefix}SeatHeating", action.level.toString())
                }
                if (action.mode == SeatMode.VENT || (action.mode == SeatMode.OFF && action.zone in capabilities.ventZones)) {
                    params.put("${action.zone.wirePrefix}SeatAiry", action.level.toString())
                }
                controls.seat(params, vin, true)
            }
            is CloudAction.SteeringWheelHeat -> controls.steeringWheelControl(
                JSONObject().put("controlType", action.enabled.wireInt().toString()), vin, true
            )
            is CloudAction.SentryMode -> if (platform == 2) {
                stspFeature(row, vin, "sentinel_mode", JSONObject().put("enabled", action.enabled.wireInt()))
            } else controls.sentinelMode(JSONObject().put("controlType", action.enabled.wireInt()), vin, true)
            is CloudAction.ChargeSchedule -> chargeSchedule(row, vin, action)
            is CloudAction.ChargeStartStop ->
                controls.chargeStartStopControl(JSONObject().put("controlType", action.start.wireInt().toString()), vin, true)
            is CloudAction.ChargeLimit -> {
                require(action.soc in 0..100)
                if (platform == 2) stspFeature(row, vin, "charge_limit", JSONObject().put("soc", action.soc))
                else controls.chargeDepthControl(JSONObject().put("depth", action.soc.toString()), vin, true)
            }
        }
    }

    private fun chargeSchedule(row: JSONObject, vin: String, schedule: CloudAction.ChargeSchedule): CommandTicket {
        val days = schedule.repeatDays
        require(days.distinct().size == days.size && days.all { it in 1..7 })
        require(schedule.targetSoc in 0..100)
        val enabled = schedule.enabled.wireInt()
        if (schedule.enabled) require(schedule.startMinute in 0..1439 && schedule.durationMinutes in 1..1440)
        if (row.optInt("platform") == 2) {
            if (days.isNotEmpty() && days.size != 7) throw CloudProblem("此平台预约充电仅支持单次或每天重复。")
            val params = JSONObject().put("enabled", enabled).put("repeat", days.isNotEmpty().wireInt())
            if (schedule.enabled) params.put("start_minute", schedule.startMinute).put("duration_minutes", schedule.durationMinutes)
            else params.put("soc", schedule.targetSoc)
            return stspFeature(row, vin, "charge_schedule", params)
        }
        val params = JSONObject().put("mainSwitch", enabled)
        if (schedule.enabled) {
            val plan = JSONObject().put("switchStatus", 1).put("startTime", schedule.startMinute)
                .put("timeConsuming", schedule.durationMinutes).put("cycleData", JSONArray(days))
                .put("targetSoc", schedule.targetSoc)
            params.put("chargeAppointPlans", JSONArray().put(plan))
        }
        return client.controls.chargeAppointControl(params, vin, true)
    }

    private fun stspFeature(row: JSONObject, vin: String, name: String, params: JSONObject): CommandTicket {
        val code = (row.opt("modelCode") as? String)?.takeIf { it.isNotBlank() }
        val pcode = row.opt("pcode") as? String ?: ""
        return if (code == null) client.submitSTSPFeature(vin, name, params, pcode = pcode)
        else client.submitSTSPFeature(vin, name, params, modelCode = code, pcode = pcode)
    }

    @Synchronized fun receipt(): String {
        val current = ticket ?: throw CloudProblem("没有待查询的回执。")
        if (current.seq.isBlank()) throw CloudProblem("云端未返回回执编号，请核对车辆实际状态。")
        val result = sdkCall { client.commandResult(current) }
        if (!demo) runCatching {
            BleDiagLogger.forApp(context).log(
                "CMD",
                "receipt action=${current.action} platform=${current.platform} status=${result.status} result=${result.result} reasons=${result.reasons}"
            )
        }
        return when (result.status) {
            "success" -> { recordTicket(null); "执行成功" }
            "failed" -> { recordTicket(null); "执行失败" }
            else -> "仍在处理，请稍后查询"
        }
    }

    @Synchronized fun acknowledgeUnknown() = recordTicket(null)

    private inline fun <T> sdkCall(block: () -> T): T =
        try { block() } catch (failure: Exception) { throw problem(failure) }

    private fun problem(error: Exception): CloudProblem {
        val message = when (error) {
            is CloudProblem -> return error
            is CheryException -> when (error.kind) {
                "authentication" -> "账号认证失败，请重新登录。"
                "unsupported" -> UNSUPPORTED
                "network", "timeout" -> "网络不可用或请求超时。"
                "business", "http" -> {
                    val code = error.code.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,12}")) }
                    if (code == null) "服务未接受请求。" else "服务未接受请求（$code）。"
                }
                else -> "未能确认云端响应。"
            }
            is IOException -> "无法连接云服务，请检查手表网络。"
            is DTSPWakeupException -> "车辆唤醒失败。"
            is DTSPParameterException -> "车辆平台拒绝了请求参数。"
            is IllegalArgumentException -> "操作参数无效。"
            else -> "请求未能完成，请检查账号、车辆或网络。"
        }
        return CloudProblem(message)
    }

    private fun Boolean.wireInt() = if (this) 1 else 0

    private companion object {
        val VIN = Regex("[A-HJ-NPR-Z0-9]{17}")
        const val UNSUPPORTED = "当前车辆或平台不支持此操作。"
    }
}
