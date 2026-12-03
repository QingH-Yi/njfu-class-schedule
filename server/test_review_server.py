#!/usr/bin/env python3
"""投票服务端单元测试：不起真 HTTP，直接调业务函数（sqlite 临时库）。

跑法：cd server && python3 -m unittest test_review_server -v
"""

import hashlib
import os
import sqlite3
import tempfile
import unittest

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

    def test_device_hash_is_sha256_not_raw(self):
        h = srv.hash_device(dev(1))
        self.assertEqual(len(h), 64)
        self.assertNotIn(dev(1), h)
        self.assertEqual(h, hashlib.sha256(dev(1).encode()).hexdigest())


if __name__ == "__main__":
    unittest.main()
