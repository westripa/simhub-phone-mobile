# SimHub Phone Mobile 授权与分发

从 v0.2.12 起，本仓库的自有应用代码采用 [Apache License 2.0](LICENSE)（SPDX 标识 `Apache-2.0`）。另有许可声明的文件、模块和第三方组件仍适用各自的条款。

## 使用与再分发

Apache-2.0 允许商业使用、修改和再分发。再分发时请附上许可证副本，在修改过的文件中显著标明变更，保留适用的版权、专利、商标和归属声明，并按第 4 条提供 [NOTICE](NOTICE) 中适用的归属信息。商标使用及专利许可范围分别见第 6 条和第 3 条。完整条件以许可证原文为准。

## Android 发行内容

Android 客户端从 v0.2.12 起只构建 baresip 与 libre。原生依赖版本、修改记录和许可文本见 [第三方声明](THIRD_PARTY_NOTICES.md)。Rust 音频模块 simhub-audio-dsp 采用 BSD-3-Clause。应用安装包的 `assets/flutter_assets/` 目录包含项目授权文件、NOTICE、第三方声明以及 Flutter 生成的依赖许可清单。

在对应发行标签中获取源代码及构建脚本。原生构建入口为 [build-baresip-android.sh](scripts/build-baresip-android.sh)，APK 构建方法见 [README](README.md)。构建和再分发时还需遵守所用组件各自的许可条件。

## 历史版本

v0.2.11 及更早版本的项目授权仍为 GPL-3.0-or-later，详见[历史许可证](https://github.com/westripa/simhub-phone-mobile/blob/v0.2.11/LICENSE)。部分历史版本包含 PJSIP 代码或绑定。维护旧版本时应以相应标签中的源代码、构建方式和依赖许可为准。新版打包规则不追溯改变历史发行物。
