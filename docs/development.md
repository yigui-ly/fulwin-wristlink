# 开发与构建

## 工具链与环境

- Gradle 工程根目录为 [android/](../android/)。
- 使用 Gradle Wrapper 9.6.1、Android Gradle Plugin 9.3.1（内置 Kotlin）、Android SDK Platform 36，推荐使用 JDK 21。
- 最低支持版本为 Android 8（API 26），首发适配目标为 **OPPO Watch X2**（Android 11 / API 30，`armeabi-v7a`）。
- 在 Android Studio 的 SDK Manager 安装 SDK Platform 36 和对应构建工具。命令行可通过 `ANDROID_HOME` 指定 SDK 目录，或在本地 `android/local.properties` 配置 `sdk.dir`（Windows 示例：`sdk.dir=C\:/Android/Sdk`，该文件不入库）。

## 可选原生库说明（`libcarkey.so`）

本仓库不包含厂商原生库文件（`.gitignore` 已排除 `**/jniLibs/**/*.so`）。若仅体验联网云控或离线演示，直接编译即可；如需在本地手表使用蓝牙数字钥匙，请由使用者自行准备对应 `armeabi-v7a` 架构的 `libcarkey.so` 并放置于：

```text
android/watch/src/main/jniLibs/armeabi-v7a/libcarkey.so
```

## 本地构建与单元测试

在仓库根目录使用 PowerShell 7 执行：

```powershell
Set-Location android
.\gradlew.bat :digital-key:testDebugUnitTest :watch:testDebugUnitTest :watch:assembleDebug :watch:lintDebug
```

Debug APK 输出位于 `android/watch/build/outputs/apk/debug/watch-debug.apk`。Wrapper 优先使用国内镜像下载并校验固定发行包 SHA-256。

## 安装到指定手表

启用手表的 ADB 调试并授权电脑。在 `android/` 目录执行以下命令（始终使用 `-s` 指定目标设备序列号）：

```powershell
adb devices -l
$watchId = '<手表序列号>'
adb -s $watchId install -r watch/build/outputs/apk/debug/watch-debug.apk
adb -s $watchId shell am start -W -n io.github.yigui.fulwin.wristlink/.MainActivity
```

## 运行设备集成测试

设备测试覆盖合成账号的 SDK 登录、Keystore 会话恢复、演示车况与指令回执。先编译测试包再安装运行：

```powershell
.\gradlew.bat :watch:assembleDebugAndroidTest
adb -s $watchId install -r -t watch/build/outputs/apk/androidTest/debug/watch-debug-androidTest.apk
adb -s $watchId shell am instrument -w io.github.yigui.fulwin.wristlink.test/androidx.test.runner.AndroidJUnitRunner
```

## 模块与代码入口

- **`:watch`（手表应用）**
  - [MainActivity.kt](../android/watch/src/main/java/io/github/yigui/fulwin/wristlink/MainActivity.kt)：四屏横向轮播、上滑抽屉、全屏俯视诊断、表冠/实体键分发与驾驶舱状态。
  - `android/watch/src/main/java/io/github/yigui/fulwin/wristlink/ui/`：OLED 视觉主题与触觉封装（`WatchTheme.kt`）、表圈仪表环、轮播容器、四屏页面、抽屉、数字钥匙面板与确认遮罩。
  - [WatchCloud.kt](../android/watch/src/main/java/io/github/yigui/fulwin/wristlink/WatchCloud.kt)、[WatchCloudSession.kt](../android/watch/src/main/java/io/github/yigui/fulwin/wristlink/WatchCloudSession.kt)、[CloudVault.kt](../android/watch/src/main/java/io/github/yigui/fulwin/wristlink/CloudVault.kt)：奇瑞云控会话、能力解析、AES-GCM 原子落盘与回执轮询。
  - [BleProximityService.kt](../android/watch/src/main/java/io/github/yigui/fulwin/wristlink/BleProximityService.kt)、[BleProximityEngine.kt](../android/watch/src/main/java/io/github/yigui/fulwin/wristlink/BleProximityEngine.kt)、[CommandChannelRouter.kt](../android/watch/src/main/java/io/github/yigui/fulwin/wristlink/CommandChannelRouter.kt)、[WatchDigitalKeyRuntime.kt](../android/watch/src/main/java/io/github/yigui/fulwin/wristlink/WatchDigitalKeyRuntime.kt)：前台保活扫描、后台自动连接提醒、无感接近状态机与蓝牙/云控通道路由。
- **`:digital-key`（本地数字钥匙模块）**：BLE 帧编解码、车端协议会话、独立 Keystore 加密仓、权限/环境检查与表端开卡流程。
- **`:chery-sdk`（云控 SDK 模块）**：随工程源码编译的 Chery Cloud SDK v0.15.2（MIT 许可）。

## 常见构建排障

- **Lint 报 `PropertyEscape`**：检查 `android/local.properties` 中的 Windows 盘符转义（应为 `C\:/Android/Sdk`）。
- **Lint 报 `WearStandaloneAppFlag`**：确认 [AndroidManifest.xml](../android/watch/src/main/AndroidManifest.xml) 中 `com.google.android.wearable.standalone` 为 `true`。
- **资源链接报 `mipmap/ic_launcher not found`**：在 `android/` 执行 `.\gradlew.bat :watch:assembleDebug --rerun-tasks` 清理并重建资源任务。
