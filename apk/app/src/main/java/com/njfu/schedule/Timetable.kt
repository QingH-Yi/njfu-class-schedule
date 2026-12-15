package com.njfu.schedule

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerSnapDistance
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import kotlinx.coroutines.launch

private val campusInLocation = Regex("""[（(]?(?:新庄|淮安|白马)(?:主)?校区[）)]?[：:、]?""")
private val buildingRoomSpace = Regex("""(?<=楼)\s+(?=\d)""")
private const val ROOM_NUMBER = """[A-Za-z]*-?\d[A-Za-z0-9-]*"""
private val campusBeforeRoom = Regex("""(?<=楼)[\s–—-]*${campusInLocation.pattern}\s*(?=$ROOM_NUMBER$)""")
private val roomSeparator = Regex("""(?:(?<=楼)[\s–—-]*|[ \t]+)(?=$ROOM_NUMBER$)""")
private const val ARRANGEMENT_HEIGHT = 0.88f

internal fun shortCourseLocation(location: String, roomOnNextLine: Boolean = false): String {
    val shortLocation = location.replace(campusBeforeRoom, "").replace(campusInLocation, "").trim()
    return if (roomOnNextLine) shortLocation.replaceFirst(roomSeparator, "\n")
    else shortLocation.replace(buildingRoomSpace, "")
}

@Composable
private fun CourseCellText(
    course: Course,
    color: Color,
    span: Int,
    compact: Boolean,
    modifier: Modifier = Modifier,
    showWeeks: Boolean = false,
    dense: Boolean = false
) {
    val separateRoom = !compact && !showWeeks
    val stacked = separateRoom && span > 1
    val wideCard = stacked && LocalConfiguration.current.screenWidthDp >= 385
    val locationLines = remember(course.location, separateRoom) {
        val location = shortCourseLocation(course.location, roomOnNextLine = separateRoom)
        if (separateRoom) location.split('\n', limit = 2) else listOf(location)
    }
    val roomOnOwnLine = locationLines.size > 1
    val sidePadding = if (wideCard) 4.dp else 2.5.dp
    val verticalPadding = if (stacked) 4.dp else 2.dp
    val titleSize = when {
        dense -> 9.sp
        wideCard -> 12.5.sp
        stacked -> 11.sp
        else -> 10.5.sp
    }
    val titleLineHeight = when {
        dense -> 10.5.sp
        wideCard -> 14.5.sp
        stacked -> 13.sp
        else -> 12.sp
    }
    val titleLines = when {
        dense || (!stacked && roomOnOwnLine) -> 1
        stacked -> 4
        else -> 2
    }
    val detailSize = if (stacked) 10.sp else 8.5.sp
    val detailLineHeight = if (stacked) 12.sp else 10.sp
    Column(modifier.fillMaxWidth().padding(horizontal = sidePadding, vertical = verticalPadding)) {
        Text(
            course.name, color = color, fontSize = titleSize, lineHeight = titleLineHeight,
            fontWeight = if (stacked) FontWeight.Bold else FontWeight.SemiBold,
            letterSpacing = 0.sp, textAlign = TextAlign.Start,
            maxLines = titleLines, overflow = TextOverflow.Ellipsis
        )
        for (locationLine in locationLines) {
            if (locationLine.isBlank()) continue
            Text(
                locationLine, color = color, fontSize = detailSize, lineHeight = detailLineHeight,
                letterSpacing = 0.sp, textAlign = TextAlign.Start,
                maxLines = if (!roomOnOwnLine && !dense && (span > 1 || compact)) 2 else 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!compact) {
            val details = if (showWeeks) {
                listOf(course.teacher, weekLabel(course.weeks)).filter { it.isNotBlank() }.joinToString(" · ")
            } else course.teacher
            if (details.isNotBlank()) {
                Text(
                    details, color = color, fontSize = detailSize, lineHeight = detailLineHeight,
                    letterSpacing = 0.sp,
                    textAlign = TextAlign.Start, maxLines = if (span > 1) 2 else 1, overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun CourseCard(c: Course, campus: String, th: AppColors, compact: Boolean, onClick: () -> Unit) {
    val times = CampusTimes.times(campus)
    val t1 = c.startTime.ifEmpty { times[c.startPeriod]?.first ?: "" }
    val t2 = c.endTime.ifEmpty { times[c.endPeriod]?.second ?: "" }
    val span = if (c.startPeriod == c.endPeriod) "第${c.startPeriod}节"
    else "第${c.startPeriod}-${c.endPeriod}节"
    val (bg, fg) = remember(c.name, th, colorTickSignal.intValue) { courseCardColor(c.name, th) }
    Card(
        onClick = onClick,
        modifier = Modifier.padding(bottom = 8.dp).fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = th.surface)
    ) {
        Row(Modifier.fillMaxWidth().padding(12.dp)) {
            Column(
                Modifier.width(82.dp).background(bg, RoundedCornerShape(10.dp)).padding(vertical = 9.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(if (c.day == 0) "整周" else span, fontSize = 13.sp, lineHeight = 18.sp,
                    fontWeight = FontWeight.Bold, color = fg)
                if (c.day != 0 && t1.isNotEmpty() && t2.isNotEmpty()) {
                    Text("$t1–$t2", fontSize = 10.sp, lineHeight = 15.sp, color = fg)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(c.name, fontWeight = FontWeight.Bold, fontSize = 15.sp, lineHeight = 20.sp,
                    color = th.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val location = remember(c.location) { shortCourseLocation(c.location) }
                if (location.isNotEmpty()) Text(location, fontSize = 13.sp, lineHeight = 18.sp, color = th.textPrimary)
                if (!compact) {
                    if (c.teacher.isNotBlank()) Text(c.teacher, fontSize = 13.sp, lineHeight = 18.sp, color = th.textPrimary)
                    Text(weekLabel(c.weeks), fontSize = 12.sp, lineHeight = 17.sp, color = th.textSecondary)
                    if (!c.note.isNullOrEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            SheetIcon(SheetGlyph.Edit, th.textSecondary, 12.dp)
                            Text(c.note, fontSize = 12.sp, lineHeight = 17.sp, color = th.textPrimary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TimetableView(
    schedule: Schedule,
    currentWeek: Int,
    th: AppColors,
    today: LocalDate,
    nowPeriod: Int,
    settingsKey: Int,
    pagerState: PagerState,
    onCourseClick: (Course, Int) -> Unit,
    onAddCourse: (day: Int, period: Int, viewedWeek: Int) -> Unit,
    partner: PartnerSchedule? = null,
    showPartner: Boolean = false,
    onPartnerClick: (Course) -> Unit = {}
) {
    // 横向翻周手感：默认要拖过半屏才翻页（snapPositionalThreshold=0.5）、吸附动画偏软。
    // 这里调"更灵敏 + 更跟手"：拖过约 1/3 屏就翻页，吸附用无回弹的中等刚度 spring（收得更利落）。
    val pagerFling = PagerDefaults.flingBehavior(
        state = pagerState,
        pagerSnapDistance = PagerSnapDistance.atMost(1),
        snapAnimationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        snapPositionalThreshold = 0.34f
    )
    val viewedWeek = pagerState.settledPage + 1
    val scope = rememberCoroutineScope()
    val partnerCourses = if (showPartner) partner?.courses.orEmpty() else emptyList()
    val periodCount = remember(schedule.courses, partnerCourses) {
        if ((schedule.courses + partnerCourses).any { it.day != 0 && it.endPeriod == 12 }) 12 else 11
    }
    // 只有父行负责纵向滚动，避免预加载的相邻周改写当前周的滚动范围。
    val bottomRows = remember(schedule.courses, viewedWeek, partner, showPartner, schedule.termStartMonday) {
        fun rows(courses: List<Course>, week: Int) =
            (courses.count { it.day == 0 && (it.weeks.isEmpty() || week in it.weeks) } + 4) / 5
        val partnerWeek = if (showPartner && partner != null)
            CoupleCode.partnerWeek(schedule.termStartMonday, partner.termStartMonday, viewedWeek) else null
        rows(schedule.courses, viewedWeek) +
            if (partnerWeek != null && partner != null) rows(partner.courses, partnerWeek) else 0
    }
    var selectedKey by remember { mutableStateOf<String?>(null) }
    var selectedPeriod by remember { mutableIntStateOf(1) }
    // 翻周时清除选中高亮
    LaunchedEffect(viewedWeek) { selectedKey = null }
    // 外观设置只读一次；settingsKey 变化（改了设置）时重读——原先靠整树重建生效，现在显式带 key
    val showOtherWeek = remember(settingsKey) { Repository.showOtherWeekCourses }
    val startSunday = remember(settingsKey) { Repository.weekStartSunday }
    val dayCols = remember(startSunday) { if (startSunday) listOf(7, 1, 2, 3, 4, 5, 6) else (1..7).toList() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().background(th.surface).padding(bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(46.dp), contentAlignment = Alignment.Center) {
                Text("节次", fontSize = 11.sp, fontWeight = FontWeight.Medium, color = th.textSecondary)
            }
            // 日期条跟随同一个 Pager 的位移。滚动帧只平移图层，日期文字无需重新布局。
            val datePage = pagerState.currentPage
            Box(
                Modifier.weight(1f).height(44.dp).clipToBounds().testTag("dateStrip")
                    .scrollable(pagerState, Orientation.Horizontal, reverseDirection = true, flingBehavior = pagerFling)
            ) {
                val firstPage = (datePage - 1).coerceAtLeast(0)
                val lastPage = (datePage + 1).coerceAtMost(pagerState.pageCount - 1)
                for (page in firstPage..lastPage) {
                    key(page) {
                        val dates = remember(schedule.termStartMonday, page, startSunday) {
                            weekDates(schedule.termStartMonday, page + 1, startSunday)
                        }
                        Row(Modifier.fillMaxWidth().graphicsLayer {
                            translationX = (page - pagerState.currentPage - pagerState.currentPageOffsetFraction) * size.width
                        }) {
                            for ((i, date) in dates.withIndex()) {
                                val isToday = date == today
                                Column(
                                    Modifier.weight(1f).padding(horizontal = 2.dp).height(44.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (isToday) th.accent else Color.Transparent),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        if (isToday) "今天" else dayNameShort(dayCols[i]),
                                        fontSize = 12.sp, lineHeight = 17.sp,
                                        fontWeight = if (isToday) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isToday) th.onAccent else th.textPrimary
                                    )
                                    Text(
                                        date?.let { "${it.monthValue}/${it.dayOfMonth}" } ?: "",
                                        fontSize = 10.sp, lineHeight = 14.sp, maxLines = 1,
                                        color = if (isToday) th.onAccent else th.textSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = th.divider, thickness = 1.dp)

        // 滑到别的周时提示"回到本周"
        AnimatedVisibility(
            visible = viewedWeek != currentWeek,
            enter = expandVertically(tween(140)),
            exit = shrinkVertically(tween(110))
        ) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    "回到第 $currentWeek 周（本周）",
                    fontSize = 11.sp, color = th.accent,
                    modifier = Modifier
                        .padding(vertical = 4.dp)
                        .background(th.accent.copy(alpha = 0.2f), RoundedCornerShape(20.dp))
                        .clickable { scope.launch { pagerState.animateScrollToPage((currentWeek - 1).coerceIn(0, 52)) } }
                        .padding(horizontal = 12.dp, vertical = 3.dp)
                )
            }
        }

        WeekGridRow(bottomRows, periodCount, Modifier.weight(1f).fillMaxWidth()) { slotH ->
            // 左列：节次 + 上课时间（与课表格子共用纵向滚动状态，上下滑动时一起动）
            Column(Modifier.width(46.dp)) {
                // 当前正上的节次整列只算一次（原来每节都重新解析时间，是滑动卡顿的一处）
                val nowP = if (viewedWeek == currentWeek) nowPeriod else -1
                val campusTimes = CampusTimes.times(schedule.campus)
                for (p in 1..periodCount) {
                    val isNow = p == nowP
                    Box(Modifier.height(slotH).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(Modifier.deerLabel(th), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                "$p", fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold,
                                color = if (isNow) th.accent else th.textPrimary
                            )
                            val t = campusTimes[p]
                            Text(
                                t?.first ?: "", fontSize = 9.sp, lineHeight = 12.sp,
                                color = if (isNow) th.accent else th.textSecondary
                            )
                            Text(
                                t?.second ?: "", fontSize = 9.sp, lineHeight = 12.sp,
                                color = if (isNow) th.accent else th.textSecondary
                            )
                        }
                    }
                }
                // 按当前周和情侣课表的整周安排行数对齐左列。
                if (bottomRows > 0) {
                    Column {
                        repeat(bottomRows) { r ->
                            Box(Modifier.height(slotH * ARRANGEMENT_HEIGHT).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                if (r == 0) {
                                    Text("安排", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = th.textSecondary,
                                        modifier = Modifier.deerLabel(th))
                                }
                            }
                        }
                    }
                }
            }
            // 左右滑动切换周次，每页一周的 7 列课程
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.weight(1f)
                    .height(slotH * periodCount + slotH * ARRANGEMENT_HEIGHT * bottomRows)
                    .testTag("weekPager"),
                verticalAlignment = Alignment.Top,
                flingBehavior = pagerFling,
                beyondViewportPageCount = 1
            ) { page ->
                val week = page + 1
                val inWeek = remember(schedule.courses, week) {
                    schedule.courses.filter { it.weeks.isEmpty() || week in it.weeks }.groupBy { it.day }
                }
                val otherWeek = remember(schedule.courses, week, showOtherWeek) {
                    if (showOtherWeek) schedule.courses
                        .filter { it.weeks.isNotEmpty() && week !in it.weeks && it.day != 0 }
                        .groupBy { it.day }
                    else emptyMap()
                }
                val partnerInWeek = remember(partner, showPartner, schedule.termStartMonday, week) {
                    if (showPartner && partner != null)
                        CoupleCode.coursesForWeek(partner, schedule.termStartMonday, week).groupBy { it.day }
                    else emptyMap()
                }
                val dates = remember(schedule.termStartMonday, week, startSunday) {
                    weekDates(schedule.termStartMonday, week, startSunday)
                }
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().testTag("gridBody")) {
                        for ((i, day) in dayCols.withIndex()) {
                            key(day) {
                                val own = inWeek[day].orEmpty()
                                val alternate = otherWeek[day].orEmpty()
                                val theirs = partnerInWeek[day].orEmpty()
                                val segments = remember(own, alternate, theirs, periodCount) {
                                    timetableDaySegments(own, alternate, theirs, periodCount)
                                }
                                Column(
                                    Modifier.weight(1f).height(slotH * periodCount)
                                        .then(if (dates.getOrNull(i) == today) th.todayColumn() else Modifier)
                                        .drawBehind {
                                            for (p in 1 until periodCount) {
                                                val y = size.height * p / periodCount
                                                drawLine(
                                                    th.divider.copy(alpha = 0.6f), Offset(0f, y),
                                                    Offset(size.width, y), 0.5.dp.toPx()
                                                )
                                            }
                                        }
                                ) {
                                    for (segment in segments) {
                                        val c = segment.own
                                        val height = slotH * segment.span
                                        if (c != null || segment.theirs.isNotEmpty()) {
                                            val courseKey = "c:${c?.id}"
                                            val selected = c != null && !segment.dim && selectedKey == courseKey
                                            TimetableCourseBlock(
                                                segment, height, th, compact = showPartner, selected = selected,
                                                onOwnClick = { if (c != null) onCourseClick(c, week) },
                                                onOwnTap = {
                                                    if (c != null && (selectedKey == courseKey || segment.dim)) onCourseClick(c, week)
                                                    else selectedKey = courseKey
                                                },
                                                onPartnerClick = onPartnerClick
                                            )
                                        } else {
                                            val blankKey = "b:$day:${segment.start}"
                                            val blankSel = selectedKey == blankKey &&
                                                selectedPeriod in segment.start until (segment.start + segment.span)
                                            Box(
                                                Modifier.padding(1.dp)
                                                    .height(height - 2.dp).fillMaxWidth()
                                                    .clip(RoundedCornerShape(8.dp)).testTag(blankKey)
                                                    .pointerInput(day, segment.start, segment.span, week) {
                                                        detectTapGestures { point ->
                                                            val period = segment.start +
                                                                (point.y * segment.span / size.height).toInt().coerceIn(0, segment.span - 1)
                                                            if (selectedKey == blankKey && selectedPeriod == period) {
                                                                onAddCourse(day, period, week)
                                                            } else {
                                                                selectedKey = blankKey
                                                                selectedPeriod = period
                                                            }
                                                        }
                                                    }
                                            ) {
                                                if (blankSel) {
                                                    Box(
                                                        Modifier.align(Alignment.TopCenter)
                                                            .offset { IntOffset(0, (slotH * (selectedPeriod - segment.start)).roundToPx()) }
                                                            .height(slotH - 2.dp).fillMaxWidth()
                                                            .border(2.dp, th.accent, RoundedCornerShape(8.dp)),
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        Text("+", fontSize = 15.sp, color = th.accent)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val weekBottom = inWeek[0].orEmpty()
                    val partnerBottom = partnerInWeek[0].orEmpty()
                    if (weekBottom.isNotEmpty() || partnerBottom.isNotEmpty()) {
                        Column(Modifier.fillMaxWidth().testTag("bottomRow")) {
                            for (row in weekBottom.chunked(5)) {
                                ArrangementRow(row, startSunday, slotH, th, showPartner, false) { onCourseClick(it, week) }
                            }
                            for (row in partnerBottom.chunked(5)) {
                                ArrangementRow(row, startSunday, slotH, th, true, true, onPartnerClick)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArrangementRow(
    courses: List<Course>,
    startSunday: Boolean,
    slotHeight: Dp,
    th: AppColors,
    compact: Boolean,
    partner: Boolean,
    onClick: (Course) -> Unit
) {
    Row(Modifier.fillMaxWidth().height(slotHeight * ARRANGEMENT_HEIGHT).padding(vertical = 2.dp)) {
        if (startSunday) Spacer(Modifier.weight(1f))
        Row(Modifier.weight(5f).fillMaxHeight().testTag("bottomCards")) {
            for (course in courses) {
                val colors = if (partner) partnerCardColors(th.dark) else
                    remember(course.name, th, colorTickSignal.intValue) { courseCardColor(course.name, th) }
                CourseCellText(
                    course, colors.second, 1, compact,
                    Modifier.weight(1f).fillMaxHeight().padding(horizontal = 1.dp)
                        .clip(RoundedCornerShape(8.dp)).background(colors.first)
                        .clickable { onClick(course) },
                    showWeeks = true, dense = compact
                )
            }
        }
        Spacer(Modifier.weight(if (startSunday) 1f else 2f))
    }
}

/** 高度接近一屏时略微收紧行高，尽量显示完整安排。小屏仍可纵向滚动。 */
@Composable
private fun WeekGridRow(
    bottomRows: Int, periodCount: Int, modifier: Modifier, content: @Composable RowScope.(Dp) -> Unit
) {
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val slotH = with(density) {
            val px = (constraints.maxHeight / (periodCount + ARRANGEMENT_HEIGHT * bottomRows)).toInt()
            val minHeight = maxOf(54.dp.roundToPx(), 49.sp.roundToPx())
            px.coerceIn(minHeight, maxOf(minHeight, 58.dp.roundToPx())).toDp()
        }
        Row(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("weekScroll")) {
            content(slotH)
        }
    }
}

internal data class TimetableSegment(
    val start: Int,
    val span: Int,
    val own: Course?,
    val theirs: List<Course>,
    val dim: Boolean
)

/** 同一天逐节计算重合。只有显示内容一致的连续节次才合并为一张卡。 */
internal fun timetableDaySegments(
    courses: List<Course>,
    otherWeek: List<Course>,
    partner: List<Course>,
    periodCount: Int
): List<TimetableSegment> {
    val own = mergeSameNameVertical(courses)
    val alternate = otherWeek.sortedBy { it.startPeriod }
    val theirs = partner.sortedBy { it.startPeriod }
    val segments = mutableListOf<TimetableSegment>()
    for (period in 1..periodCount) {
        val main = own.firstOrNull { period in it.startPeriod..it.endPeriod }
        val shared = theirs.filter { period in it.startPeriod..it.endPeriod }
        val faded = if (main == null && shared.isEmpty())
            alternate.firstOrNull { period in it.startPeriod..it.endPeriod } else null
        val current = TimetableSegment(period, 1, main ?: faded, shared, dim = faded != null)
        val last = segments.lastOrNull()
        if (last != null && last.own == current.own && last.theirs == current.theirs && last.dim == current.dim) {
            segments[segments.lastIndex] = last.copy(span = last.span + 1)
        } else {
            segments.add(current)
        }
    }
    return segments
}

@Composable
private fun TimetableCourseBlock(
    segment: TimetableSegment,
    height: Dp,
    th: AppColors,
    compact: Boolean,
    selected: Boolean,
    onOwnClick: () -> Unit,
    onOwnTap: () -> Unit,
    onPartnerClick: (Course) -> Unit
) {
    val shape = RoundedCornerShape(if (!compact && segment.span > 1) 10.dp else 8.dp)
    val scale = animateFloatAsState(
        targetValue = if (selected) 0.96f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "courseSelection"
    )
    val own = segment.own
    val overlaps = own != null && segment.theirs.isNotEmpty()
    val dense = segment.theirs.size > 1 || (segment.span == 1 && overlaps)
    Column(
        Modifier.padding(horizontal = 1.dp, vertical = 1.dp).height(height - 2.dp)
            .fillMaxWidth().graphicsLayer { scaleY = scale.value }
            .clip(shape).then(if (selected) Modifier.border(2.dp, th.accent, shape) else Modifier)
            .then(if (overlaps) Modifier.testTag("paired:${own?.id}") else Modifier)
    ) {
        if (own != null) {
            val colors = remember(own.name, th, colorTickSignal.intValue) { courseCardColor(own.name, th) }
            val background = if (segment.dim) colors.first.copy(alpha = 0.30f) else colors.first
            val foreground = if (segment.dim) colors.second.copy(alpha = 0.55f) else colors.second
            val tap by rememberUpdatedState(onOwnTap)
            CourseCellText(
                own, foreground, segment.span, compact,
                Modifier.weight(1f).fillMaxWidth().background(background).clipToBounds()
                    .then(if (th.deer && !segment.dim) Modifier.deerGlaze(colors.second, th.dark) else Modifier)
                    .semantics { onClick("打开课程详情") { onOwnClick(); true } }
                    .pointerInput(own, segment.start) { detectTapGestures { tap() } },
                dense = dense
            )
        }
        val (partnerBg, partnerFg) = partnerCardColors(th.dark)
        for (course in segment.theirs) {
            if (overlaps) HorizontalDivider(thickness = 1.dp, color = PARTNER_TINT.copy(alpha = 0.45f))
            CourseCellText(
                course, partnerFg, segment.span, compact = true,
                Modifier.weight(1f).fillMaxWidth().background(partnerBg).clipToBounds()
                    .testTag("partner:${course.id}").clickable { onPartnerClick(course) },
                dense = dense
            )
        }
    }
}

/** 列表视图里 TA 的课程卡片（玫瑰色底，点开只读详情）。
 *  dimmed=true 表示这周不上（列表是全学期总览），整体淡化并标出实际周次 */
@Composable
fun PartnerCourseCard(
    c: Course,
    th: AppColors,
    dimmed: Boolean = false,
    subtitle: String? = null,
    onClick: () -> Unit
) {
    val colors = partnerCardColors(th.dark)
    Card(
        Modifier.padding(bottom = 8.dp).fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (dimmed) colors.first.copy(alpha = 0.45f) else colors.first
        )
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    c.name, fontWeight = FontWeight.Bold, fontSize = 15.sp,
                    color = colors.second.copy(alpha = if (dimmed) 0.6f else 1f),
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (subtitle != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        subtitle, fontSize = 10.sp, color = colors.second.copy(alpha = 0.75f),
                        maxLines = 1
                    )
                }
            }
            val location = remember(c.location) { shortCourseLocation(c.location) }
            if (location.isNotEmpty()) {
                Text(
                    location, fontSize = 11.5.sp, lineHeight = 16.sp,
                    color = colors.second.copy(alpha = if (dimmed) 0.55f else 0.85f)
                )
            }
        }
    }
}
