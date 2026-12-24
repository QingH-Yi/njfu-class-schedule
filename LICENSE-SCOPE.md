# 许可证适用范围 / License scope

**MIT + NO CLAUDE License (MITNC-1.0)**
自定义 SPDX 标识：`LicenseRef-MITNC-1.0`。
适用文本：[LICENSE](LICENSE)。

南林通（原「南林课程表」）项目著作权由相关权利人享有。经权利人同意，本次将项目有权许可的原创部分以 MITNC-1.0 许可提供。版权署名 `njfu-class-schedule (南林通) contributors` 指本项目相应权利人，不表示任何一人独占全项目版权或取得第三方权利。

## 适用部分

根目录 [LICENSE](LICENSE) 仅授权本项目权利人有权许可的原创软件代码及相关原创文档，包括本项目自行开发的 Android 应用、校园服务集成层（例如 `campus_agent.py`、`campus_tasks.py`）、服务端、测试代码等，以下排除部分除外。仅凭文件路径或 Git 提交作者不能扩大该授权范围。

本项目采用 The Shop 的 [MITNC-1.0 原文模板](https://github.com/the-shop/mitnc/blob/5230ebdd3ca877695d18482a0c079fd1074df595/LICENSE)，仅替换版权署名。许可证不是 OSI 所定义的开源许可；这里以源码可查（source-available）描述本项目。正式授权及其例外、限制以 [LICENSE](LICENSE) 原文为准。

## 不纳入本次 MITNC 授权的部分

- `apk/app/src/main/python/njfu_mcp/` 及 `apk/app/src/main/assets/skills/njfu-mcp/`：内嵌 njfu-mcp 基于 [上游历史 MIT 版本](https://github.com/ZilaiWang/njfu-mcp/tree/a5b86243ffdaffa9ef53ad2ede7180f8a3975be4)。保留其 [MIT 授权与原版权声明](apk/app/src/main/assets/skills/njfu-mcp/LICENSE)。该内嵌子树及其中紧密结合的本地适配/新增文件不纳入本次 MITNC 授权，以避免混淆历史 MIT 代码与项目自身修改；本次不变更这些代码已有的有效授权，也不宣告取得其上游版权。上游后来改变的许可证不追溯替代已引入的历史版本。
- AndroidX、Kotlin、Jsoup、Gson、Chaquopy、Python 等依赖、第三方库及可能包含的第三方代码：依照各自原有许可证及版权声明。参见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- 校徽及其图标衍生素材、学校官网校园地图（`apk/app/src/main/assets/maps/`）、`apk/app/src/main/res/drawable-nodpi/` 中的插画、`drawable/` 内的图标绘图及 `mipmap-*/` 中的美术资源，以及其他未明确确认授权的图像、字体和视觉素材：其各自权利仍归相应权利人；项目许可证不授权使用其原始内容或商标。
- 学校网站内容、教务数据、个人信息、从第三方系统取得的页面/数据及其测试样本内容，不因纳入软件或文档而获得本项目版权授权。测试程序本身与测试数据的授权应分别判断。
- 来自其他权利人的材料，以及文件中另有明确许可声明的内容，除非项目权利人另有合法授权，继续依其自身权利与有效许可。

提取第三方组成部分时，仍须遵守其自身授权。对本项目原创部分的 MITNC-1.0 授权不会撤回已经有效获得的第三方许可，也不限制第三方软件可在其自身许可证下独立获得的权利。

## 生效与历史版本

本仓库在本次变更前未发现统一的仓库根许可证；内嵌 njfu-mcp 的 MIT 许可例外。MITNC-1.0 从明确引入该许可证的版本起适用于上述范围，不改变历史标签、已发布 APK 或此前有效授予的权利；本次并未重新发布历史版本。

贡献者应确认自己有权提交相应内容，并在引入第三方材料时保留来源与许可证。该许可并非要求贡献者转让著作权。若特定文件的归属或许可不明确，请先核实对应的版权与授权，而非默认以本项目许可证使用。
