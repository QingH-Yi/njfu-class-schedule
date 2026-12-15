package com.njfu.schedule

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.UUID

/**
 * 正方教务系统课表解析器（Kotlin 版，兼容旧版与新版门户）。
 * 逻辑与网页版 web/js/parser.js 一致。
 */
object JwxtParser {

    private val DAJIE = mapOf(
        "一" to (1 to 2), "二" to (3 to 4), "三" to (5 to 6),
        "四" to (7 to 8), "五" to (9 to 10), "六" to (11 to 12)
    )

    // 热点正则预编译（解析一页要跑几百次，别在函数里反复 Regex(...)）
    private val RE_PERIOD_SMALL = Regex("([0-9][0-9\\-~～—–,，\\s]*)\\s*小\\s*节")
    private val RE_PERIOD_RANGE = Regex("(\\d{1,2}(?:\\s*[-~～—–]\\s*\\d{1,2}){1,3})\\s*[大小]?节")
    private val RE_SINGLE_PERIOD = Regex("(?:第\\s*)?(\\d{1,2})\\s*小?节")
    private val RE_NUM_RANGE = Regex("(\\d+)\\s*[-~～—–]\\s*(\\d+)|(\\d+)")
    private val RE_ROW_RANGE = Regex("(\\d+)\\s*[-~—–]\\s*(\\d+)")
    private val RE_DAJIE = Regex("第\\s*([一二三四五六])\\s*大节")
    private val RE_TEACHER = Regex("^(?:任课教师|授课教师|教师|老师|任课)\\s*[:：]\\s*(.+)$")
    private val RE_ROOM = Regex("^(?:上课地点|教学地点|地点|教室)\\s*[:：]\\s*(.+)$")
    private val RE_BUILDING = Regex("^教学楼\\s*[:：]\\s*(.+)$")
    private val RE_CREDIT = Regex("学分\\s*[：:]\\s*([0-9]+(?:\\.[0-9]+)?)")
    private val RE_TEACHER_SEPARATOR = Regex("[,，、;；\\n]+")

    internal fun teacherNames(text: String): List<String> = text.split(RE_TEACHER_SEPARATOR)
        .map(String::trim).filter { it.isNotEmpty() && !it.endsWith("..") && !it.endsWith("…") }

    fun parseHtml(html: String): ParseResult? {
        val doc = Jsoup.parse(html)
        return parseCourseTable(doc)
    }

    /**
     * 从个人中心课表（framework/mainV_index_loadkb.htmlx）HTML 提取 课名→学分。
     * 该页悬停课程卡片显示的浮层就是 div.item-box，其中带「学分：X」。
     * 与 web/js/parser.js 的 parseCredits 保持同步（改一处必须同步另一处）。
     */
    fun parseCredits(html: String): Map<String, String> {
        val doc = Jsoup.parse(html)
        val out = LinkedHashMap<String, String>()
        // 同一格塞两门课时，一个 item-box 里会有两组「<p>课名</p>…学分：X」——
        // 按文档顺序遍历，每个学分归它前面最近的课名（与 web/js/parser.js 的 parseCredits 保持同步）
        for (box in doc.select("div.item-box")) {
            var name = ""
            for (el in box.select("p, span")) {
                val txt = el.text().trim()
                if (txt.isEmpty()) continue
                val m = RE_CREDIT.find(txt)
                if (m != null && name.isNotEmpty()) {
                    out[name] = m.groupValues[1]
                    name = ""
                } else if (el.tagName() == "p" && m == null &&
                    !isWeekLine(txt) && RE_TEACHER.matchEntire(txt) == null && RE_ROOM.matchEntire(txt) == null) {
                    name = txt
                }
            }
        }
        return out
    }

    fun parseCourseTable(doc: Document): ParseResult? {
        // 1. 选出最像课表的表格
        var best: Element? = null
        var bestScore = -1
        for (tb in doc.select("table")) {
            val rows = tb.select("tr").filter { it.closest("table") === tb }
            if (rows.none { row -> row.children().map { headerDay(it.text()) }.filter { it > 0 }.toSet().size >= 5 }) continue
            val markers = tb.select(".kbcontent,.kbcontent1,.item-box").count { it.closest("table") === tb }
            val score = rows.size + 1000 * markers
            if (score > bestScore) { bestScore = score; best = tb }
        }
        val table = best ?: return null

        val trs = table.select("tr").filter { it.closest("table") === table }
        val R = trs.size; val C = 40

        // 2. 网格填充（处理 rowspan/colspan）
        val grid = Array(R) { arrayOfNulls<Element>(C) }
        val occupied = HashSet<String>()
        // key "r,c" -> (cell, rowspan)
        val cellInfo = HashMap<String, Pair<Element, Int>>()
        for (r in 0 until R) {
            var col = 0
            for (el in trs[r].children()) {
                while (col < C && occupied.contains("$r,$col")) col++
                if (col >= C) break
                val rs = el.attr("rowspan").toIntOrNull()?.coerceAtLeast(1) ?: 1
                val cs = el.attr("colspan").toIntOrNull()?.coerceAtLeast(1) ?: 1
                cellInfo["$r,$col"] = el to rs
                // 把格子的 span 区域在网格里铺满（同一 Element 指向多格）。
                // 关键：表头若用 colspan 合并（如周六跨两列），必须让被覆盖列也拿到该 Element，
                // 否则 colDay 里那列为空 → 该列下的课整列丢失（"漏某天一两节课"的根因）。
                for (dr in 0 until rs) for (dc in 0 until cs) {
                    val rr = r + dr; val cc = col + dc
                    if (rr < R && cc < C) {
                        grid[rr][cc] = el
                        occupied.add("$rr,$cc")
                    }
                }
                col += cs
            }
        }

        // 3. 星期表头行 -> 列->星期
        val colDay = HashMap<Int, Int>()
        var headerRow = -1
        for (hr in 0 until R) {
            val days = HashMap<Int, Int>()
            for (hc in 0 until C) {
                val cell = grid[hr][hc] ?: continue
                val dh = headerDay(cell.text())
                if (dh > 0) days[hc] = dh
            }
            if (days.values.toSet().size >= 5) { colDay.putAll(days); headerRow = hr; break }
        }
        if (headerRow < 0) return null

        // 4. 每行默认节次（"第X大节" / "第X-Y节"）
        val rowPeriod = HashMap<Int, Pair<Int, Int>>()
        for (pr in headerRow + 1 until R) {
            val first = grid[pr][0]
            val pp = first?.let { parseRowPeriod(it.text()) }
            if (pp != null) rowPeriod[pr] = pp
        }

        // 5. 遍历数据格（一个格子可能同时放多门课，如单周课+双周课，必须逐门产出）
        val courses = mutableListOf<Course>()
        val seen = HashSet<String>()
        val unmapped = linkedSetOf<String>()
        for (dr in headerRow + 1 until R) {
            for (dc in 1 until C) {
                val info = cellInfo["$dr,$dc"] ?: continue
                val el = info.first
                if (!el.tagName().equals("td", true)) continue
                val text = el.text().trim()
                if (text.isEmpty()) continue
                // 星期列优先取格子自带隐藏 input 的精确坐标（jsxsd 的 jx0415zbdiv_<小节>
                // value 末段形如 "<星期列>-<组号>"）；取不到再退回表头网格推断。
                // 这条比网格推断可靠：colspan 合并表头时不会串天。
                val day = cellDayFromInput(el) ?: colDay[dc]
                val marker = el.selectFirst(".kbcontent,.kbcontent1,.item-box,span.box")
                val slot = "${dr + 1}:${dc + 1}"
                if (day == null) {
                    if (marker != null) unmapped.add(slot)
                    continue
                }

                val rs = info.second
                // 一格多课：逐门解析，各自算节次/周次，分别入表
                val groups = parseCellMulti(el)
                if (groups.isEmpty() && marker != null) unmapped.add(slot)
                for (base in groups) {
                    var sp = base.second.first
                    var ep = base.second.second
                    if (sp == null) {
                        val rp = rowPeriod[dr]
                        if (rp != null) { sp = rp.first; ep = rp.second }
                        else { unmapped.add(slot); continue }
                    }
                    if (rs >= 2 && base.second.first == null) {
                        val lastRow = dr + rs - 1
                        val rLast = rowPeriod[lastRow] ?: rowPeriod[dr]
                        ep = rLast?.second ?: (sp + rs - 1)
                    }
                    if (ep == null || ep < sp) ep = sp
                    val spF = sp ?: 1
                    val epF = ep ?: spF

                    val c = base.first
                    if (c.name.isEmpty()) continue
                    // 去重键含结束节/周次/教师：既能去掉"同课跨大节重复格"，
                    // 又不会把"同名同天同起始节但周次/教师不同"的两门课误合成一门
                    val weekSig = c.weeks.sorted().joinToString(",")
                    val key = "${c.name}|$day|$spF|$epF|$weekSig|${c.teacher}|${c.location}"
                    if (!seen.add(key)) continue
                    courses.add(
                        Course(
                            id = UUID.randomUUID().toString().take(8),
                            name = c.name,
                            teacher = c.teacher,
                            location = c.location,
                            day = day,
                            startPeriod = spF,
                            endPeriod = epF,
                            weeks = c.weeks,
                            startTime = c.startTime,
                            endTime = c.endTime,
                            credit = c.credit
                        )
                    )
                }
            }
        }

        // 6. 备注行的整周实习/课程设计（无课表格子，如"专业实习 蒋小川,张颖 9周"）
        //    解析为 day=0 的整周课，UI 上横跨周一~周五展示
        var remark = ""
        for (r in 0 until R) {
            val firstText = grid[r][0]?.text()?.trim() ?: ""
            if (!firstText.startsWith("备注")) continue
            for (cell in grid[r].filterNotNull().distinct()) {
                val t = cell.text().trim().replace(Regex("^备注\\s*[:：]?"), "").trim()
                if (t.isNotEmpty()) remark += "$t "
            }
            break
        }
        for (entry in remark.split(';', '；')) {
            val parts = entry.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.size < 2) continue
            val weeks = parseWeeks(parts.last())
            if (weeks.isEmpty()) continue
            val tTok = parts[parts.size - 2]
            val teachers =
                if (Regex("[\\u4e00-\\u9fa5·]+([,，、][\\u4e00-\\u9fa5·]+)*").matches(tTok))
                    teacherNames(tTok).joinToString(",") else ""
            val name =
                (if (teachers.isNotEmpty()) parts.dropLast(2) else parts.dropLast(1))
                    .joinToString(" ").trim()
            if (name.isEmpty()) continue
            if (!seen.add("$name|0|${weeks.joinToString(",")}|$teachers")) continue
            courses.add(
                Course(
                    id = UUID.randomUUID().toString().take(8),
                    name = name,
                    teacher = teachers,
                    location = "",
                    day = 0,
                    startPeriod = 1,
                    endPeriod = 11,
                    weeks = weeks,
                    // 区分实习/实验：名字里带"实验"→实验（第11节下方单独一行）；否则当实习（周一到周五大卡片）
                    kind = if (name.contains("实验")) "lab" else "intern"
                )
            )
        }

        // 门户/个人中心课表补全：
        // ① 截断课名（"电气工程学..."）→ 用同页出现的完整名补全（同一门课在其他格有完整名）；
        //    多个同前缀候选时按教师签名消歧（卡片上的教师属于哪门课一目了然）
        // ② 缺教师的课 → 用同页同名课的教师补全（如补课格的浮层里没有教师，但正常格有）
        if (courses.any { it.name.endsWith("...") || it.name.endsWith("…") || it.teacher.isEmpty() }) {
            val fullNames = courses.map { it.name }
                .filter { !it.endsWith("...") && !it.endsWith("…") }.distinct()
            val teachersOf = fullNames.associateWith { name ->
                courses.filter { it.name == name && it.teacher.isNotEmpty() }
                    .map { it.teacher }.toSet()
            }
            val fixed = courses.map { c0 ->
                var c = c0
                if (c.name.endsWith("...") || c.name.endsWith("…")) {
                    val stem = c.name.removeSuffix("...").removeSuffix("…")
                    var candidates = fullNames.filter { it.startsWith(stem) }
                    if (candidates.size > 1 && c.teacher.isNotEmpty()) {
                        val mine = setOf(c.teacher)
                        val byTeachers = candidates.filter { (teachersOf[it] ?: emptySet()).any { t ->
                            t.split(",").toSet() == mine
                        } }
                        if (byTeachers.size == 1) candidates = byTeachers
                    }
                    if (candidates.size == 1) c = c.copy(name = candidates[0])
                }
                if (c.teacher.isEmpty()) {
                    val t = teachersOf[c.name]?.singleOrNull()
                    if (t != null) c = c.copy(teacher = t)
                }
                c
            }
            courses.clear()
            courses.addAll(fixed)
        }

        val term = extractTerm(doc)
        return ParseResult(term, courses, unmapped)
    }

    /** 解析单个单元格 -> (CellInfo, startPeriod to endPeriod) */
    private data class CellInfo(
        var name: String = "",
        var teacher: String = "",
        var location: String = "",
        var building: String = "",
        var weeks: List<Int> = emptyList(),
        var startTime: String = "",
        var endTime: String = "",
        var credit: String? = null,
        // title 解析的中间收集：同一课的多位老师/多间教室/该课的节次，组装时并成字符串
        val teachers: LinkedHashSet<String> = LinkedHashSet(),
        val rooms: LinkedHashSet<String> = LinkedHashSet(),
        var periodList: List<Int>? = null
    )

    /**
     * 解析一个块（td/课程 div 的 HTML），可产出多门课。
     * 先按 font[title] 分组精确解析（多老师/同块多课各自归组）；
     * 解析不出且 allowFallback=true（非标准页，无 title 标注）才用"按行猜"的老回退——
     * 标准课表格绝不猜：猜会把教室猜成老师、把在线教学猜成老师（字段错位根因）。
     * 与 web/js/parser.js 的 parseCellBlock 保持同步。
     */
    private fun parseCellBlocks(blockHtml: String, allowFallback: Boolean): List<Pair<CellInfo, Pair<Int?, Int?>>> {
        parseCellByTitleMulti(blockHtml).let { if (it.isNotEmpty()) return it }
        if (!allowFallback) return emptyList()
        val one = parseCellByLines(blockHtml) ?: return emptyList()
        return listOf(one)
    }

    /** 老回退：无 title 标注的页面按行猜字段（loadkb 预览等非标准页才走到） */
    private fun parseCellByLines(blockHtml: String): Pair<CellInfo, Pair<Int?, Int?>>? {
        val lines = blockHtml
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</(div|p|td|li|span|font|a|b|strong|i|em)>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), "")
            .replace("&nbsp;", " ").replace("&amp;", "&")
            .split('\n').map { norm(it) }.filter { it.isNotEmpty() }.distinct()
            .filter {
                !(it.startsWith("通知单编号") || it.startsWith("班级") || it.startsWith("备注") ||
                        it.startsWith("学分") || it.startsWith("群号") || it.startsWith("链接") ||
                        Regex("[.．…]{2,}$").containsMatchIn(it) ||
                        Regex("^[-—=_]{3,}").containsMatchIn(it) ||
                        Regex("^\\(.*\\)$").matches(it))
            }
        if (lines.isEmpty()) return null

        val c = CellInfo()
        c.credit = RE_CREDIT.find(Jsoup.parseBodyFragment(blockHtml).text())?.groupValues?.get(1)
        val used = BooleanArray(lines.size)
        var periodList: List<Int>? = null

        for (i in lines.indices) {
            val l = lines[i]
            val teacher = RE_TEACHER.matchEntire(l)?.groupValues?.get(1)?.trim()
            if (teacher != null) {
                c.teachers.addAll(teacherNames(teacher))
                used[i] = true
                continue
            }
            val room = RE_ROOM.matchEntire(l)?.groupValues?.get(1)
            if (room != null) {
                c.rooms.add(room)
                used[i] = true
                continue
            }
            val building = RE_BUILDING.matchEntire(l)?.groupValues?.get(1)
            if (building != null) {
                c.building = building
                used[i] = true
                continue
            }
            val pl = parsePeriodList(l)
            if (pl != null) {
                if (periodList == null) {
                    periodList = pl
                    // 只有该行确实含"周"时才取周次（如 "01~02~03小节 第3-8周"）；
                    // 否则纯节次行 "01~02~03节" 会被误当成周次 [1,2,3]。
                    if (l.contains("周")) {
                        val wk = parseWeeks(RE_PERIOD_SMALL.replace(l, " "))
                        if (wk.isNotEmpty() && c.weeks.isEmpty()) c.weeks = wk
                    }
                    // 该行去掉节次/周次后若还残留课名，单独取出来；否则整行消费会让课名丢失
                    val residual = l
                        .replace(Regex("\\[[^\\]]*\\d+[^\\]]*节[^\\]]*\\]"), " ")
                        .replace(RE_PERIOD_SMALL, " ")
                        .replace(RE_PERIOD_RANGE, " ")
                        .replace(Regex("第?\\s*\\d+(?:\\s*[-~～—–,]\\s*\\d+)*\\s*\\(?周\\)?"), " ")
                    val rn = norm(residual)
                    if (rn.isNotEmpty() && c.name.isEmpty()) c.name = rn
                }
                used[i] = true; continue
            }
            if (isWeekLine(l)) {
                if (c.weeks.isEmpty()) c.weeks = parseWeeks(l)
                used[i] = true; continue
            }
            val t = parseTime(l)
            if (t != null && c.startTime.isEmpty()) {
                c.startTime = t.first; c.endTime = t.second; used[i] = true; continue
            }
        }
        c.teacher = c.teachers.joinToString(",")
        c.location = normalizeLocation(c.building, c.rooms.joinToString("；"))

        var sp: Int? = null; var ep: Int? = null
        if (periodList != null) { sp = periodList.first(); ep = periodList.last() }

        val rest = lines.filterIndexed { idx, _ -> !used[idx] }
        if (rest.isNotEmpty() && c.name.isEmpty()) {
            c.name = rest[0]
            for (j in 1 until rest.size) {
                val line = rest[j]
                val looksPlace = Regex("(楼|教|实验|馆|室|区|号楼|\\d{2,4})").containsMatchIn(line) && !line.contains("@")
                // 在线教学类文本是"地点"（放教室栏），绝不当老师
                if (line.contains("在线")) { if (c.location.isEmpty()) c.location = line; continue }
                val looksTeacher = Regex("(老师|教授|副教授|讲师|博士)").containsMatchIn(line) ||
                        Regex("^[\\u4e00-\\u9fa5·、,\\s]{2,12}$").matches(line)
                if (c.location.isEmpty() && looksPlace && !looksTeacher) c.location = normalizeLocation("", line)
                // 地点样式的行永远不进老师栏（宁空勿错）；都空着才兜底当老师
                else if (c.teacher.isEmpty() && looksTeacher && !looksPlace) c.teacher = line
                else if (c.location.isEmpty() && c.teacher.isEmpty() && !looksPlace) c.location = normalizeLocation("", line)
                else if (c.location.isNotEmpty() && c.teacher.isEmpty() && !looksPlace) c.teacher = line
            }
        }
        if (c.name.isEmpty()) return null
        return c to (sp to ep)
    }

    /**
     * 按 <font title='...'> 精确解析一个课程块（强智课表页每个字段都带 title）。
     * 一个块里可能塞多门课（如"动物与人类"+补课的 PLC）：**无 title 的课名字体开启新课组**，
     * 其后的 title 字体（教师/教室/周次）归该组——这样四位老师只归自己的课，不会并到同格另一门课。
     * 识别：课名（无 title 的 font）、周次(节次)、教室、教学楼、教师。
     * 与 web/js/parser.js 的 parseCellByTitle 保持同步。
     */
    private fun parseCellByTitleMulti(blockHtml: String): List<Pair<CellInfo, Pair<Int?, Int?>>> {
        val doc = Jsoup.parseBodyFragment(blockHtml)
        val fonts = doc.select("font, span[title], b[title]")
        if (fonts.none { it.hasAttr("title") }) return emptyList()

        val groups = ArrayList<CellInfo>()
        var cur: CellInfo? = null
        for (f in fonts) {
            val title = f.attr("title").trim().trimEnd(':', '：').replace('（', '(').replace('）', ')')
            val text = norm(f.text())
            if (text.isEmpty()) continue
            if (title.isEmpty()) {
                // 课名字体：块里第一段开新课；再出现 = 同块还有另一门课。
                // "通知单编号/班级/备注"尾注和 "(讲课:33)" 这类无 title 括号注释不算课名
                if (text.startsWith("(") && text.endsWith(")")) continue
                if (cur == null || cur.name.isNotEmpty()) { cur = CellInfo(); groups.add(cur) }
                if (cur.name.isEmpty()) cur.name = text
                continue
            }
            if (cur == null) { cur = CellInfo(); groups.add(cur) }
            when (title) {
                "周次(节次)", "周次" -> {
                    val pl = parsePeriodList(text)
                    if (pl != null && cur.periodList == null) {
                        // 该 font 形如 "3-8,10-13,18(周)[01-02-03节]"：既含周次又含节次
                        val wk = parseWeeks(text.replace(Regex("\\[.*?\\]"), " "))
                        if (wk.isNotEmpty()) cur.weeks = wk
                        cur.periodList = pl
                    } else if (isWeekLine(text) && cur.weeks.isEmpty()) {
                        cur.weeks = parseWeeks(text)
                    }
                }
                "节次", "小节" -> cur.periodList = parsePeriodList(text) ?: parsePeriodList("${text}小节")
                "学分" -> cur.credit = RE_CREDIT.find("学分:$text")?.groupValues?.get(1)
                "教室", "上课地点" -> cur.rooms.add(text)
                "教学楼" -> if (cur.building.isEmpty()) cur.building = text.trim('【', '】')
                "教师", "任课教师", "授课教师", "老师", "教师姓名" ->
                    cur.teachers.addAll(teacherNames(text))
            }
        }

        return groups.filter { it.name.isNotBlank() }.map { g ->
            g.teacher = g.teachers.joinToString(",")
            g.location = normalizeLocation(g.building, g.rooms.joinToString("；"))
            g to (g.periodList?.firstOrNull() to g.periodList?.lastOrNull())
        }
    }

    /**
     * 解析整个 td，可能含多门课（正方/强智会把单周课+双周课、分组课等塞进同一格）。
     * 优先按"span.box 卡片 + div.item-box 浮层条目"解析（个人中心/门户课表）：
     * 浮层里每门课一段（完整课名/节次/教室/周次，可含多门），卡片里有"教师：X"，
     * 按截断名前缀匹配给条目补教师；卡片对不上任何条目时（如被卡片占位的课）
     * 直接由卡片建课（截断名，交给 parseHtml 的页面级补全）。其次 div.kbcontent1
     * （标准课表页），都取不到则退回整格单课解析。与 web/js/parser.js 的 parseCellMulti 同步。
     */
    private fun parseCellMulti(el: Element): List<Pair<CellInfo, Pair<Int?, Int?>>> {
        val allowFallback = el.selectFirst("font[title], span[title], b[title]") == null
        val boxes = el.select("span.box").filter { it.select("p").isNotEmpty() }
        val itemBoxes = el.select("div.item-box")
        if (boxes.isNotEmpty() && itemBoxes.isNotEmpty()) {
            // 1) 条目：item-box 可能有多个且内容互为重复（外层/内层各一份），
            //    每个里面按 <p> 分段（一段=一门课），逐段行解析后按签名去重
            val entries = LinkedHashMap<String, Pair<CellInfo, Pair<Int?, Int?>>>()
            for (ib in itemBoxes) {
                // 按 <p> 前瞻切分（每个条目以 <p>课名</p> 开头），保留 <p> 原样
                val parts = ib.html().split(Regex("(?=<p[\\s>])"))
                val chunks = parts.filter { it.contains("</p>") }
                for (ch in chunks) {
                    for (parsed in parseCellBlocks(ch, allowFallback = true)) {
                        val (c, p) = parsed
                        val sig = "${c.name}|$p|${c.location}|${c.weeks}|${c.teacher}"
                        entries.putIfAbsent(sig, parsed)
                    }
                }
            }
            val mergedEntries = mergeLayerGroups(entries.values.toList())
            entries.clear()
            mergedEntries.forEachIndexed { index, entry -> entries[index.toString()] = entry }
            // 2) 卡片教师按"截断名前缀 + 周次一致"匹配给条目（前缀可能同头，如
            //    "电气工程学..."同时是学科前沿和专业英语的头，靠卡片上的周次区分）
            //    注意：卡片周次要剥掉"01~02~03小节"（否则 1,2,3 会混进周次），
            //    教师带".."结尾是页面自身截断，不可信、当没有用。
            val used = mutableSetOf<String>()
            for (b in boxes) {
                val lines = boxLinesOf(b)
                val name = lines.firstOrNull() ?: continue
                val teachers = lines.mapNotNull { RE_TEACHER.matchEntire(it)?.groupValues?.get(1) }
                    .flatMap(::teacherNames)
                val boxText = norm(b.select("span.text").text().ifEmpty { b.ownText() })
                val boxWeeks = parseWeeks(RE_PERIOD_SMALL.replace(boxText, " "))
                val stem = name.removeSuffix("...").removeSuffix("…")
                val periods = parsePeriodList(boxText.replace(Regex("第[^节]{1,20}周"), " "))
                val matching = entries.entries.filter { (_, value) ->
                    val course = value.first
                    (course.name == name || (stem != name && course.name.startsWith(stem))) &&
                        (boxWeeks.isEmpty() || course.weeks.isEmpty() || course.weeks == boxWeeks) &&
                        (periods == null || value.second.first == null ||
                            value.second == (periods.first() to periods.last()))
                }
                val teacher = teachers.distinct().joinToString(",")
                val available = matching.filter { it.key !in used }
                val exactWeek = available.filter { boxWeeks.isNotEmpty() && it.value.first.weeks == boxWeeks }
                val hit = (exactWeek.ifEmpty { available }).singleOrNull()
                if (hit != null) {
                    val course = hit.value.first
                    course.teacher = (teacherNames(course.teacher) + teachers).distinct().joinToString(",")
                    if (course.weeks.isEmpty()) course.weeks = boxWeeks
                    if (teacher.isNotEmpty()) used.add(hit.key)
                } else if (matching.isEmpty()) {
                    // 3) 卡片没有对应条目（浮层被另一门课占位）：由卡片直接建课
                    //    （截断名，页面级补全会用同页完整名替换）
                    val c = CellInfo()
                    c.name = name
                    c.teacher = teacher
                    if (c.name.isNotEmpty() && (periods != null || boxWeeks.isNotEmpty())) {
                        c.weeks = boxWeeks
                        entries["BOX|$name|$boxWeeks|$periods|$teacher"] =
                            c to (periods?.firstOrNull() to periods?.lastOrNull())
                    }
                }
            }
            return entries.values.toList()
        }
        if (itemBoxes.size >= 1) {
            val out = ArrayList<Pair<CellInfo, Pair<Int?, Int?>>>()
            for (b in itemBoxes) out.addAll(parseCellBlocks(b.html(), allowFallback))
            if (out.isNotEmpty()) return mergeLayerGroups(out)
        }
        // 标准课表页：每格多个呈现层——div.kbcontent1（显示层：课名/周次/教室，通常无教师）
        // 和 div.kbcontent（悬停完整层：课名/教师/教学楼/教室/节次）。
        // 全部解析后按课名合并互补（教师/节次以悬停层为准），同格两门课（不同名/不同师）各自成组。
        val layers = el.select("div.kbcontent, div.kbcontent1")
        if (layers.size >= 1) {
            val out = ArrayList<Pair<CellInfo, Pair<Int?, Int?>>>()
            for (b in layers) {
                out.addAll(parseCellBlocks(b.html(), allowFallback = b.selectFirst("font[title], span[title], b[title]") == null))
            }
            if (out.isNotEmpty()) return mergeLayerGroups(out)
        }
        // 都没有（旧版页面）：整个 td 一起解析
        return mergeLayerGroups(parseCellBlocks(el.html(), allowFallback))
    }

    /**
     * 跨层合并：同一格的"显示层组 + 悬停浮层组"是同一门课（同名），字段互补——
     * 教师/教学楼/节次以悬停层为准（显示层没有教师、周次不带节次）。
     * 同名但两套老师（单双周同名不同师的真两门课）才保留两条。
     */
    private fun mergeLayerGroups(
        all: List<Pair<CellInfo, Pair<Int?, Int?>>>
    ): List<Pair<CellInfo, Pair<Int?, Int?>>> {
        val merged = ArrayList<Pair<CellInfo, Pair<Int?, Int?>>>()
        // 优先放入节次、周次齐全的组，防止没有周次的显示层抢先与错误的浮层组结合。
        for ((c, p) in all.sortedByDescending { (group, period) ->
            (if (group.weeks.isEmpty()) 0 else 2) + (if (period.first == null) 0 else 1)
        }) {
            val teachers = teacherNames(c.teacher)
            val compatible = merged.indices.filter { i ->
                val (other, otherPeriod) = merged[i]
                val otherTeachers = teacherNames(other.teacher)
                other.name == c.name &&
                    (other.weeks.isEmpty() || c.weeks.isEmpty() || other.weeks == c.weeks) &&
                    (otherPeriod.first == null || p.first == null || otherPeriod == p) &&
                    (otherTeachers.isEmpty() || teachers.isEmpty() || otherTeachers.any { it in teachers })
            }
            val index = compatible.singleOrNull()
            if (index == null) {
                if (compatible.isEmpty()) merged.add(c to p)
                continue
            }
            val (prev, prevPeriod) = merged[index]
            prev.teacher = (teacherNames(prev.teacher) + teachers).distinct().joinToString(",")
            if (prev.rooms.isEmpty()) prev.rooms.addAll(c.rooms)
            if (prev.building.isEmpty()) prev.building = c.building
            if (prev.weeks.isEmpty()) prev.weeks = c.weeks
            prev.credit = prev.credit ?: c.credit
            if (prev.rooms.isNotEmpty()) {
                prev.location = normalizeLocation(prev.building, prev.rooms.joinToString("；"))
            } else if (prev.location.isEmpty() || prev.location == prev.building) {
                prev.location = c.location.ifEmpty { prev.location }
            }
            if (prevPeriod.first == null) merged[index] = prev to p
        }
        return merged
    }

    /**
     * 从格子里 jsxsd 的隐藏 input（name=jx0415zbdiv_<小节>，value="HASH-<星期列>-<组号>"）
     * 读出星期列。取不到返回 null，调用方退回表头网格推断。
     * 与 web/js/parser.js 的 cellDayFromInput 保持同步。
     */
    private fun cellDayFromInput(el: Element): Int? {
        for (inp in el.select("input[name^=jx0415zbdiv_]")) {
            val v = inp.attr("value")
            val m = Regex("-(\\d+)-(\\d+)$").find(v.trim()) ?: continue
            val d = m.groupValues[1].toIntOrNull() ?: continue
            if (d in 1..7) return d
        }
        return null
    }

    // ---- 工具 ----
    private fun norm(s: String) = s.replace(Regex("[\\u00a0\\u3000\\s]+"), " ").trim()

    /** 可见卡片 span.box 的文本行（<p>截断课名</p><p>教师：X</p>；小节周次在 span.text 里） */
    private fun boxLinesOf(box: Element): List<String> {
        val out = ArrayList<String>()
        for (p in box.select("p")) {
            norm(p.text()).takeIf { it.isNotEmpty() }?.let { out.add(it) }
        }
        if (out.isEmpty()) norm(box.text()).takeIf { it.isNotEmpty() }?.let { out.add(it) }
        return out
    }

    /**
     * 规范化教室显示：把"教学楼 + 教室"合成一个干净地点，去掉中间的破折号。
     *  - 在线课（教室含"在线"）：只留教室文本（如"新庄校区在线教学"）
     *  - 教学楼为空 / 是"其他"：只留教室
     *  - 其余：教学楼 + 空格 + 教室（如"教五楼 50320"）
     * 与 web/js/parser.js 的 normalizeLocation 保持同步。
     */
    private fun normalizeLocation(building: String, room: String): String {
        val b = building.trim().trim('【', '】').trim()
        val r = room.trim()
        if (r.isEmpty()) return b
        if (r.contains("在线")) return r
        // 教室文本统一去掉中间的破折号（"教五楼-50320" → "教五楼 50320"）
        val rClean = r.replace("-", " ").replace("　", " ").replace(Regex("\\s+"), " ").trim()
        if (b.isEmpty() || b == "其他") return rClean
        if (rClean.contains(b) || rClean.startsWith("教")) return rClean
        return "$b $rClean"
    }

    private fun isWeekLine(l: String) =
        l.any { it.isDigit() } && l.contains("周") &&
                !Regex("上课|地点|老师|教师").containsMatchIn(l)

    private fun parseWeeks(text: String): List<Int> =
        parseWeekNumbers(text, text.contains("单周"), text.contains("双周"))

    private fun parseRowPeriod(text: String): Pair<Int, Int>? {
        val m = Regex("第\\s*([一二三四五六])\\s*大节").find(text)
        if (m != null) DAJIE[m.groupValues[1]]?.let { return it }
        val r = RE_ROW_RANGE.find(text)
        if (r != null) return r.groupValues[1].toInt() to r.groupValues[2].toInt()
        val s = Regex("(\\d+)").find(text)
        if (s != null) return s.groupValues[1].toInt() to s.groupValues[1].toInt()
        return null
    }

    private fun parsePeriodList(text: String): List<Int>? {
        val match = RE_PERIOD_SMALL.find(text) ?: RE_PERIOD_RANGE.find(text)
            ?: RE_SINGLE_PERIOD.find(text) ?: return null
        val seg = match.groupValues[1]
        val out = sortedSetOf<Int>()
        for (mm in RE_NUM_RANGE.findAll(seg)) {
            val g = mm.groupValues
            if (g[1].isNotEmpty()) {
                var a = g[1].toInt(); var b = g[2].toInt()
                if (a > b) { val t = a; a = b; b = t }
                for (i in a..b) out.add(i)
            } else out.add(g[3].toInt())
        }
        return if (out.isEmpty()) null else out.toList()
    }

    private fun parseTime(text: String): Pair<String, String>? {
        val m = Regex("(\\d{1,2}):(\\d{2})\\s*[-~—–]\\s*(\\d{1,2}):(\\d{2})").find(text) ?: return null
        val g = m.groupValues
        return "%02d:%s".format(g[1].toInt(), g[2]) to "%02d:%s".format(g[3].toInt(), g[4])
    }

    private fun headerDay(text: String): Int {
        val s = norm(text)
        val map = mapOf('一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '日' to 7, '天' to 7)
        Regex("周\\s*([一二三四五六日天])").find(s)?.let { return map[it.groupValues[1].first()] ?: 0 }
        Regex("星期\\s*([一二三四五六日天])").find(s)?.let { return map[it.groupValues[1].first()] ?: 0 }
        return 0
    }

    private fun extractTerm(doc: Document): String {
        for (option in doc.select("select option[selected]")) {
            termCode(option.attr("value")).takeIf { it.isNotEmpty() }?.let { return it }
        }
        val body = doc.body()?.text() ?: ""
        Regex("\\d{4}\\s*[-—]\\s*\\d{4}\\s*学年\\s*第?\\s*[12]\\s*学期?").find(body)?.let { return norm(it.value) }
        // 强智新版门户：学期下拉选项形如 "2026-2027-1"（与 parser.js 保持同步）
        Regex("\\d{4}-\\d{4}-[12]").find(body)?.let { return it.value }
        return ""
    }

    internal fun termCode(term: String): String {
        val match = Regex("(\\d{4})\\s*[-—]\\s*(\\d{4})(?:\\s*[-—]\\s*|\\s*学年\\s*第?\\s*)([12])").find(term)
        return match?.groupValues?.drop(1)?.joinToString("-").orEmpty()
    }
}

