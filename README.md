# 通用扫码输入桥

**用手机摄像头扫码，通过广播把条码交给接收方应用。** 无需 root，不修改接收方应用。

---

## 这是什么

这个 App 把手机摄像头当成扫码输入设备：识别条码后，以广播的形式发送给接收方应用。
广播 action、extra 与目标包名均可配置，默认使用系统扫码服务的通用标准值。

- 不修改接收方应用，不重打包，不破坏签名
- 通过系统公开的进程间通信（广播）协作；默认不限定接收方，也可只投递到指定包名
- 扫码界面是**悬浮窗**而非 Activity，避免接收方应用进入后台后无法弹出扫码界面

## 技术栈

| 环节 | 选型 |
|---|---|
| 解码 | **Google ML Kit** `com.google.mlkit:barcode-scanning:17.3.0`（捆绑式，离线） |
| 相机 | Camera1 API，全部操作在独立 HandlerThread |
| 界面 | WindowManager 悬浮窗（`TYPE_APPLICATION_OVERLAY`） |
| 保活 | 前台服务，`foregroundServiceType="camera"` |
| 构建 | Gradle 8.7（Wrapper）+ AGP 8.1.4 |

## 构建

### 1. 环境要求

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 17 | AGP 8.x 要求 |
| Gradle | 8.7 | 仓库自带 Wrapper，无需本地安装 |
| Android SDK | platform 34 + build-tools 34.0.0 | `compileSdk 34` |

### 2. 配置 SDK 路径

```bash
cp local.properties.example local.properties
# 编辑 local.properties，把 sdk.dir 指向你机器上的 Android SDK
```

Windows 下反斜杠要写成双反斜杠。

### 3. 广播配置（可选）

在 `local.properties` 中按需覆盖，构建时会注入 `BuildConfig`：

```properties
scan.action=com.android.scanservice.scancontext
scan.extra=Scan_context
target.package=<接收方应用包名>
```

- `scan.action` / `scan.extra`：广播 action 与条码 extra 的键名。
  留空时使用上面列出的系统扫码服务标准值。
- `target.package`：留空（默认）时**不限定接收方**，任何监听相同 action 的应用都能收到；
  填写包名后通过 `setPackage` 只投递给该应用，适合受控设备。

修改后需重新构建 APK 才会生效。

### 4. 构建

Windows：

```bat
gradlew.bat assembleRelease
```

macOS / Linux：

```bash
./gradlew assembleRelease
```

首次运行 Wrapper 会自动下载 Gradle 8.7。产物：`app/build/outputs/apk/release/app-release.apk`

### 5. 签名

签名配置从本机的 `keystore.properties` 读取，该文件不入库：

```bash
cp keystore.properties.example keystore.properties
# 填入 storeFile / storePassword / keyAlias / keyPassword
```

`keystore.properties` 缺失时 release 构建会产出未签名 APK；
正式分发前请务必提供自己的 keystore 与口令。

> **applicationId 不可随意更改**，改了就无法覆盖升级。
> **keystore 不可丢失**，丢了只能卸载重装。

## 目录

```
app/src/main/java/.../
├── ScanPanel.java       悬浮窗 + 相机 + 解码 + 表决（核心，约 1370 行）
├── OverlayService.java  悬浮球 + 前台服务 + 模型预热（约 400 行）
├── MainActivity.java    设置界面（约 200 行）
├── Bridge.java          广播发送（action / extra / 目标包名）
└── ViewfinderView.java  取景框（静态绘制）

keystore/                 签名密钥（不入库）
apk/                      已构建的安装包与历史版本（不入库）
keystore.properties.example  签名配置模板（口令留空）
LICENSE                   Apache License 2.0
THIRD_PARTY_NOTICES.md    第三方组件声明
```

## 版本

当前 `4.4`（versionCode 31）。改版本号在 `app/build.gradle`，`versionCode` 每次 +1。

| 版本 | 说明 |
|---|---|
| 4.4 | 修复 Android 6.0 以下启动崩溃；广播 action / extra / 目标包名改为本地配置（默认使用系统标准值且不限定接收方）；解码增加超时复位；签名配置外置；补齐 Wrapper、LICENSE 与第三方声明 |

## 合规与免责

- 仅通过系统公开广播接口协作，不包含、不修改任何第三方代码
- 仅限用于你有权使用的系统
- **系统扫码接口的标准值可能随系统升级而变化**；若升级后扫码无反应，需重新核对并配置
  `Bridge` 使用的 action、extra 与目标包名
- 本项目按 Apache License 2.0 提供，不附带任何担保
