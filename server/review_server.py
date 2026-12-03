#!/usr/bin/env python3
"""
南林课程表 · 课程点评服务端

零依赖：只用 Python 标准库（http.server + sqlite3 + json）。
数据存 SQLite 单文件，不需要任何外部服务。

设计要点：
  - 匿名：客户端生成随机 UUID 作为 device id，服务端【只存其 SHA-256 哈希】，
    不存学号、不存原始 id。这样既能实现"只能删自己的"，又拿不到任何身份信息。
  - 维度：点评按 (课名, 老师) 聚合。同一门课不同老师差别很大，分开存更准。
  - 评价：只有两档——推荐(2) / 不推荐(1)。不给 1-5 星，避免"打几分"的纠结，
    列表摘要显示推荐率（推荐数 / 总数）。
  - 限流：同一 device 每分钟最多发 3 条、点赞 30 次，防刷。
  - 内容：长度 1..500，服务端二次校验；课名/老师长度也限死。
  - 审核：保留一个管理接口（ADMIN_TOKEN 环境变量），不设 token 就关闭。

运行：
  python3 review_server.py            # 默认 0.0.0.0:8787，数据存 ./reviews.db
  PORT=9000 DB_PATH=/data/reviews.db ADMIN_TOKEN=xxx python3 review_server.py
"""

import hashlib
import json
import os
import re
import sqlite3
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

PORT = int(os.environ.get("PORT", "8787"))
DB_PATH = os.environ.get("DB_PATH", os.path.join(os.path.dirname(os.path.abspath(__file__)), "reviews.db"))
ADMIN_TOKEN = os.environ.get("ADMIN_TOKEN", "")  # 空 = 关闭管理接口

MAX_CONTENT = 500
MAX_NAME = 60
MAX_TEACHER = 40
# 限流窗口：device -> (窗口起始时间, 计数)
RATE_LIMITS = {"post": (60, 3), "like": (60, 30), "delete": (60, 5)}
_rate_buckets = {}

# 点评里不该出现的东西：手机号 / 身份证 / 邮箱，服务端兜底拒掉（客户端也会提示）
Phone_RE = re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)")
ID_RE = re.compile(r"(?<!\d)\d{17}[\dXx](?!\d)")
EMAIL_RE = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}")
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
            CREATE TABLE IF NOT EXISTS reviews (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                course      TEXT NOT NULL,
                teacher     TEXT NOT NULL,
                device_hash TEXT NOT NULL,
                rating      INTEGER NOT NULL CHECK (rating IN (1, 2)),
                content     TEXT NOT NULL,
                likes       INTEGER NOT NULL DEFAULT 0,
                created_at  INTEGER NOT NULL,
                deleted     INTEGER NOT NULL DEFAULT 0
            );
            CREATE INDEX IF NOT EXISTS idx_reviews_course ON reviews(course, teacher, deleted, id);
            CREATE INDEX IF NOT EXISTS idx_reviews_device ON reviews(device_hash);

            CREATE TABLE IF NOT EXISTS likes (
                review_id   INTEGER NOT NULL,
                device_hash TEXT NOT NULL,
                PRIMARY KEY (review_id, device_hash)
            );

            CREATE TABLE IF NOT EXISTS meta (
                key   TEXT PRIMARY KEY,
                value TEXT
            );
            """
        )


def hash_device(device: str) -> str:
    return hashlib.sha256(device.encode("utf-8")).hexdigest()


def rate_ok(kind: str, key: str) -> bool:
    """固定窗口限流。key 用 device_hash，不存原始 id。"""
    window, limit = RATE_LIMITS[kind]
    now = int(time.time())
    bucket = _rate_buckets.setdefault(kind, {})
    start, count = bucket.get(key, (now, 0))
    if now - start >= window:
        start, count = now, 0
    count += 1
    bucket[key] = (start, count)
    # 粗略清理：桶太大时整表重置（防内存无限涨）
    if len(bucket) > 10000:
        for k, (s, _) in list(bucket.items()):
            if now - s >= window:
                del bucket[k]
    return count <= limit


def clean_text(s: str, limit: int) -> str:
    s = (s or "").replace("\r\n", "\n").replace("\r", "\n").strip()
    return s[:limit]


def validate_review_body(body: dict) -> tuple:
    """返回 (ok, error, fields)"""
    device = (body.get("device") or "").strip().lower()
    if not DEVICE_RE.match(device):
        return False, "设备标识无效", None
    course = clean_text(body.get("course", ""), MAX_NAME)
    teacher = clean_text(body.get("teacher", ""), MAX_TEACHER)
    content = clean_text(body.get("content", ""), MAX_CONTENT)
    rating = body.get("rating")
    if not course:
        return False, "课程名不能为空", None
    if not content:
        return False, "点评内容不能为空", None
    # 严格：不接受 bool（True 会被当 1）、不接受浮点（int(1.5) 截成 1 就放过了）
    if isinstance(rating, bool) or not isinstance(rating, int):
        if isinstance(rating, str) and rating.strip() in ("1", "2"):
            rating = int(rating)
        else:
            return False, "评价只能是推荐或不推荐", None
    if rating not in (1, 2):
        return False, "评价只能是推荐或不推荐", None
    # 隐私兜底：点评里夹带手机号/身份证/邮箱一律拒掉
    for pat, label in ((Phone_RE, "手机号"), (ID_RE, "身份证号"), (EMAIL_RE, "邮箱")):
        if pat.search(content):
            return False, f"点评里不能包含{label}", None
    return True, "", dict(device=device, course=course, teacher=teacher, content=content, rating=rating)


def row_to_json(r) -> dict:
    return {
        "id": r["id"],
        "course": r["course"],
        "teacher": r["teacher"],
        "rating": r["rating"],
        "content": r["content"],
        "likes": r["likes"],
        "createdAt": r["created_at"],
        "mine": False,  # 由调用方按 device_hash 填
    }


class Handler(BaseHTTPRequestHandler):
    server_version = "NJFUReview/1.0"
    protocol_version = "HTTP/1.1"

    # ---- 工具 ----
    def _send(self, code: int, payload: dict):
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Admin-Token")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def _body(self) -> dict:
        n = int(self.headers.get("Content-Length") or 0)
        if n <= 0 or n > 64 * 1024:
            return {}
        try:
            return json.loads(self.rfile.read(n).decode("utf-8"))
        except Exception:
            return {}

    def _query(self) -> dict:
        q = parse_qs(urlparse(self.path).query)
        return {k: v[0] for k, v in q.items()}

    def _device_from_body(self) -> str:
        return hash_device((self._body().get("device") or "").strip().lower())

    def log_message(self, fmt, *args):
        # 不打印 device 等信息，只打方法/路径/状态
        print("%s - %s" % (self.address_string(), fmt % args))

    # ---- 路由 ----
    def do_OPTIONS(self):
        self._send(204, {})

    def do_GET(self):
        path = urlparse(self.path).path
        if path == "/api/health":
            return self._send(200, {"ok": True, "time": int(time.time())})
        if path == "/api/reviews":
            return self._list_reviews()
        return self._send(404, {"error": "not found"})

    def do_POST(self):
        path = urlparse(self.path).path
        if path == "/api/reviews":
            return self._post_review()
        m = re.match(r"^/api/reviews/(\d+)/like$", path)
        if m:
            return self._like_review(int(m.group(1)))
        return self._send(404, {"error": "not found"})

    def do_DELETE(self):
        path = urlparse(self.path).path
        m = re.match(r"^/api/reviews/(\d+)$", path)
        if m:
            return self._delete_review(int(m.group(1)))
        return self._send(404, {"error": "not found"})

    # ---- 实现 ----
    def _list_reviews(self):
        q = self._query()
        course = clean_text(q.get("course", ""), MAX_NAME)
        teacher = clean_text(q.get("teacher", ""), MAX_TEACHER)
        if not course:
            return self._send(400, {"error": "缺少课程名"})
        try:
            limit = max(1, min(int(q.get("limit", "50")), 100))
        except ValueError:
            limit = 50
        # 看列表不需要身份；传了 device 就用来标"哪条是我的"
        device_raw = (q.get("device") or "").strip().lower()
        dh = hash_device(device_raw) if DEVICE_RE.match(device_raw) else ""

        with db() as c:
            rows = c.execute(
                "SELECT * FROM reviews WHERE course=? AND teacher=? AND deleted=0 "
                "ORDER BY likes DESC, created_at DESC LIMIT ?",
                (course, teacher, limit),
            ).fetchall()
            liked = set()
            if dh:
                liked = {
                    r[0]
                    for r in c.execute(
                        "SELECT review_id FROM likes WHERE device_hash=?", (dh,)
                    )
                }
            total = c.execute(
                "SELECT COUNT(*), SUM(CASE WHEN rating=2 THEN 1 ELSE 0 END) "
                "FROM reviews WHERE course=? AND teacher=? AND deleted=0",
                (course, teacher),
            ).fetchone()
        out = []
        for r in rows:
            j = row_to_json(r)
            j["mine"] = bool(dh) and r["device_hash"] == dh
            j["liked"] = r["id"] in liked
            out.append(j)
        total_n = total[0] or 0
        rec_n = total[1] or 0
        return self._send(
            200,
            {
                "reviews": out,
                "total": total_n,
                "recommended": rec_n,
                "recommendRate": round(rec_n / total_n, 3) if total_n else None,
            },
        )

    def _post_review(self):
        body = self._body()
        ok, err, f = validate_review_body(body)
        if not ok:
            return self._send(400, {"error": err})
        dh = hash_device(f["device"])
        if not rate_ok("post", dh):
            return self._send(429, {"error": "发得太快了，歇一会儿再发"})
        with db() as c:
            cur = c.execute(
                "INSERT INTO reviews (course, teacher, device_hash, rating, content, created_at) "
                "VALUES (?, ?, ?, ?, ?, ?)",
                (f["course"], f["teacher"], dh, f["rating"], f["content"], int(time.time())),
            )
            rid = cur.lastrowid
        return self._send(201, {"id": rid})

    def _like_review(self, rid: int):
        raw = (self._body().get("device") or "").strip().lower()
        if not DEVICE_RE.match(raw):
            return self._send(400, {"error": "设备标识无效"})
        dh = hash_device(raw)
        if not rate_ok("like", dh):
            return self._send(429, {"error": "操作太频繁"})
        with db() as c:
            r = c.execute("SELECT id FROM reviews WHERE id=? AND deleted=0", (rid,)).fetchone()
            if not r:
                return self._send(404, {"error": "点评不存在"})
            exists = c.execute(
                "SELECT 1 FROM likes WHERE review_id=? AND device_hash=?", (rid, dh)
            ).fetchone()
            if exists:
                c.execute("DELETE FROM likes WHERE review_id=? AND device_hash=?", (rid, dh))
                c.execute("UPDATE reviews SET likes = MAX(likes - 1, 0) WHERE id=?", (rid,))
                liked = False
            else:
                c.execute("INSERT INTO likes (review_id, device_hash) VALUES (?, ?)", (rid, dh))
                c.execute("UPDATE reviews SET likes = likes + 1 WHERE id=?", (rid,))
                liked = True
            n = c.execute("SELECT likes FROM reviews WHERE id=?", (rid,)).fetchone()[0]
        return self._send(200, {"liked": liked, "likes": n})

    def _delete_review(self, rid: int):
        # 两种身份：本人（device 匹配）或管理员（X-Admin-Token）
        admin = ADMIN_TOKEN and self.headers.get("X-Admin-Token") == ADMIN_TOKEN
        with db() as c:
            r = c.execute("SELECT device_hash, deleted FROM reviews WHERE id=?", (rid,)).fetchone()
            if not r or r["deleted"]:
                return self._send(404, {"error": "点评不存在"})
            if admin:
                c.execute("UPDATE reviews SET deleted=1 WHERE id=?", (rid,))
                return self._send(200, {"deleted": True, "by": "admin"})
            dh = self._device_from_body()
            if not dh or dh != r["device_hash"]:
                return self._send(403, {"error": "只能删除自己的点评"})
            if not rate_ok("delete", dh):
                return self._send(429, {"error": "操作太频繁"})
            c.execute("UPDATE reviews SET deleted=1 WHERE id=?", (rid,))
        return self._send(200, {"deleted": True, "by": "owner"})


def main():
    init_db()
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    print(f"[review-server] listening on :{PORT}  db={DB_PATH}  admin={'on' if ADMIN_TOKEN else 'off'}")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
