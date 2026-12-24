# 南林通 APK 许可证与第三方通知

本目录提供本次构建的项目许可与已核实的依赖许可/来源。

- `LICENSE`、`LICENSE-SCOPE.md`、`THIRD_PARTY_NOTICES.md` 由 Gradle 从仓库根目录原样生成并打包。
- 内嵌 njfu-mcp 的历史 MIT 许可证保持在 APK 的 `assets/skills/njfu-mcp/LICENSE`，不由本目录新许可证取代。
- `third-party/runtime-dependencies.tsv` 是 v3.0.0 的 Gradle `releaseRuntimeClasspath` 解析结果（包括 BOM/元数据及传递依赖），许可证按本机缓存 POM 或其父 POM 声明列出。Apache-2.0 通用全文以及已核实的特定来源通知位于 `third-party/`；Jsoup 的 MIT 来自实际解析的 JAR。
- `third-party/PROVENANCE.tsv` 记录每份完整许可或通知的来源与 SHA-256。Chaquopy 17.2.0 通过实际构建所用的 CPython 3.11.17-0 四 ABI 运行时。Chaquopy 的对应版本构建脚本指定 bzip2 1.0.8、libffi 3.4.4、OpenSSL 3.5.9、SQLite 3.53.4 与 XZ 5.4.6，许可证按相应上游版本原文保留。XZ 的 COPYING 说明 liblzma 为公共领域；同时保留完整 COPYING 及其引用的许可文本，不表示 XZ 的独立命令行工具已包含在 APK 内。
- Python 启动包的 pyelftools 0.26 和 setuptools 68.2.2 许可来自实际生成的 bootstrap.imy；pkg_resources 供应的依赖许可依据相应 setuptools 标签的 vendored 源文件。
- 这些文件不能证明全部分发合规；AndroidX 等全部源代码的附带版权与通知、CPython 内其它静态链接/修改成分、所有素材权利仍可能需要进一步核实。请勿将校徽、官网地图或第三方素材误认为受到本项目许可授权。
- 相关许可源与构建版本改变时，所附运行时清单、原文和来源需要同步更新；请勿只修改项目的根 LICENSE。

仓库说明：https://github.com/QingH-Yi/njfu-class-schedule/blob/main/LICENSE-SCOPE.md
