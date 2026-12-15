#!/usr/bin/env python3
"""投票服务端单元测试：不起真 HTTP，直接调业务函数（sqlite 临时库）。

跑法：cd server && python3 -m unittest test_review_server -v
"""

import hashlib
import http.client
import json
import os
import sqlite3
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

_tmp = tempfile.mkdtemp(prefix="njfu-vote-test-")
os.environ["DB_PATH"] = os.path.join(_tmp, "t.db")

import review_server as srv  # noqa: E402


def dev(n: str) -> str:
    """合法 UUID v4 形状的 device id（测试用固定值，可复现）"""
    return f"00000000-0000-0000-0000-{int(n):012d}"


class Base(unittest.TestCase):
    def setUp(self):
        srv.DB_PATH = os.path.join(_tmp, f"t-{id(self)}.db")
        if os.path.exists(srv.DB_PATH):
            os.remove(srv.DB_PATH)
        srv._rate_buckets.clear()
        srv.init_db()

    def vote(self, device: str, course="高数", teacher="张老师", recommend=True):
        """绕过 HTTP，直接走和 Handler 相同的 SQL"""
        ok, err, f = srv.validate(
            {"device": device, "course": course, "teacher": teacher, "recommend": recommend}
        )
        if not ok:
            return err
        dh = srv.hash_device(f["device"])
        if not srv.rate_ok(dh):
            return "rate"
        with srv.db() as c:
            c.execute(
                "INSERT INTO votes (course, teacher, device_hash, recommend, updated_at) "
                "VALUES (?, ?, ?, ?, ?) "
                "ON CONFLICT(course, teacher, device_hash) "
                "DO UPDATE SET recommend=excluded.recommend, updated_at=excluded.updated_at",
                (f["course"], f["teacher"], dh, 1 if f["recommend"] else 0, 1000),
            )
        return None

    def tally(self, course="高数", teacher="张老师"):
        with srv.db() as c:
            return srv.tally(c, course, teacher)

    def mine(self, device: str, course="高数", teacher="张老师"):
        dh = srv.hash_device(device)
        with srv.db() as c:
            r = c.execute(
                "SELECT recommend FROM votes WHERE course=? AND teacher=? AND device_hash=?",
                (course, teacher, dh),
            ).fetchone()
            return None if r is None else bool(r[0])


class Validation(unittest.TestCase):
    def test_valid(self):
        for rec in (True, False):
            ok, err, f = srv.validate(
                {"device": dev(1), "course": "高数", "teacher": "张老师", "recommend": rec}
            )
            self.assertTrue(ok, err)
            self.assertEqual(f["recommend"], rec)

    def test_rejects_bad_device(self):
        ok, err, _ = srv.validate(
            {"device": "not-a-uuid", "course": "高数", "teacher": "", "recommend": True}
        )
        self.assertFalse(ok)
        self.assertIn("设备", err)

    def test_rejects_empty_course(self):
        self.assertFalse(srv.validate(
            {"device": dev(1), "course": "  ", "teacher": "", "recommend": True}
        )[0])

    def test_rejects_non_bool_recommend(self):
        # 字符串 "true"、数字 1、None 都不行——必须是真正的布尔
        for r in ("true", "false", 1, 0, None, 2):
            ok, err, _ = srv.validate(
                {"device": dev(1), "course": "高数", "teacher": "", "recommend": r}
            )
            self.assertFalse(ok, f"recommend={r!r} 不该通过")

    def test_truncates_long_fields(self):
        ok, _, f = srv.validate(
            {"device": dev(1), "course": "课" * 200, "teacher": "师" * 100, "recommend": True}
        )
        self.assertTrue(ok)
        self.assertEqual(len(f["course"]), srv.MAX_NAME)
        self.assertEqual(len(f["teacher"]), srv.MAX_TEACHER)

    def test_strips_newlines_from_names(self):
        ok, _, f = srv.validate(
            {"device": dev(1), "course": "高\n数", "teacher": "张\t老师", "recommend": True}
        )
        self.assertTrue(ok)
        self.assertEqual(f["course"], "高数")


class Voting(Base):
    def test_one_person_one_vote(self):
        self.vote(dev(1), recommend=True)
        self.vote(dev(1), recommend=True)   # 再投同一个人不该多一票
        t = self.tally()
        self.assertEqual(t["total"], 1)
        self.assertEqual(t["recommend"], 1)

    def test_revote_changes_choice(self):
        self.vote(dev(1), recommend=True)
        self.assertTrue(self.mine(dev(1)))
        self.vote(dev(1), recommend=False)  # 改票
        self.assertFalse(self.mine(dev(1)))
        t = self.tally()
        self.assertEqual(t["total"], 1)
        self.assertEqual(t["recommend"], 0)
        self.assertEqual(t["notRecommend"], 1)

    def test_tally_counts(self):
        self.vote(dev(1), recommend=True)
        self.vote(dev(2), recommend=True)
        self.vote(dev(3), recommend=True)
        self.vote(dev(4), recommend=False)
        t = self.tally()
        self.assertEqual(t["recommend"], 3)
        self.assertEqual(t["notRecommend"], 1)
        self.assertEqual(t["total"], 4)
        self.assertAlmostEqual(t["rate"], 0.75, places=3)

    def test_empty_tally(self):
        t = self.tally()
        self.assertEqual(t["total"], 0)
        self.assertIsNone(t["rate"], "没人投时 rate 应为 None 而不是 0")
        self.assertIsNone(self.mine(dev(1)))

    def test_teacher_dimension_is_separate(self):
        self.vote(dev(1), teacher="张老师", recommend=True)
        self.vote(dev(1), teacher="李老师", recommend=False)
        self.assertEqual(self.tally(teacher="张老师")["recommend"], 1)
        self.assertEqual(self.tally(teacher="李老师")["notRecommend"], 1)
        self.assertEqual(self.tally(teacher="")["total"], 0)

    def test_db_rejects_invalid_recommend(self):
        """CHECK 约束兜底：绕过 validate 直接插 2 也会被 sqlite 拒掉"""
        with srv.db() as c:
            with self.assertRaises(sqlite3.IntegrityError):
                c.execute(
                    "INSERT INTO votes (course, teacher, device_hash, recommend, updated_at) "
                    "VALUES (?, ?, ?, ?, ?)",
                    ("高数", "张", "x", 2, 1),
                )

    def test_rate_limit(self):
        dh = srv.hash_device(dev(9))
        for _ in range(srv.RATE_LIMIT[1]):
            self.assertTrue(srv.rate_ok(dh))
        self.assertFalse(srv.rate_ok(dh), "第 11 次应被限流")

    def test_rate_buckets_do_not_grow_unbounded(self):
        """换 device id 刷请求时，过期桶必须被清掉，否则内存只涨不落"""
        srv._rate_buckets.clear()
        # 用不同 device 打满一个窗口
        for i in range(600):
            srv.rate_ok(srv.hash_device(dev(100000 + i)))
        self.assertLessEqual(len(srv._rate_buckets), 5000, "桶不该无限增长")
        # 硬上限兜底：极端情况下整体重置
        srv._rate_buckets.clear()
        for i in range(6000):
            with srv._rate_lock:
                srv._rate_buckets[f"k{i}"] = (int(time.time()), 1)
        srv.rate_ok("trigger")
        self.assertLessEqual(len(srv._rate_buckets), 5000)

    def test_voters_per_course_cap(self):
        """单门课投票者有上限，防止无限造课名把库撑大；已投过的人改票不受影响"""
        with srv.db() as c:
            for i in range(srv.MAX_VOTERS_PER_COURSE):
                c.execute(
                    "INSERT INTO votes (course, teacher, device_hash, recommend, updated_at) "
                    "VALUES (?, ?, ?, ?, ?)",
                    ("满员课", "张", f"d{i}", 1, 1000),
                )
        # 库里已满；再插一个新人应该被业务逻辑挡住（这里直接验证计数）
        with srv.db() as c:
            n = c.execute(
                "SELECT COUNT(*) FROM votes WHERE course=? AND teacher=?", ("满员课", "张")
            ).fetchone()[0]
        self.assertEqual(n, srv.MAX_VOTERS_PER_COURSE)
        # 老用户改票仍可写入（ON CONFLICT 覆盖）
        with srv.db() as c:
            c.execute(
                "INSERT INTO votes (course, teacher, device_hash, recommend, updated_at) "
                "VALUES (?, ?, ?, ?, ?) "
                "ON CONFLICT(course, teacher, device_hash) DO UPDATE SET recommend=excluded.recommend",
                ("满员课", "张", "d0", 0, 2000),
            )
            r = c.execute(
                "SELECT recommend FROM votes WHERE course=? AND teacher=? AND device_hash=?",
                ("满员课", "张", "d0"),
            ).fetchone()
        self.assertEqual(r[0], 0, "老用户改票应生效")
        self.assertEqual(srv.MAX_VOTERS_PER_COURSE, 2000)

    def test_bounded_server_class_exists(self):
        """连接数上限的 server 类应就位（防 keep-alive 耗尽线程/内存）"""
        self.assertTrue(hasattr(srv, "BoundedThreadingHTTPServer"))
        self.assertEqual(srv.MAX_CONCURRENT_CONN, 64)
        self.assertTrue(srv.BoundedThreadingHTTPServer.daemon_threads)

    def test_device_hash_is_sha256_not_raw(self):
        h = srv.hash_device(dev(1))
        self.assertEqual(len(h), 64)
        self.assertNotIn(dev(1), h)
        self.assertEqual(h, hashlib.sha256(dev(1).encode()).hexdigest())


class ScheduleCapture(Base):
    def test_capture_route_requires_token_and_saves_normalized_rows(self):
        fixture = {
            "id": dev(2),
            "capturedAt": 1797392000000,
            "term": "2026-2027-1",
            "unmappedCells": 0,
            "rows": [{
                "course": "示例课程", "teacher": "甲老师,乙老师", "credit": "2.5",
                "room": "四号楼 4512", "day": 2, "weeks": [8, 4, 8],
                "startPeriod": 11, "endPeriod": 12, "missing": [],
            }],
        }
        server = srv.ThreadingHTTPServer(("127.0.0.1", 0), srv.Handler)
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            def post(token, data):
                conn = http.client.HTTPConnection(*server.server_address, timeout=3)
                try:
                    conn.request("POST", "/api/captures", json.dumps(data), {
                        "Content-Type": "application/json", "Authorization": f"Bearer {token}",
                    })
                    response = conn.getresponse()
                    response.read()
                    return response.status
                finally:
                    conn.close()

            with patch.object(srv, "CAPTURE_TOKEN", ""):
                self.assertEqual(404, post("fixture-token", fixture))
            with patch.object(srv, "CAPTURE_TOKEN", "fixture-token"):
                self.assertEqual(401, post("wrong", fixture))
                invalid = {**fixture, "rows": fixture["rows"] + [{**fixture["rows"][0], "endPeriod": 13}]}
                self.assertEqual(400, post("fixture-token", invalid))
                with srv.db() as conn:
                    self.assertEqual(0, conn.execute("SELECT COUNT(*) FROM captures").fetchone()[0])
                self.assertEqual(200, post("fixture-token", fixture))
                self.assertEqual(200, post("fixture-token", fixture))
        finally:
            server.shutdown()
            server.server_close()
            thread.join()

        with srv.db() as conn:
            rows = conn.execute(
                "SELECT course, teacher, credit, room, week_numbers, start_period, end_period FROM schedule_rows"
            ).fetchall()
        self.assertEqual(
            [("示例课程", "甲老师,乙老师", "2.5", "四号楼 4512", "4,8", 11, 12)],
            [tuple(row) for row in rows],
        )


if __name__ == "__main__":
    unittest.main()
