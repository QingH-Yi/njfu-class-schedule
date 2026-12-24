"""南林课程表 · 课表归档服务。"""

import hmac
import json
import os
import re
import sqlite3
import threading
import time
from contextlib import closing, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

PORT = int(os.environ.get("PORT", "8787"))
DB_PATH = os.environ.get("DB_PATH", os.path.join(os.path.dirname(os.path.abspath(__file__)), "reviews.db"))
CAPTURE_TOKEN = os.environ.get("CAPTURE_TOKEN", "")
MAX_CAPTURE_BYTES = 512 * 1024

MAX_CONCURRENT_CONN = 64       # 并发连接上限（机器 1.7G 内存无 swap，线程多了会 OOM）
_connection_lock = threading.Lock()
_active_conns = 0

CAPTURE_ID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")


@contextmanager
def db():
    """每次请求新开一个连接：sqlite3 连接不能跨线程复用，ThreadingHTTPServer 是多线程的。"""
    with closing(sqlite3.connect(DB_PATH, timeout=10)) as conn, conn:
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL")
        yield conn


def init_db():
    with db() as c:
        c.executescript(
            """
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
        not isinstance(capture_id, str) or not CAPTURE_ID_RE.fullmatch(capture_id)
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
    server_version = "NJFUArchive/1.0"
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

    def log_message(self, fmt, *args):
        print("%s - %s" % (self.address_string(), fmt % args))

    def do_OPTIONS(self):
        self._send(204, {})

    def do_GET(self):
        path = urlparse(self.path).path
        if path == "/api/health":
            return self._send(200, {"ok": True, "time": int(time.time())})
        return self._send(404, {"error": "not found"})

    def do_POST(self):
        path = urlparse(self.path).path
        if path == "/api/captures":
            return self._post_capture()
        self.close_connection = True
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
        with _connection_lock:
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
            with _connection_lock:
                _active_conns -= 1


def main():
    init_db()
    srv = BoundedThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    print(
        f"[archive-server] listening on :{PORT}  db={DB_PATH}  "
        f"max_conn={MAX_CONCURRENT_CONN}"
    )
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
