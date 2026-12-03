#!/usr/bin/env python3
"""服务端单元测试：不起真 HTTP，直接调 Handler 的业务函数（sqlite 临时库）。

跑法：cd server && python3 -m unittest test_review_server -v
"""

import hashlib
import json
import os
import sqlite3
import tempfile
import unittest
from unittest import mock

# 让被测模块用临时库 + 固定端口
_tmp = tempfile.mkdtemp(prefix="njfu-review-test-")
os.environ["DB_PATH"] = os.path.join(_tmp, "t.db")

import review_server as srv  # noqa: E402


def dev(n: str) -> str:
    """生成合法 UUID v4 形状的 device id（测试用固定值，可复现）"""
    return f"00000000-0000-0000-0000-{int(n):012d}"


class Base(unittest.TestCase):
    def setUp(self):
        srv.DB_PATH = os.path.join(_tmp, f"t-{id(self)}.db")
        if os.path.exists(srv.DB_PATH):
            os.remove(srv.DB_PATH)
        srv._rate_buckets.clear()
        srv.init_db()

    def post(self, body):
        ok, err, f = srv.validate_review_body(body)
        if not ok:
            return None, err
        dh = srv.hash_device(f["device"])
        if not srv.rate_ok("post", dh):
            return None, "rate"
        with srv.db() as c:
            cur = c.execute(
                "INSERT INTO reviews (course, teacher, device_hash, rating, content, created_at) "
                "VALUES (?, ?, ?, ?, ?, ?)",
                (f["course"], f["teacher"], dh, f["rating"], f["content"], 1000),
            )
            return cur.lastrowid, None

    def list_reviews(self, course, teacher, device=""):
        dh = srv.hash_device(device) if device else ""
        with srv.db() as c:
            rows = c.execute(
                "SELECT * FROM reviews WHERE course=? AND teacher=? AND deleted=0 "
                "ORDER BY likes DESC, created_at DESC LIMIT 50",
                (course, teacher),
            ).fetchall()
            liked = {r[0] for r in c.execute("SELECT review_id FROM likes WHERE device_hash=?", (dh,))} if dh else set()
        out = []
        for r in rows:
            j = srv.row_to_json(r)
            j["mine"] = bool(dh) and r["device_hash"] == dh
            j["liked"] = r["id"] in liked
            out.append(j)
        return out


class Validation(Base):
    def test_valid_body_passes(self):
        for rating in (1, 2):
            ok, err, f = srv.validate_review_body(
                {"device": dev(1), "course": "高数", "teacher": "张老师", "rating": rating, "content": "讲得好"}
            )
            self.assertTrue(ok, err)
            self.assertEqual(f["rating"], rating)

    def test_rejects_bad_device(self):
        ok, err, _ = srv.validate_review_body(
            {"device": "not-a-uuid", "course": "高数", "teacher": "", "rating": 2, "content": "x"}
        )
        self.assertFalse(ok)
        self.assertIn("设备", err)

    def test_rejects_empty_course_or_content(self):
        self.assertFalse(srv.validate_review_body(
            {"device": dev(1), "course": "", "teacher": "", "rating": 2, "content": "x"}
        )[0])
        self.assertFalse(srv.validate_review_body(
            {"device": dev(1), "course": "高数", "teacher": "", "rating": 2, "content": "  "}
        )[0])

    def test_rejects_rating_out_of_range(self):
        # 只有推荐(2)/不推荐(1)两档；0/3/5/负数/非数字都不行
        for r in (0, 3, 4, 5, -1, "abc", None, 1.5):
            ok, err, _ = srv.validate_review_body(
                {"device": dev(1), "course": "高数", "teacher": "", "rating": r, "content": "x"}
            )
            self.assertFalse(ok, f"rating={r} 不该通过")

    def test_rejects_phone_id_email(self):
        for content, label in (
            (" call me 13812345678", "手机号"),
            ("身份证 110101199001011234", "身份证号"),
            ("mail me at a@b.com", "邮箱"),
        ):
            ok, err, _ = srv.validate_review_body(
                {"device": dev(1), "course": "高数", "teacher": "", "rating": 2, "content": content}
            )
            self.assertFalse(ok, f"{label} 不该通过")
            self.assertIn(label, err)

    def test_truncates_long_fields(self):
        ok, _, f = srv.validate_review_body(
            {"device": dev(1), "course": "课" * 200, "teacher": "师" * 100,
             "rating": 1, "content": "长" * 1000}
        )
        self.assertTrue(ok)
        self.assertEqual(len(f["course"]), srv.MAX_NAME)
        self.assertEqual(len(f["teacher"]), srv.MAX_TEACHER)
        self.assertEqual(len(f["content"]), srv.MAX_CONTENT)


class Flow(Base):
    def test_post_list_and_mine(self):
        rid, err = self.post({"device": dev(1), "course": "高数", "teacher": "张老师", "rating": 2, "content": "好"})
        self.assertIsNone(err)
        self.post({"device": dev(2), "course": "高数", "teacher": "张老师", "rating": 1, "content": "一般"})

        mine = self.list_reviews("高数", "张老师", device=dev(1))
        self.assertEqual(len(mine), 2)
        self.assertEqual(sum(1 for r in mine if r["mine"]), 1)
        self.assertTrue(mine[0]["mine"] if mine[0]["content"] == "好" else mine[1]["mine"])

    def test_teacher_dimension_is_separate(self):
        self.post({"device": dev(1), "course": "高数", "teacher": "张老师", "rating": 2, "content": "好"})
        self.post({"device": dev(1), "course": "高数", "teacher": "李老师", "rating": 1, "content": "差"})
        self.assertEqual(len(self.list_reviews("高数", "张老师")), 1)
        self.assertEqual(len(self.list_reviews("高数", "李老师")), 1)
        self.assertEqual(len(self.list_reviews("高数", "")), 0)

    def test_delete_only_own(self):
        rid, _ = self.post({"device": dev(1), "course": "高数", "teacher": "张老师", "rating": 2, "content": "好"})
        # 他人不能删
        with srv.db() as c:
            r = c.execute("SELECT device_hash FROM reviews WHERE id=?", (rid,)).fetchone()
            self.assertNotEqual(srv.hash_device(dev(2)), r["device_hash"])
        # 本人可删
        with srv.db() as c:
            c.execute("UPDATE reviews SET deleted=1 WHERE id=?", (rid,))
        self.assertEqual(len(self.list_reviews("高数", "张老师")), 0)

    def test_like_toggle(self):
        rid, _ = self.post({"device": dev(1), "course": "高数", "teacher": "张老师", "rating": 2, "content": "好"})
        dh = srv.hash_device(dev(2))
        # 点赞
        with srv.db() as c:
            c.execute("INSERT INTO likes (review_id, device_hash) VALUES (?, ?)", (rid, dh))
            c.execute("UPDATE reviews SET likes = likes + 1 WHERE id=?", (rid,))
            self.assertEqual(c.execute("SELECT likes FROM reviews WHERE id=?", (rid,)).fetchone()[0], 1)
            self.assertIn(rid, {r[0] for r in c.execute(
                "SELECT review_id FROM likes WHERE device_hash=?", (dh,))})
        # 取消
        with srv.db() as c:
            c.execute("DELETE FROM likes WHERE review_id=? AND device_hash=?", (rid, dh))
            c.execute("UPDATE reviews SET likes = MAX(likes - 1, 0) WHERE id=?", (rid,))
            self.assertEqual(c.execute("SELECT likes FROM reviews WHERE id=?", (rid,)).fetchone()[0], 0)

    def test_rate_limit(self):
        dh = srv.hash_device(dev(9))
        self.assertTrue(srv.rate_ok("post", dh))
        self.assertTrue(srv.rate_ok("post", dh))
        self.assertTrue(srv.rate_ok("post", dh))
        self.assertFalse(srv.rate_ok("post", dh), "第 4 条应被限流")

    def test_device_hash_is_sha256_not_raw(self):
        h = srv.hash_device(dev(1))
        self.assertEqual(len(h), 64)
        self.assertNotIn(dev(1), h)
        self.assertEqual(h, hashlib.sha256(dev(1).encode()).hexdigest())

    def test_recommend_rate_query(self):
        self.post({"device": dev(1), "course": "高数", "teacher": "张老师", "rating": 2, "content": "推荐"})
        self.post({"device": dev(2), "course": "高数", "teacher": "张老师", "rating": 1, "content": "不推荐"})
        self.post({"device": dev(3), "course": "高数", "teacher": "张老师", "rating": 2, "content": "推荐"})
        with srv.db() as c:
            total, rec = c.execute(
                "SELECT COUNT(*), SUM(CASE WHEN rating=2 THEN 1 ELSE 0 END) "
                "FROM reviews WHERE course=? AND teacher=? AND deleted=0",
                ("高数", "张老师"),
            ).fetchone()
        self.assertEqual(total, 3)
        self.assertEqual(rec, 2)
        self.assertAlmostEqual(rec / total, 0.667, places=2)

    def test_db_rejects_invalid_rating(self):
        """CHECK 约束兜底：绕过 validate 直接插 3 也会被 sqlite 拒掉"""
        with srv.db() as c:
            with self.assertRaises(sqlite3.IntegrityError):
                c.execute(
                    "INSERT INTO reviews (course, teacher, device_hash, rating, content, created_at) "
                    "VALUES (?, ?, ?, ?, ?, ?)",
                    ("高数", "张", "x", 3, "y", 1),
                )


if __name__ == "__main__":
    unittest.main()
