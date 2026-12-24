(function (kind) {
    // User-triggered local preview only. Never read inputs, cookies, or hidden identity columns.
    const origin = "https://jwxt.njfu.edu.cn";
    if (location.origin !== origin || !["selection", "exams"].includes(kind)) return null;
    const exam = kind === "exams";
    const path = exam ? /^\/jsxsd\/xsks\/xsksap_(query|list)$/i :
                        /^\/jsxsd\/xkgl\/(xsxkjgcx|loadXsxkjgList)$/i;
    const allowed = exam ? /^(考试时间|考试日期|时间|日期|起止时间|考试地点|考试场地|考场名称|考场|教室|考室|座位号?|考试批次|考试场次|校区|考试校区|授课教师|课程编号)$/ :
        /^(课程编号|课程代码|课程号|学分|学时|总学时|课程类别|课程性质|教学班|任课教师|授课教师|教师|授课老师|任课老师|上课时间|上课地点|选课状态|审核状态|选课结果|选课时间|选课方式|开课学期)$/;
    const name = /^(?:(?:[(（【\[]课程(?:编号|代码|号)[)）】\]]|课程(?:编号|代码|号)[/、])?课程名(?:称)?|考试课程名称|考试科目|科目|科目名称|课程|考试课程)(?:[(（【\[/](?:课程)?(?:编号|代码|号)[)）】\]]?)?$/;
    const docs = [document];
    const visible = node => node.getClientRects().length && node.ownerDocument.defaultView.getComputedStyle(node).visibility !== "hidden";
    function rows(table) {
        return Array.from(table.rows).filter(r => visible(r) && !r.closest("tfoot"));
    }
    for (let i=0; i<docs.length; i++) {
        const doc = docs[i];
        if (doc.querySelector('input[type=password]')) continue;
        for (const frame of doc.querySelectorAll("iframe,frame")) {
            try {
                const child = frame.contentDocument;
                if (visible(frame) && child && child.location.origin === origin &&
                    docs.length < 12 && !docs.includes(child)) docs.push(child);
            } catch (_) {}
        }
        if (!path.test(doc.location.pathname.split(";")[0])) continue;
        for (const table of doc.querySelectorAll("table")) {
            if (!visible(table) || table.closest(".layui-table-fixed")) continue;
            const grid = rows(table);
            for (let h=0; h<Math.min(5,grid.length); h++) {
                const headers = Array.from(grid[h].cells, c => c.innerText.replace(/[\s▲▼↑↓*＊]/g,""));
                const title = headers.findIndex(s => name.test(s));
                if (title < 0 || !headers.some(s => allowed.test(s))) continue;
                const split = table.closest(".layui-table-header");
                const body = split && split.closest(".layui-table-view")?.querySelector(".layui-table-main table");
                const records = body ? rows(body) : grid.slice(h+1);
                const items = [];
                for (const tr of records) {
                    if (items.length >= 200 || tr.cells.length !== headers.length) continue;
                    const item = {};
                    headers.forEach((label,j) => {
                        if (j !== title && !allowed.test(label)) return;
                        const c = tr.cells[j];
                        if (!visible(c)) return;
                        const value = c.innerText.trim().replace(/\s+/g," ").slice(0,200);
                        if (value) item[j===title ? "课程名称" : label] = value;
                    });
                    if (item["课程名称"] && Object.keys(item).length > 1) items.push(item);
                }
                if (items.length) return {items};
            }
        }
    }
    return null;
})
