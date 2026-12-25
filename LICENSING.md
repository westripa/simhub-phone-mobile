# SimHub Phone Mobile 授权与分发

本仓库当前自有应用代码沿用 GNU GPL 第 3 版或更高版本（GPL-3.0-or-later），详见 [LICENSE](LICENSE)。另有许可声明的文件及第三方组件适用各自的条款。

## Android 发行内容

Android 客户端从 v0.2.12 起只构建 baresip 与 libre。原生依赖版本、修改记录和许可文本见 [第三方声明](THIRD_PARTY_NOTICES.md)。Rust 音频模块 simhub-audio-dsp 采用 BSD-3-Clause。应用安装包的 `assets/flutter_assets/` 目录包含项目授权文件、NOTICE、第三方声明以及 Flutter 生成的依赖许可清单。

在对应发行标签中获取源代码及构建脚本。原生构建入口为 [build-baresip-android.sh](scripts/build-baresip-android.sh)，APK 构建方法见 [README](README.md)。分发时须保留适用的许可和版权声明，并按对应版本的条款提供相关源码。

## 历史版本

v0.2.11 及更早版本按其发行时的许可证继续使用。部分历史版本包含 PJSIP 代码或绑定。维护旧版本时应以相应标签中的源代码、构建方式和依赖许可为准。新版打包规则不追溯改变历史发行物。
