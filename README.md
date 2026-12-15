# 南林课程表 🐤

南京林业大学课程表安卓应用——自动导入教务系统（强智）课表，支持三校区作息、教学周自动计算。

**下载安装**：前往 [Releases](https://github.com/QingH-Yi/njfu-class-schedule/releases) 下载最新 APK 直接安装。

## 功能

- 🗓 **经典 7×11 课程表网格**：星期×节次，课程卡片按名称自动分配颜色，今日列高亮
- 💞 **情侣课表**：互相交换「情侣码」后，在同一张课表里用粉色卡片叠加显示 TA 的课；同时段上下显示，点开进入只读详情。情侣码仅含课表内容、只在本机生成，不经过服务器
- 👍 **课程推荐投票（云端）**：按「课名 + 老师」看别人推不推荐这门课，自己也能投一票（推荐 / 不推荐，可改票）。**这是全 App 唯一联网上传的功能**；匿名，服务端只存设备标识的哈希，不存学号
- 🎨 **课程自定义颜色**：点进课程详情 → 课程颜色，19 种颜色即选即改，同名课共用，可一键恢复主题配色
- 🎨 **12 套主题 + 自定义色相**。在「设置 → 色系」预览马卡龙、海盐、樱花、抹茶、薰衣草、珊瑚、晨雾、奶油、薄荷、暮色、星空和鹿鸣。「鹿鸣」随明暗模式切换湖畔晨光和月夜流萤。已选的本机背景图优先显示，清除图片后即可看到主题背景。
- ↔️ **左右滑动切换周次**：滑动顶部日期条或课表都能翻周，切换列表再返回时保留查看的周次。点左上角的校区名称可切换校区
- 👆 **双击打开详情**：完整信息、备忘录、学分（自动从教务爬取，可手动修正）
- ➕ **双击空白格添加课程**：自动选中对应节次，支持每周 / 单周 / 双周 / 仅所选周。空课表也能直接手动添加
- 📋 **学期列表**：按星期查看课程和整周安排，点卡片打开详情
- 📤 **导出 Excel 课表 / 一键分享**：生成 xlsx 后直接弹系统分享面板
- 📆 **导出日历 ICS**：按周次和三校区作息展开成日历事件
- 🔄 **自动同步**：保存账号密码后，打开 App 自动登录教务并更新课表
- ⬇️ **检查更新**：打开时后台访问 GitHub Releases，发现新版顶部横条一键下载
- 🏫 **三校区作息**：新庄(本部)/淮安 08:00 起课，白马 08:30 起课
- 🌙 **深色模式**：浅色 / 深色 / 跟随系统

## 数据与隐私

- 账号密码只保存在本机（SharedPreferences），**不上传任何服务器**
- 情侣课表的情侣码只在本机生成/解析，**不经过服务器**；码里只有课表内容，不含账号、密码、学分和备忘录
- **课程投票是唯一的例外**：你投的「推荐 / 不推荐」会匿名上传到服务器（课名 + 老师 + 推荐/不推荐）。服务端只保存随机设备标识的 SHA-256 哈希，不保存学号、手机号或任何能定位到个人的信息；没有文字内容，每人每门课一票
- 网络请求只发往教务系统 `jwxt.njfu.edu.cn` 与统一认证 `uia.njfu.edu.cn`，检查更新时的 `api.github.com`，以及投票服务的地址
- 服务端代码在 [`server/review_server.py`](server/review_server.py)，零依赖（Python 标准库 + SQLite），可自行审计或自建

## 构建

JDK 17 + Android SDK 35：

```powershell
cd apk
gradle assembleDebug     # 产物 app/build/outputs/apk/debug/
gradle assembleRelease   # 需自备签名密钥（不入库），在 app/build.gradle 配置
```

## 课程投票服务端

```bash
cd server
python3 review_server.py                       # 默认 0.0.0.0:8787，数据存 ./reviews.db
PORT=9000 DB_PATH=/data/reviews.db python3 review_server.py
python3 -m unittest test_review_server          # 17 条单测
bash deploy.sh                                  # 部署到阿里云（systemd）
```

接口：`GET /api/vote?course=&teacher=&device=` 查结果 · `POST /api/vote` 投票/改票。
客户端的 `ReviewApi.BASE_URL` 填服务端地址；留空则整个投票入口不显示（所有入口隐藏，不发任何请求）。

## 更新日志

见 [CHANGELOG.md](CHANGELOG.md) 或 [Releases](https://github.com/QingH-Yi/njfu-class-schedule/releases)。
