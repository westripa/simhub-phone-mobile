# 第三方组件与对应源码声明

本项目整体按 **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)** 发布（详见 [LICENSE](LICENSE)）。

## 默认发行内核（`baresip`，默认构建与 Release 产物）

默认构建与正式发布 APK 仅包含 BSD / Apache-2.0 / MIT 许可的原生 SIP 与音频组件（不含 PJSIP `libpjsua2.so`）：

| 组件 | 版本 | 许可证 | 用途说明 |
|---|---|---|---|
| [baresip](https://github.com/baresip/baresip/tree/v4.14.0) | `4.14.0` | BSD-3-Clause | Android 原生 SIP / RTP / SRTP / TLS / AAudio 通话引擎（通过 `libsimhub_baresip.so` 集成） |
| [libre](https://github.com/baresip/re/tree/v4.14.0) | `4.14.0`（含 BSD HA1 Digest 补丁） | BSD-3-Clause | SIP / SDP / ICE / TLS / SRTP 协议栈与事件循环 |
| [OpenSSL](https://github.com/openssl/openssl/releases/tag/openssl-3.0.16) | `3.0.16` | Apache-2.0 | TLS 1.2/1.3 与 SDES-SRTP 密码学支持库 |
| [libopus](https://opus-codec.org/) | `1.5.2` | BSD-3-Clause | Opus 48 kHz 单声道 40 kbps VoIP + 弱网带内 FEC 音频编码 |
| [nnnoiseless](https://github.com/jneem/nnnoiseless) | `0.5` | BSD-3-Clause | 纯 Rust RNNoise 神经网络上行降噪（通过 `native/simhub-audio-dsp` 静态链接） |
| [ZXing Core](https://github.com/zxing/zxing) | `3.5.3` | Apache-2.0 | Android 扫码配网二维码解码 |
| Flutter / Dart / `material_ui` | 以 `pubspec.yaml` 为准 | BSD-3-Clause / MIT | 跨平台 UI 框架与组件库 |

## 可选回退内核（仅在显式 `-PsipEngine=pjsip` 构建时包含）

| 组件 | 版本 | 许可证 | 用途说明 |
|---|---|---|---|
| [PJSIP / pjproject](https://github.com/pjsip/pjproject/tree/2.17) | `2.17` | GPLv2+ | 可选历史回退 SIP 引擎（通过 SWIG JNI `libpjsua2.so` 集成，默认构建已排除） |
| [libsrtp](https://github.com/cisco/libsrtp)（随 PJSIP 构建） | `2.1.0` | BSD-3-Clause | PJSIP 构建时的 SRTP 媒体加密 |

## 对应源码构建

预编译 `.so` 不直接提交至 Git 仓库：
- 默认 `baresip` 内核通过 [scripts/build-baresip-android.sh](scripts/build-baresip-android.sh)（含 [scripts/patches/re-ha1-digest.patch](scripts/patches/re-ha1-digest.patch) 与 [native/simhub-audio-dsp](native/simhub-audio-dsp)）从上述官方固定版本源码构建。
- 可选 `-PsipEngine=pjsip` 回退构建通过 [scripts/build-pjsip-android.sh](scripts/build-pjsip-android.sh) 从官方固定版本源码构建。
