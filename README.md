# SimHub Phone Mobile

<p align="center">
  <img src="assets/branding/simhub-phone-icon.svg" width="96" height="96" alt="SimHub Phone" />
</p>

基于 **Flutter + 原生 `PhoneCore`** 的移动 SIP 软电话客户端（Android 当前可用；iOS 原生核心规划中）。

## 核心特性

- **标准 SIP + TLS + SRTP + 高清音频**：Android 原生内核基于 **baresip 4.14.0 + libre 4.14.0 + OpenSSL 3.0.16 + libopus 1.5.2（48 kHz 宽带 VoIP + FEC）+ Android AAudio + Rust `nnnoiseless` AI 降噪**（已配置 `verifyServer=true` 并加载 Android 系统 CA 信任库）。
- **扫码与配网链接即用**：支持直接扫码或粘贴配网链接（`/api/v1/provisioning/{token}`）、XML / `linphonerc` / JSON 或手动单号导入，无需在安装包内硬编码服务器或账号。
- **Android Keystore 安全落盘**：账号凭据与 Digest `HA1` 使用 Android Keystore AES-256-GCM 加密保存。
- **系统级通话、双向录音与后台保活**：集成前台常驻服务（`phoneCall|microphone`）、自管 Android Telecom `ConnectionService`、`AlarmManager` 锁屏保活与弱网切网重连、听筒防误触息屏、本地双向立体声 `.m4a` 通话录音、锁屏全屏来电提醒、蓝牙/听筒/扬声器切换、DTMF 与保持/恢复。
- **`PhoneCore` 架构隔离**：Flutter UI 与原生 SIP SDK 通过清晰的 `MethodChannel` / `EventChannel` 解耦。

## 本地开发与构建 Android APK

前置要求：Flutter（stable）、JDK 17、Android SDK + NDK 28、`cmake`、Rust 工具链（`aarch64-linux-android`）、`curl`。

1. 拉取 Dart 依赖并运行静态检查、Flutter 单元测试与 Rust DSP 单元测试：

   ```sh
   flutter pub get
   flutter analyze
   flutter test
   cargo test --manifest-path native/simhub-audio-dsp/Cargo.toml
   ```

2. 使用对应源码脚本编译默认 `baresip 4.14.0` 原生库（含 `libre` + `OpenSSL` + `libopus` + Rust `nnnoiseless` DSP）：

   ```sh
   ./scripts/build-baresip-android.sh --abis arm64-v8a
   ```

3. 构建 Android ARM64 Release APK

   ```sh
   flutter build apk --release --target-platform android-arm64 -PabiFilters=arm64-v8a
   ```

## 配置正式 Android 发布签名（GitHub Secrets）

默认本地无签名配置时会回退使用 debug 签名；公开正式分发前，建议生成正式签名密钥并写入 GitHub Repository Secrets（否则不同签名间无法覆盖安装升级）：

```sh
keytool -genkey -v -keystore simhub-release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias simhub
base64 -w 0 simhub-release.jks
```

在仓库 **Settings -> Secrets and variables -> Actions** 中配置以下 4 个 Secret：

- `ANDROID_KEYSTORE_BASE64`（上面生成的 base64 内容）
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`（如 `simhub`）
- `ANDROID_KEY_PASSWORD`

## GitHub Actions CI/CD

- **CI** 在推送主分支和创建 PR 时运行 Flutter 分析与测试、Rust 测试，并检查 ARM64 APK 的原生库、所有 DEX 文件和许可文件。
- **发版（`.github/workflows/release.yml`）**：推送版本 tag（如 `git tag -a v0.2.12 -m v0.2.12 && git push origin v0.2.12`）或在 Actions 页面手动触发，自动构建默认 `baresip` 签名 Release APK、`SHA256SUMS.txt` 与应用内升级清单 `latest.json`，并发布至 `westripa/simhub-phone-mobile` GitHub Releases。
- **应用内自动更新**：支持在客户端启动后自动静默检查或由「号码管理 -> 右上角菜单 -> 检查更新」触发，从 GitHub Releases 拉取 `latest.json`、校验 SHA-256 摘要后调用系统 `FileProvider` 安装器一键升级。

## iOS 说明

`ios/` 目前包含 Flutter 工程壳与统一应用图标资源，原生 Swift `PhoneCore`（CallKit / AVAudioSession / PushKit）属于下一阶段计划。

## 开源协议

从 v0.2.12 起，自有应用代码采用 [Apache License 2.0](LICENSE)，详见[授权说明](LICENSING.md)。第三方组件保留原有许可，见 [NOTICE](NOTICE) 和 [第三方声明](THIRD_PARTY_NOTICES.md)。历史发行版以对应标签中的授权文件为准。
