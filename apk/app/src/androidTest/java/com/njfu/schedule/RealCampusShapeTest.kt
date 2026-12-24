package com.njfu.schedule

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.gson.JsonParser
import java.util.regex.Pattern
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in structural probe against the account already signed in on a disposable
 * emulator. It prints only table geometry and allow-listed public column names;
 * response bodies and cell values never leave the process.
 */
@RunWith(AndroidJUnit4::class)
class RealCampusShapeTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    @Test
    fun reportSelectionTableShapeWithoutValues() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realCampusShape") == "true")
        Repository.init(ctx)
        val login = CampusSession.current(ctx)
        assertNotNull("A real interactive login is required", login)
        if (!Python.isStarted()) Python.start(AndroidPlatform(ctx.applicationContext))
        val sk = ctx.assets.open("skills/njfu-mcp/SKILL.md").bufferedReader().use { it.readText() }
        val ref = ctx.assets.open("skills/njfu-mcp/references/tools.md").bufferedReader().use { it.readText() }
        val root = java.io.File(ctx.noBackupFilesDir, "campus-mcp-v2").absolutePath
        val py = Python.getInstance().getModule("builtins")
        val ns = py.callAttr("dict")
        ns.callAttr("__setitem__", "root", root)
        ns.callAttr("__setitem__", "user", login!!.user)
        ns.callAttr("__setitem__", "skill", sk)
        ns.callAttr("__setitem__", "ref", ref)
        py.callAttr(
            "exec",
            """
import json, re
from campus_agent import Campus
from njfu_mcp.adapters.jwxt import _AcademicTables, _academic_grid, _academic_heading

campus = Campus(root, user, "", skill, ref)
jwxt = campus.server.service.jwxt
original = jwxt._raw_request
captured = []
def wrapped(jar, path, **kwargs):
    text = original(jar, path, **kwargs)
    captured.append((path, kwargs.get("method", "GET"), text))
    return text
jwxt._raw_request = wrapped
error_kind = ""
error_type = ""
try:
    jwxt.get_selection(semester="2026-2027-1")
except Exception as exc:
    error_kind = getattr(exc, "kind", type(exc).__name__)
    error_type = type(exc).__name__
finally:
    jwxt._raw_request = original

SAFE_HEADINGS = {
    "序号", "课程名称", "课程编号", "课程号", "课程代码", "课程名", "课程",
    "学分", "学时", "总学时", "课程类别", "课程性质", "课程属性", "课程归属",
    "授课教师", "任课教师", "上课教师", "教师", "教学班", "教学班号", "选课状态",
    "选课结果", "审核状态", "选课时间", "选课类型", "上课时间", "上课地点",
    "开课学院", "开课单位", "考核方式", "选课记录", "操作", "备注", "打印",
    "起止周", "周学时", "节次", "星期", "考试性质", "是否选中",
}
def span_sig(raw_row):
    return ["r%d-c%d-%s" % (h, w, tag) for _, h, w, tag in raw_row]
def cell_shape(value):
    v = value.strip()
    if not v:
        return "empty"
    if re.fullmatch(r"\d+(?:\.\d+)?", v):
        return "num:%d" % len(v)
    if re.search(r"\d{4}[-/年]\d{1,2}", v):
        return "date-like:%d" % len(v)
    if len(v) <= 4:
        return "short:%d" % len(v)
    if len(v) <= 12:
        return "medium:%d" % len(v)
    return "long:%d" % len(v)
def safe_heading(value):
    normalized = _academic_heading(value)
    return normalized if normalized in SAFE_HEADINGS else ("unknown:%d" % len(normalized))

report = {
    "error": error_kind,
    "errorType": error_type,
    "captures": [{"path": p.rsplit("/", 1)[-1], "method": m, "length": len(t),
                  "looksJson": t.lstrip().startswith(("{", "["))} for p, m, t in captured],
    "responses": [],
}
for capture_index, (_, _, text) in enumerate(captured):
    parser = _AcademicTables()
    clean = re.sub(r"(?is)<(script|style|noscript)\b[^>]*>.*?</\1>", "", text)
    parser.feed(clean)
    response = {"capture": capture_index, "tableCount": len(parser.tables), "tables": []}
    for table_index, (raw, dynamic, legacy) in enumerate(parser.tables):
        grid = _academic_grid(raw)
        table = {"index": table_index, "dynamic": dynamic, "legacy": legacy,
                 "rawRows": len(raw), "gridRows": len(grid), "rows": [], "singleCellRows": []}
        for row_index, cells in enumerate(raw):
            headings = [safe_heading("".join(parts)) for parts, _, _, _ in cells]
            grid_row = grid[row_index] if row_index < len(grid) else []
            table["rows"].append({
                "i": row_index,
                "rawCells": len(cells),
                "spans": span_sig(cells),
                "gridCells": len(grid_row),
                "headings": headings,
                "cellShapes": [cell_shape(v) for v in grid_row],
            })
            if len(table["rows"]) >= 40:
                break
        for row_index, row in enumerate(grid):
            populated = [(i, v.strip()) for i, v in enumerate(row) if v.strip()]
            if row_index and len(populated) == 1:
                col, value = populated[0]
                serial = bool(col == 0 and re.fullmatch(r"\d{1,3}", value))
                between = False
                if serial and row_index > 1 and row_index + 1 < len(grid):
                    left = grid[row_index - 1][0].strip()
                    right = grid[row_index + 1][0].strip()
                    if re.fullmatch(r"\d{1,3}", left) and re.fullmatch(r"\d{1,3}", right):
                        between = int(left) + 1 == int(value) and int(value) + 1 == int(right)
                table["singleCellRows"].append({
                    "row": row_index, "column": col, "numeric": bool(re.fullmatch(r"\d{1,3}", value)),
                    "serialFrame": serial, "sequentialBetweenNeighbors": between,
                })
        response["tables"].append(table)
    report["responses"].append(response)
probe_result = json.dumps(report, ensure_ascii=False, separators=(",", ":"))
            """.trimIndent(),
            ns
        )
        val output = py.callAttr("eval", "probe_result", ns).toString()
        output.chunked(2400).forEachIndexed { index, chunk ->
            Log.i("RealCampusShape", "[$index] $chunk")
        }
        val cached = CampusVault.load(ctx, "academic:${login.user}:selection")
        val report = readAcademicReport(cached, fresh = true)
        Log.i(
            "RealCampusSelection",
            "rows=${report?.rows?.size ?: -1},semester=${report?.semester != null},updated=${report?.date != null}"
        )
    }

    @Test
    fun agentSelectionUsesRealNjfuMcp() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realCampusAgent") == "true")
        Repository.init(ctx)
        val login = CampusSession.current(ctx)
        assertNotNull("A real interactive login is required", login)
        val request = CampusQuery(
            "academic", LocalDate.of(2026, 12, 23), "xz", "0102"
        ).json(LocalDate.of(2026, 12, 23)).apply {
            addProperty("kind", "selection")
            addProperty("semester", "2026-2027-1")
        }
        val answer = runBlocking { CampusRuntime.run(ctx, login, request) }
        val obj = JsonParser.parseString(answer).asJsonObject
        val rows = obj["items"].asJsonArray
        val safeKeys = rows.flatMap { it.asJsonObject.keySet() }.toSet()
        Log.i(
            "RealCampusAgent",
            "rows=${rows.size()},semester=${obj["semester"]?.asString == "2026-2027-1"},keys=${safeKeys.joinToString(",")}"
        )
        assertTrue(rows.size() > 0)
        assertTrue(!answer.contains("REAUTH:") && !answer.contains("诊断码"))
    }

    @Test
    fun inspectRealMeterSessionMetadata() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realMeterMeta") == "true")
        Repository.init(ctx)
        val login = CampusSession.current(ctx)
        assertNotNull("A real interactive login is required", login)
        val realLogin = login!!
        var cas: List<String> = emptyList()
        var icard: List<String> = emptyList()
        var casHeaderPresent = false
        inst.runOnMainSync {
            val manager = SchoolSession.manager(ctx, realLogin.user)
            assertNotNull("Isolated WebView profile is required", manager)
            val cookieManager = manager!!
            fun names(url: String): List<String> =
                Pattern.compile("(?:^|;\\s*)([^=\\s;]+)=")
                    .matcher(cookieManager.getCookie(url).orEmpty())
                    .let { matcher ->
                        buildList { while (matcher.find()) add(matcher.group(1)!!) }
                    }
            cas = names(SchoolSession.CAS)
            icard = names(ICARD_HOME)
            casHeaderPresent = SchoolSession.casHeader(cookieManager.getCookie(SchoolSession.CAS)).isNotEmpty()
        }
        val prefs = ctx.getSharedPreferences("campus_power", android.content.Context.MODE_PRIVATE)
        val record = PowerRecord.parse(CampusVault.load(ctx, "room:${realLogin.user}"))
        val profileService = record?.dorm?.service.orEmpty()
        val profileBuilding = record?.dorm?.building.orEmpty()
        val compactService = profileService.filterNot { it.isWhitespace() || it in "、，,;；" }
            .removePrefix("白马校区").removePrefix("白马")
            .removeSuffix("电费")
        val firstGroupMatch = compactService == "杉苑1-5幢竹苑1幢"
        val secondGroupMatch = compactService == "竹苑2-6幢"
        val buildingListed = profileBuilding in setOf("杉苑1幢", "杉苑2幢", "杉苑3幢", "杉苑4幢", "杉苑5幢", "竹苑1幢")
        val buildingTarget = Regex("""^(.+?)(\d+)(幢|栋|号楼)$""").matchEntire(profileBuilding)
        val buildingMatchesFirst = buildingTarget?.let { match ->
            (match.groupValues[1] == "杉苑" && match.groupValues[3] == "幢" &&
                match.groupValues[2].toInt() in 1..5) || profileBuilding == "竹苑1幢"
        } == true
        Log.i(
            "RealMeterMeta",
            "casNames=${cas.size}:${cas.joinToString(",")},casHeader=$casHeaderPresent," +
                "icardNames=${icard.size}:${icard.joinToString(",")},record=${record != null}," +
                "reading=${record?.value?.isNotBlank() == true},ssoOptIn=${prefs.getBoolean("sso:${realLogin.user}", false)}," +
                "serviceHasWhiteHorse=${profileService.contains("白马")},serviceHasFee=${profileService.contains("电费")}," +
                "firstGroupMatch=$firstGroupMatch,secondGroupMatch=$secondGroupMatch,buildingListed=$buildingListed," +
                "buildingMatchesFirst=$buildingMatchesFirst"
        )
        assertTrue(casHeaderPresent)
        assertTrue(record != null)
    }
}
