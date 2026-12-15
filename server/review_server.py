#!/usr/bin/env python3
"""
南林课程表 · 课程推荐投票服务端

零依赖：只用 Python 标准库（http.server + sqlite3 + json）。
数据存 SQLite 单文件，不需要任何外部服务。

模型（v2，纯投票，没有文字内容）：
  - 维度：(课名, 老师)。同一门课不同老师差别很大，分开统计更准。
  - 每人每门课一票：推荐(2) / 不推荐(1)。再投 = 改票。
  - 匿名：客户端生成随机 UUID 作为 device id，服务端【只存其 SHA-256 哈希】，
    不存学号、不存原始 id。用它实现"一人一票"。
  - 限流：同一 device 每分钟最多投 10 次，防刷。
  - 没有内容字段 → 没有文字审核问题。

接口：
  GET    /api/vote?course=&teacher=&device=   → { recommend, notRecommend, rate, mine }
  POST   /api/vote   { device, course, teacher, recommend: true/false }
  GET    /api/health

运行：
  python3 review_server.py            # 默认 0.0.0.0:8787，数据存 ./reviews.db
  PORT=9000 DB_PATH=/data/reviews.db python3 review_server.py
"""

import hashlib
import hmac
import json
import os
import re
import sqlite3
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

PORT = int(os.environ.get("PORT", "8787"))
DB_PATH = os.environ.get("DB_PATH", os.path.join(os.path.dirname(os.path.abspath(__file__)), "reviews.db"))
CAPTURE_TOKEN = os.environ.get("CAPTURE_TOKEN", "")
MAX_CAPTURE_BYTES = 512 * 1024

MAX_NAME = 60
MAX_TEACHER = 40
MAX_VOTERS_PER_COURSE = 2000   # 单门课的投票者上限，防止无限造课名把库撑大
RATE_LIMIT = (60, 10)          # 窗口 60s，最多 10 次
MAX_CONCURRENT_CONN = 64       # 并发连接上限（机器 1.7G 内存无 swap，线程多了会 OOM）
_rate_buckets = {}
_rate_lock = threading.Lock()
_active_conns = 0

DEVICE_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")


def db():
    """每次请求新开一个连接：sqlite3 连接不能跨线程复用，ThreadingHTTPServer 是多线程的。"""
    conn = sqlite3.connect(DB_PATH, timeout=10)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    return conn


def init_db():
    with db() as c:
        c.executescript(
            """
            CREATE TABLE IF NOT EXISTS votes (
                course      TEXT NOT NULL,
                teacher     TEXT NOT NULL,
                device_hash TEXT NOT NULL,
                recommend   INTEGER NOT NULL CHECK (recommend IN (0, 1)),
                updated_at  INTEGER NOT NULL,
                PRIMARY KEY (course, teacher, device_hash)
            );
            CREATE INDEX IF NOT EXISTS idx_votes_course ON votes(course, teacher);

            CREATE TABLE IF NOT EXISTS meta (
                key   TEXT PRIMARY KEY,
                value TEXT
            );

            CREATE TABLE IF NOT EXISTS captures (
                id TEXT PRIMARY KEY,
                captured_at INTEGER NOT NULL,
                term TEXT NOT NULL,
                unmapped_cells INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS schedule_rows (
                capture_id TEXT NOT NULL REFERENCES captures(id),
                line INTEGER NOT NULL,
                course TEXT NOT NULL,
                teacher TEXT NOT NULL,
                credit TEXT,
                room TEXT NOT NULL,
                day INTEGER NOT NULL,
                week_numbers TEXT NOT NULL,
                start_period INTEGER NOT NULL,
                end_period INTEGER NOT NULL,
                missing_fields TEXT NOT NULL,
                PRIMARY KEY (capture_id, line)
            );
            """
        )


def hash_device(device: str) -> str:
    return hashlib.sha256(device.encode("utf-8")).hexdigest()


def rate_ok(key: str) -> bool:
    """固定窗口限流。key 用 device_hash，不存原始 id。

    加锁是因为 ThreadingHTTPServer 是多线程的，dict 读写要保护。
    每次调用都顺手清掉过期桶——否则攻击者换 device id 就能无限注入 key，
    机器只有 1.7G 内存且无 swap，这种泄漏迟早 OOM。
    """
    window, limit = RATE_LIMIT
    now = int(time.time())
    with _rate_lock:
        start, count = _rate_buckets.get(key, (now, 0))
        if now - start >= window:
            start, count = now, 0
        count += 1
        _rate_buckets[key] = (start, count)
        # 每次都清过期项（成本 O(n)，n 通常很小；设上限避免极端情况下拖慢请求）
        if len(_rate_buckets) > 500:
            for k, (s, _) in list(_rate_buckets.items()):
                if now - s >= window:
                    del _rate_buckets[k]
            # 清完还超硬上限 = 有人在刷：直接整体重置，宁可放过几个也不让内存涨
            if len(_rate_buckets) > 5000:
                _rate_buckets.clear()
    return count <= limit


def clean_text(s: str, limit: int) -> str:
    return (s or "").replace("\r", "").replace("\n", "").strip()[:limit]


def validate(body: dict) -> tuple:
    """返回 (ok, error, fields)"""
    device = (body.get("device") or "").strip().lower()
    if not DEVICE_RE.match(device):
        return False, "设备标识无效", None
    course = clean_text(body.get("course", ""), MAX_NAME)
    teacher = clean_text(body.get("teacher", ""), MAX_TEACHER)
    if not course:
        return False, "课程名不能为空", None
    rec = body.get("recommend")
    if not isinstance(rec, bool):
        return False, "请选择推荐或不推荐", None
    return True, "", dict(device=device, course=course, teacher=teacher, recommend=rec)


def tally(c, course: str, teacher: str) -> dict:
    row = c.execute(
        "SELECT COUNT(*), SUM(recommend) FROM votes WHERE course=? AND teacher=?",
        (course, teacher),
    ).fetchone()
    total = row[0] or 0
    rec = row[1] or 0
    return {
        "recommend": rec,
        "notRecommend": total - rec,
        "total": total,
        "rate": round(rec / total, 3) if total else None,
    }


def save_capture(body: dict) -> bool:
    """核对入库结构后按批次一次写入。相同 ID 重发时沿用已成功写入的批次。"""
    if not isinstance(body, dict):
        return False
    capture_id = body.get("id")
    created = body.get("capturedAt")
    term = body.get("term")
    unmapped = body.get("unmappedCells")
    courses = body.get("rows")
    if (
        not isinstance(capture_id, str) or not DEVICE_RE.fullmatch(capture_id)
        or type(created) is not int or not 0 < created < 10**14
        or not isinstance(term, str) or len(term) > 60
        or type(unmapped) is not int or not 0 <= unmapped <= 2000
        or not isinstance(courses, list) or not 0 < len(courses) <= 1000
    ):
        return False

    lines = []
    for index, row in enumerate(courses, 1):
        if not isinstance(row, dict):
            return False
        course = row.get("course")
        teacher = row.get("teacher")
        credit = row.get("credit")
        room = row.get("room")
        day = row.get("day")
        start = row.get("startPeriod")
        end = row.get("endPeriod")
        weeks = row.get("weeks")
        missing = row.get("missing")
        if (
            not all(isinstance(s, str) and len(s) <= 500 for s in (course, teacher, room))
            or not course.strip()
            or (credit is not None and (not isinstance(credit, str) or not re.fullmatch(r"[0-9]{1,3}(\.[0-9]{1,4})?", credit)))
            or type(day) is not int or not 0 <= day <= 7
            or type(start) is not int or type(end) is not int or not 1 <= start <= end <= 12
            or not isinstance(weeks, list) or len(weeks) > 53
            or any(type(week) is not int or not 1 <= week <= 53 for week in weeks)
            or not isinstance(missing, list) or len(missing) > 6
            or any(field not in ("课程", "课名", "教师", "学分", "教室", "周次", "节次") for field in missing)
        ):
            return False
        lines.append((
            capture_id, index, course, teacher, credit, room, day,
            ",".join(str(week) for week in sorted(set(weeks))), start, end, ",".join(missing),
        ))

    with db() as conn:
        inserted = conn.execute(
            "INSERT OR IGNORE INTO captures (id, captured_at, term, unmapped_cells) VALUES (?, ?, ?, ?)",
            (capture_id, created, term, unmapped),
        )
        if inserted.rowcount:
            conn.executemany(
                "INSERT INTO schedule_rows (capture_id, line, course, teacher, credit, room, day, "
                "week_numbers, start_period, end_period, missing_fields) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                lines,
            )
    return True


class Handler(BaseHTTPRequestHandler):
    server_version = "NJFUVote/2.0"
    protocol_version = "HTTP/1.1"

    def _send(self, code: int, payload: dict):
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def _body(self, max_bytes=16 * 1024) -> dict:
        try:
            n = int(self.headers.get("Content-Length") or 0)
            if not 0 < n <= max_bytes:
                self.close_connection = True
                return {}
            body = json.loads(self.rfile.read(n).decode("utf-8"))
            return body if isinstance(body, dict) else {}
        except (ValueError, OSError):
            return {}

    def _query(self) -> dict:
        q = parse_qs(urlparse(self.path).query)
        return {k: v[0] for k, v in q.items()}

    def log_message(self, fmt, *args):
        print("%s - %s" % (self.address_string(), fmt % args))

    def do_OPTIONS(self):
        self._send(204, {})

    def do_GET(self):
        path = urlparse(self.path).path
        if path == "/api/health":
            return self._send(200, {"ok": True, "time": int(time.time())})
        if path == "/api/vote":
            return self._get_vote()
        return self._send(404, {"error": "not found"})

    def do_POST(self):
        path = urlparse(self.path).path
        if path == "/api/vote":
            return self._post_vote()
        if path == "/api/captures":
            return self._post_capture()
        return self._send(404, {"error": "not found"})

    def _post_capture(self):
        if not CAPTURE_TOKEN:
            self.close_connection = True
            return self._send(404, {"error": "not found"})
        authorization = self.headers.get("Authorization", "").encode("utf-8")
        if not hmac.compare_digest(authorization, f"Bearer {CAPTURE_TOKEN}".encode("utf-8")):
            self.close_connection = True
            return self._send(401, {"error": "归档令牌无效"})
        if not save_capture(self._body(MAX_CAPTURE_BYTES)):
            return self._send(400, {"error": "课表归档字段无效"})
        return self._send(200, {"ok": True})

    def _device_hash_from_query(self) -> str:
        raw = (self._query().get("device") or "").strip().lower()
        return hash_device(raw) if DEVICE_RE.match(raw) else ""

    def _get_vote(self):
        q = self._query()
        course = clean_text(q.get("course", ""), MAX_NAME)
        teacher = clean_text(q.get("teacher", ""), MAX_TEACHER)
        if not course:
            return self._send(400, {"error": "缺少课程名"})
        dh = self._device_hash_from_query()
        with db() as c:
            out = tally(c, course, teacher)
            mine = None
            if dh:
                r = c.execute(
                    "SELECT recommend FROM votes WHERE course=? AND teacher=? AND device_hash=?",
                    (course, teacher, dh),
                ).fetchone()
                if r:
                    mine = bool(r[0])
        out["mine"] = mine   # None=没投过 / True=投了推荐 / False=投了不推荐
        return self._send(200, out)

    def _post_vote(self):
        ok, err, f = validate(self._body())
        if not ok:
            return self._send(400, {"error": err})
        dh = hash_device(f["device"])
        if not rate_ok(dh):
            return self._send(429, {"error": "操作太频繁，歇一会儿再试"})
        with db() as c:
            # 防撑库：攻击者可以用任意课名 + 自己的 device 无限插行。
            # 这里限制单门课的投票者总数；已投过的人改票不受影响。
            already = c.execute(
                "SELECT 1 FROM votes WHERE course=? AND teacher=? AND device_hash=?",
                (f["course"], f["teacher"], dh),
            ).fetchone()
            if not already:
                n = c.execute(
                    "SELECT COUNT(*) FROM votes WHERE course=? AND teacher=?",
                    (f["course"], f["teacher"]),
                ).fetchone()[0]
                if n >= MAX_VOTERS_PER_COURSE:
                    return self._send(429, {"error": "这门课的投票已满"})
            # 一人一票：主键 (course, teacher, device_hash)，再投 = 改票
            c.execute(
                "INSERT INTO votes (course, teacher, device_hash, recommend, updated_at) "
                "VALUES (?, ?, ?, ?, ?) "
                "ON CONFLICT(course, teacher, device_hash) "
                "DO UPDATE SET recommend=excluded.recommend, updated_at=excluded.updated_at",
                (f["course"], f["teacher"], dh, 1 if f["recommend"] else 0, int(time.time())),
            )
            out = tally(c, f["course"], f["teacher"])
        out["mine"] = f["recommend"]
        return self._send(200, out)


class BoundedThreadingHTTPServer(ThreadingHTTPServer):
    """并发连接有上限的 ThreadingHTTPServer。

    默认实现每个连接起一个线程且不设上限。HTTP/1.1 keep-alive 下，攻击者开一堆
    连接就能把线程/内存耗尽——这台机器 1.7G 内存、无 swap，OOM 会连累同机的博客。
    超限时直接拒绝（503），让客户端重试，而不是排队拖垮机器。
    """

    daemon_threads = True
    request_queue_size = 32   # 握手队列，别让内核攒太多半开连接

    def process_request(self, request, client_address):
        global _active_conns
        with _rate_lock:
            if _active_conns >= MAX_CONCURRENT_CONN:
                over = True
            else:
                _active_conns += 1
                over = False
        if over:
            try:
                self.send_error(503, "Server busy")
            except Exception:
                pass
            self.close_request(request)
            return
        super().process_request(request, client_address)

    def process_request_thread(self, request, client_address):
        global _active_conns
        try:
            super().process_request_thread(request, client_address)
        finally:
            with _rate_lock:
                _active_conns -= 1


def main():
    init_db()
    srv = BoundedThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    print(
        f"[vote-server] listening on :{PORT}  db={DB_PATH}  "
        f"max_conn={MAX_CONCURRENT_CONN}"
    )
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
