# 车控状态读回与平台覆盖

`WatchCloud.snapshot` 按本次车况重建 `VehicleStatus`。A 表示代码有可用的读回路径；B 表示在所核对的资料中缺少该平台的返回样本或明确枚举。同一项可能仅在部分车型达到 A。三平台合成测试验证解析行为，实车是否上报、数值语义是否一致仍取决于车型。

| 控制项 | A · 可读字段与规则 | B · 刷新后可能未知的范围 |
| --- | --- | --- |
| 哨兵 | NTSP 既有能力解析识别 `sentinelMode`。现读 `sentinelMode` 或 `sentryMode`。按车主指定规则，1、true、on 为开，0、false、off 为关，兼容数字与字符串。其他值未知。 | A9L 尚无开关成对采样。DTSP/STSP 仅在响应出现同名字段时解析。STSP 的 `REMOTE_SENTINE_MODE` 是命令，`guardMode` 的含义也待确认。 |
| 方向盘加热 | NTSP 已识别的 `steeringWheelState`、显式 `steeringWheelHeat` 按上述开关规则。 | 各车型回传枚举仍需实车核对。DTSP 当前没有控制入口。STSP 有下发协议，缺少读回样本。 |
| 主驾、副驾座椅 | 主驾 `dSeatHeatingState` / `dSeatVentilateState`，副驾用 `p` 前缀。接受 0–3 整数档位。 | NTSP 原有能力识别引用了这些键。DTSP SDK 将控制参数译为这些键。DTSP/STSP 尚无三平台等价回报的承诺。 |
| 左后、右后座椅 | 左后 `lSeatHeatingState2` / `lSeatVentilateState2`，右后用 `r` 前缀。各座独立。加热或通风档位为 1–3 时给出对应模式；两个通道都为 0 才给出 OFF。 | 仅一个通道报 0、两个同时报活动档位、仅有无效档位时，座位在 map 中缺席。STSP 上游只支持前排通风下发。 |
| 极速降温、极速升温 | 快照明确返回 `rapidCool` / `rapidHeat` 时可读。演示车支持。 | 三个平台均未找到稳定回报的实车样本。普通空调开关、目标温度及 STSP 的 `quickCoolDown` / `quickWarmUp` 命令都不足以判定模式。 |
| 预约充电开关、时段、周期、上限 | NTSP 在有此控制能力时补读 `/asd/v1/vehicle/charge`。读 `mainSwitch` 与 `chargeAppointPlans[]` 内的 `switchStatus`、`startTime`（当天第几分钟）、`timeConsuming`（分钟）、`cycleData`（1–7）、`targetSoc`（%）。保留多条计划。车况直接给出 `chargeScheduleEnabled` 或计划表时也可读。 | 上游有 NTSP 查询接口及 QQ3 契约样本，A9L 实际返回仍待核实。查询失败保留主快照。DTSP/STSP 暂无已核实的查询。计划启用与总开关独立，计划目标和即时充电上限独立。 |
| 车锁 | `locked`；奇瑞公共 `doorLock` 0 锁、1 解锁。STSP SDK 先把原始 1 锁、2 解锁归一化。 | 缺失或未知码保持未知。 |
| 尾门、机盖、四门 | `trunkOpen` / `hoodOpen` 及各门显式开关；NTSP `trunkDoor`、`hood` 与 `frontLeftDoor`、`frontRightDoor`、`backLeftDoor`、`backRightDoor` 为 1 开、0 关。STSP 尾门先由 SDK 将原始 1 开、2 关转换成 1 开、0 关。 | DTSP 等未核实的数字枚举保持未知，尾门电机指令不能代替门触点。 |
| 天窗 | `sunroofOpen` 或 `sunroofState` 明确布尔值、open/closed。 | 三平台无统一数字枚举。通风和全开也不能仅靠打开标志区分。 |
| 四窗及汇总 | 显式各窗标志；NTSP 的 `frontLeftWindowState`、`frontRightWindowState`、`backLeftWindowState`、`backRightWindowState` 为 0/2 关闭、1 未关、3 打开。NTSP 汇总 `windowStatus` 为 0 关、1 开、2 通风。任一已知开窗优先。 | DTSP/STSP 数字窗位未经核实。只知道部分窗已关，且没有汇总时，整车窗况未知。 |
| 空调运行、目标温度 | `acRunning`；NTSP/DTSP 使用现有 `airState` 0 开、1 关。温度取 `acTargetTempC`、`airTargetTemperature`、`mainAcTemperature` 或 `lAreaTemp`。 | STSP 的数字 `airState` 不参与判定；各车型未必提供目标温度。 |
| 正在充电、功率、剩余时间、即时上限 | `charging` 或布尔/命名状态 `chargingState`（charging/not_charging）；`chargePowerKw`（kW）；`chargeRemainMinutes` / `remainingChargeMinutes` / 既有兼容键 `remainingCharge`；`chargeLimitPercent` / `targetSoc`（0–100%）。 | 未找到全平台数字充电枚举或功率换算规范。旧键 `remainingCharge` 的分钟单位未获上游跨车型确认。 |
| 外后视镜折叠、尾翼、座椅按摩 | 当前没有已核实的读回映射及表端控制动作。 | 三平台均为 B，能力默认关闭。 |
| 鸣笛闪灯寻车 | 一次性命令，使用执行回执。 | 无持续开关可同步。 |

## 指令编码和 UI 接入

NTSP 哨兵命令传整数 `controlType` 1/0，方向盘加热传字符串 `"1"/"0"`。NTSP/DTSP 的四座控制档位为 0–3。STSP 哨兵及方向盘命令转换为 1 开、2 关，单座关闭使用扩展值 8。预约充电在 NTSP 写 `mainSwitch` 和计划数组，在 STSP 生成 `CHARGE_TYPE` 命令。解析器只读取本次查询返回的数据。

新增的 `VehicleStatus` 字段及签名如下：

```kotlin
val sentryMode: Boolean?
val steeringWheelHeat: Boolean?
val seats: Map<SeatZone, SeatStatus> // SeatStatus(mode: SeatMode, level: Int)
val rapidCool: Boolean?
val rapidHeat: Boolean?
val chargeScheduleEnabled: Boolean?
val chargePlans: List<ChargePlanStatus>?
val frontLeftWindowOpen: Boolean?
val frontRightWindowOpen: Boolean?
val rearLeftWindowOpen: Boolean?
val rearRightWindowOpen: Boolean?
```

`ChargePlanStatus` 包含 `enabled: Boolean?`、`startMinute: Int?`、`durationMinutes: Int?`、`repeatDays: List<Int>?`、`targetSoc: Int?`。缺失计划表返回 null，已返回的空表返回空列表。UI 每次刷新应替换当前已选车辆的状态，空值显示「未上报」，在现有能力许可下提供明确的开启和关闭操作。座位无读数时，仍可分别展示受支持的加热或通风操作。

## 真机核对

车机切换哨兵后刷新手表，查看应用诊断日志中的 `[STATE_RAW]`。每次成功读取车况记录一条，仅收录白名单开关和档位。省略未出现的键，保留显式 null，屏蔽任意文本、复合对象和长数字。对照开、关两次原始值可确认该车的枚举方向。

字段字典与 STSP 归一化见[上游 SDK 车况对照](https://github.com/q10283245/chery-cloud-sdk/blob/48624543bab368e6a8b36bc4ed8dde8b3849cc81/docs/vehicle-state-fields-zh.md)。写入映射见[座椅协议](https://github.com/q10283245/chery-cloud-sdk/blob/48624543bab368e6a8b36bc4ed8dde8b3849cc81/SEAT_CONTROL.md)及 [STSP 功能表](https://github.com/q10283245/chery-cloud-sdk/blob/48624543bab368e6a8b36bc4ed8dde8b3849cc81/docs/stsp-features.md)。预约只读接口与窗位见 [NTSP 查询](https://github.com/q10283245/chery-cloud-sdk/blob/48624543bab368e6a8b36bc4ed8dde8b3849cc81/docs/ntsp-explicit-read.md)及[上游 Android 窗位解析](https://github.com/q10283245/zhilian-car-control/blob/c26482fd9cac42fb385446e4134a683f0f57d4d3/android/app/src/main/java/io/github/cherycontrol/VehicleWindows.kt)。
