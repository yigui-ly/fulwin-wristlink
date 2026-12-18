# 真机适配与验证

> [!IMPORTANT]
> 本项目 v1.0.0 **仅针对 2025 款奇瑞风云 A9L 与 OPPO Watch X2（OWW251）进行了适配与真机验证**。其他车型、年款或其他品牌/系统版本的智能手表均未测试。

## 适配设备基线

| 项目 | 实测参数 |
| --- | --- |
| 手表型号 | OPPO Watch X2（`OWW251`） |
| 操作系统 | ColorOS Watch 7.0（Android 11，API 30） |
| CPU ABI | `armeabi-v7a` |
| 屏幕规格 | 1.50 英寸 AMOLED 圆屏，466 × 466 px，320 dpi |
| 适配车型 | 2025 款奇瑞风云 A9L（NTSP `platform=0`） |
| 应用版本 | `io.github.yigui.fulwin.wristlink` v1.0.0（云控 SDK v0.15.2） |

## 验证范围摘要

| 模块 | 验证内容与结论 |
| --- | --- |
| 构建与静态检查 | `:digital-key:testDebugUnitTest`、`:watch:testDebugUnitTest`、`:watch:assembleDebug`、`:watch:lintDebug` 通过；冷启动 `MainActivity` 约 `0.8–1.0s`。 |
| 真实账号云控 | 在 OPPO Watch X2 上登录真实奇瑞账号并选择 2025 款风云 A9L，完整读取电量/油量、纯电/燃油/综合续航、车内温度、四轮胎压、门窗/尾门/机盖状态与上报时间；完成实车远程控车、自动回执轮询与按钮状态点亮、主页下拉刷新。 |
| 会话与加密存储 | 设备集成测试（`OK (9 tests)`）覆盖离线 PHEV 演示、NTSP/DTSP/STSP 能力门控与回执终态、Android Keystore 加密会话及多账号票据隔离。 |
| 圆屏界面与表冠 | 验证四屏横向轮播无首屏重叠、6 款官方车色黑底轴测/俯视原比例渲染、L1/L2/L3 防误触、主页屏蔽表冠误触、空调页表冠低敏调温（系数 `0.025`）与 0.5℃ 步进震动反馈。 |
| 本地 BLE 钥匙与后台扫描 | 验证 OPPO Watch X2（API 30，`armeabi-v7a`）对 A9L 车端 BLE 广播识别、系统配对、GATT 服务通信、独立 Keystore 加密仓、后台自动连接退避与连接成功通知震动逻辑；实车离线车控、驾驶授权与熄屏接近需按 [数字钥匙与接近感应](digital-key.md) 中的验收清单结合本机环境逐项复核。 |

构建与安装排障见 [开发与构建](development.md)。
