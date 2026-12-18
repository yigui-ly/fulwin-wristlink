# 风云腕联 · Fulwin WristLink

面向奇瑞风云的**非官方、非商业开源**安卓手表车控应用（v1.0.0），提供纯黑 OLED 圆屏驾驶舱、奇瑞云端车控与本地蓝牙数字钥匙能力。

> [!IMPORTANT]
> **适配范围声明**：本项目**仅针对 2025 款奇瑞风云 A9L 与 OPPO Watch X2**（1.50 英寸 466×466 圆屏，ColorOS Watch 7.0 / Android 11 API 30，`armeabi-v7a`）进行了适配与真机验证。其他奇瑞车型、年款或其他品牌/系统版本的智能手表均未做适配测试，不保证界面布局、云控字段或蓝牙钥匙功能的可用性。

> [!NOTE]
> **非商业开源与免责声明**：本软件为个人开源项目，非商业软件，不提供商业担保或商业服务，与奇瑞汽车（Chery）、OPPO、银基（Ingeek）等厂商无任何官方关联。严禁用于任何未经车主授权的车辆访问或控制；使用本项目所产生的一切风险由使用者自行承担。

## 核心能力

- **纯黑 OLED 圆屏驾驶舱（`:watch`）**：针对 OPPO Watch X2 466×466 圆屏定制，包含四屏横向轮播（主控首页、空调、充电与预约、系统设置）、主页上滑快捷车控抽屉、空调上滑座椅/方向盘抽屉、全屏俯视四轮胎压与门窗告警诊断，以及 6 款官方车色实车图切换。
- **硬件交互与防误触**：支持 L1（单击）/ L2（0.8 秒长按蓄力环）/ L3（全屏二次确认）分级风控；空调页支持旋转表冠精细调温（`0.025` 低敏步进，每 0.5℃ 线性马达震动反馈），主页自动屏蔽表冠防误触。
- **奇瑞云控接入（`:chery-sdk`）**：集成 Chery Cloud SDK v0.15.2，支持奇瑞账号登录、多车切换、离线 PHEV 演示、NTSP/DTSP/STSP 能力门控、自动回执轮询与按钮状态点亮，会话与票据经 Android Keystore 加密落盘。
- **本地蓝牙数字钥匙与无感接近（`:digital-key`）**：支持独立 Keystore 加密仓、车端 BLE 协议通讯、后台自动建链（连接成功后弹出通知并震动提示）、近车自动解锁/离车自动落锁及手动蓝牙车控；设计上通过家人授权为手表独立持钥，保留原手机钥匙。

## 快速开始

在 Windows（PowerShell 7）或已配置 Android SDK 36 + JDK 21 的环境中，进入 [android/](android/) 目录执行：

```powershell
Set-Location android
.\gradlew.bat :digital-key:testDebugUnitTest :watch:testDebugUnitTest :watch:assembleDebug
```

构建产物位于 `android/watch/build/outputs/apk/debug/watch-debug.apk`。详细构建、ADB 安装与测试说明见 [开发与构建](docs/development.md)。

## 隐私与安全说明

- 账号密码仅用于登录鉴权，不写入代码仓库；会话、选车状态、待确认票据与本地数字钥匙材料均通过 Android Keystore 加密保存在应用私有免备份目录。
- 公开仓库不含任何真实账号、VIN、蓝牙 MAC、令牌、钥匙材料或签名文件；文档与测试中的标识均为脱敏示例。
- **关于原生库 `libcarkey.so`**：厂商原生库不随本仓库分发（已在 `.gitignore` 中排除）。如需在本地构建并使用本地蓝牙数字钥匙，请由使用者自行准备该库文件并遵守相关软件许可协议。

## 专项文档

| 文档 | 内容 |
| --- | --- |
| [开发与构建](docs/development.md) | 工具链、模块入口、构建/测试/ADB 安装与常见排障 |
| [圆屏界面与交互](docs/watch-ui.md) | OLED 视觉规范、四屏轮播与抽屉结构、6 色实车资源、表冠与防误触 |
| [云控 SDK 接入](docs/cloud-sdk.md) | 登录、车辆与权限门控、会话存储、指令与回执轮询 |
| [车控状态读回对照](docs/control-state.md) | NTSP/DTSP/STSP 车况字段映射与能力覆盖说明 |
| [数字钥匙与接近感应](docs/digital-key.md) | 本地 BLE 数字钥匙架构、后台自动连接提醒、安全注意事项与实车验收清单 |
| [真机适配与验证](docs/watch-validation.md) | OPPO Watch X2 与 2025 款风云 A9L 硬件基线及验证范围说明 |

## 参考上游与开源协议

- **智联车控（zhilian-car-control）**：圆屏交互与联网车控参考实现。[手表模块（参考版本）](https://github.com/q10283245/zhilian-car-control/tree/c26482fd9cac42fb385446e4134a683f0f57d4d3/android/watch)
- **Chery Cloud SDK**：Kotlin 云控 SDK（v0.15.2，MIT 许可）。[SDK（参考版本）](https://github.com/q10283245/chery-cloud-sdk/tree/48624543bab368e6a8b36bc4ed8dde8b3849cc81)

本项目基于 [MIT License](LICENSE) 开源。
