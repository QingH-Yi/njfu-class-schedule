# 第三方许可与来源 / Third-party notices

南林通自身的授权范围见 [LICENSE-SCOPE.md](LICENSE-SCOPE.md)。以下组件、素材和第三方权利不因根目录 MITNC-1.0 而改变。

本文记录已核对的源码来源、声明和直接依赖许可证。它不是对完整传递依赖、所有素材版权或既往 APK 分发的合规认证，也不替代第三方许可证要求随源码/二进制分发保留的完整版权、许可及 NOTICE 文本。

## 内嵌 njfu-mcp

- 上游项目：[ZilaiWang/njfu-mcp（历史版本）](https://github.com/ZilaiWang/njfu-mcp/tree/a5b86243ffdaffa9ef53ad2ede7180f8a3975be4)
- 版本基线：`a5b86243ffdaffa9ef53ad2ede7180f8a3975be4`（2026-12-22，基于该快照并有移动端适配，不是未修改的完整镜像）。
- 许可证：MIT License。
- 原版权署名：Copyright (c) 2026 njfu-mcp contributors。
- 内嵌许可证全文：[apk/app/src/main/assets/skills/njfu-mcp/LICENSE](apk/app/src/main/assets/skills/njfu-mcp/LICENSE)。其 Git blob 为 `8059402a52df4b6bee0fef81e05e6759bc7a21fb`，与 [该历史快照的 LICENSE](https://github.com/ZilaiWang/njfu-mcp/blob/a5b86243ffdaffa9ef53ad2ede7180f8a3975be4/LICENSE) 一致。
- 代码位置：`apk/app/src/main/python/njfu_mcp/`；Skill 与工具参考位置：`apk/app/src/main/assets/skills/njfu-mcp/`。

以南林通 v2.15.20 源码（`288b6231a245fe929b29172310c33f67cb3462fa`）对该上游快照核对，23 个内嵌文件（包含许可证与 Skill 文档）中，15 个保持相同，7 个存在本地改动，1 个（`adapters/academic_layui.py`）为本地新增。原 MIT 材料保留原授权；紧密结合的本地适配也排除在本次 MITNC 授权之外，不据此改变已有有效授权。独立的本项目集成层按 [授权范围](LICENSE-SCOPE.md) 判断。

njfu-mcp 上游在 2026-12-24 的 [后续提交](https://github.com/ZilaiWang/njfu-mcp/commit/00e01c9d12452bebd2c24d2b56b2452bdee42bda) 改用 MITNC-1.0，并修改了源码。本项目目前没有据此更新内嵌源码或历史 MIT 许可证。

## 运行时主要直接依赖

版本依据 [apk/app/build.gradle](apk/app/build.gradle)、[apk/build.gradle](apk/build.gradle) 与对应 Maven POM；Python/Chaquopy 见其官方许可证页面。Compose 版本由 BOM 2024.09.03 管理。

| 组件 | 声明或配置版本 | 许可证及来源 |
|---|---|---|
| AndroidX Core KTX | 1.13.1 | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| AndroidX Activity Compose | 1.9.2 | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| AndroidX Lifecycle Runtime KTX | 2.8.6 | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| Jetpack Compose UI、UI Graphics、Material Icons Core/Extended、Material3 | BOM 2024.09.03 | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| AndroidX WebKit | 1.11.0 | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| Jsoup | 1.18.1 | [MIT](https://jsoup.org/license) |
| Gson | 2.11.0 | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| Kotlin 工具链及标准库 | 2.0.21（Gradle 插件声明；运行时版本受依赖解析影响） | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| Chaquopy Python SDK | 17.2.0 | [MIT（项目许可证）](https://github.com/chaquo/chaquopy/blob/master/LICENSE.txt)，[官方许可说明](https://chaquo.com/chaquopy/license/) |
| CPython | 3.11（Chaquopy 配置） | [PSF License 及随附第三方许可证](https://docs.python.org/3.11/license.html) |

CPython/Chaquopy 等运行时可能包含各自的原生库与附带许可，例如 OpenSSL、压缩与数据库组件；具体版本和适用通知须以实际解析和分发的二进制组件为准。

## 主要测试与开发依赖

这些依赖用于开发或测试；不据此断言它们均随正式 APK 分发。

| 组件 | 版本 | 许可证 |
|---|---|---|
| JUnit 4 | 4.13.2 | [EPL-1.0](https://www.eclipse.org/legal/epl-v10.html) |
| Robolectric | 4.13 | [MIT](https://opensource.org/licenses/MIT) |
| MockWebServer（OkHttp） | 4.12.0 | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| AndroidX Test、Compose UI Test、Espresso | 依 Gradle 声明及 BOM | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| JSR 305（com.google.code.findbugs:jsr305） | 3.0.2 | [Apache-2.0（POM 声明）](https://www.apache.org/licenses/LICENSE-2.0) |

## 校园及其他素材

- 校园地图（`apk/app/src/main/assets/maps/bm.jpg`、`xz.jpg`）：界面标明来自南京林业大学官网校园平面图。原图及相关权利归其权利人，本项目不授予二次使用权限。
- 应用启动图标：项目历史 [CHANGELOG.md](CHANGELOG.md) 记载曾采用南林校徽；相关学校标识及其衍生视觉素材不纳入本项目许可，也不表示学校认可或授权本应用。
- 主题插画、图标绘图及其他未能确认的视觉素材：不纳入 MITNC-1.0；如需单独复制、使用或再分发，应核对其来源和权利。
- 高德地图、教务、一卡通等外部平台服务和其提供的内容，分别适用相应平台条款及权利声明；本项目许可证不授予访问或使用这些服务的额外权限。

## 分发注意事项

目前 Gradle 打包配置含 `META-INF/AL2.0` 与 `META-INF/LGPL2.1` 排除项。本清单不能代替实际二进制分发应保留的许可与 NOTICE。后续新 APK 发布前，仍应按完整解析后的运行时依赖、原生库和素材清单核实许可及署名要求，并随分发提供所需的完整文本和通知。v3.0.0 起，本地构建将仓库根许可、授权范围和本说明随 APK 打包，另附 [构建级通知清单](apk/app/src/main/assets/licenses/README.md)、[实际解析的运行时依赖](apk/app/src/main/assets/licenses/third-party/runtime-dependencies.tsv) 与 [已核实的许可原文来源及哈希](apk/app/src/main/assets/licenses/third-party/PROVENANCE.tsv)。这仍不是对全部分发条款的合规认证，也不修改此前已发布的 APK。
