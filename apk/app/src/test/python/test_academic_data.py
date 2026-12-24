"""Academic tab contract with synthetic rows and zero campus, account or model I/O."""
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/python"))
from campus_agent import Campus, Notice, run


class AcademicDataTest(unittest.TestCase):
    def fetch(self, kind, rows):
        campus = Campus.__new__(Campus)
        campus.call = Mock(return_value={"items": rows})
        raw = campus.answer({"action": "academic", "kind": kind, "today": "2026-12-23"})
        return json.loads(raw), campus.call

    def test_course_route_and_weighted_points(self):
        rows = [
            {"课程名称": "模拟课程 A", "学分": 2, "课程绩点": 3, "姓名": "测试用户"},
            {"课程名称": "模拟课程 B", "学分": 1, "绩点": 0},
            {"课程名称": "模拟课程 C", "学分": 4, "成绩": 90},  # no inferred GPA
        ]
        result, call = self.fetch("grades", rows)
        call.assert_called_once_with("njfu_jw_grades", kind="course", displayMode="max")
        self.assertEqual(("2.00", "3"), (result["gpa"], result["credits"]))
        self.assertEqual([r["课程名称"] for r in rows], [r["课程名称"] for r in result["items"]])
        self.assertNotIn("姓名", result["items"][0])
        self.assertEqual("2026-12-23", result["date"])

    def test_level_exams_and_selection_are_separate(self):
        cases = [
            ("level", "njfu_jw_grades", {"kind": "level"}, {"考试项目": "模拟等级"}),
            ("exams", "njfu_jw_exams", {}, {"考试名称": "模拟考试", "考试时间": "2026-12-24"}),
            ("selection", "njfu_jw_selection", {}, {"课程名称": "模拟选课", "选课状态": "成功"}),
        ]
        for kind, action, args, row in cases:
            with self.subTest(kind=kind):
                result, call = self.fetch(kind, [row])
                call.assert_called_once_with(action, **args)
                self.assertEqual([row], result["items"])
                self.assertNotIn("gpa", result)
                if kind == "exams":
                    self.assertEqual("1", result["exams"])

    def test_sms_pending_expired_and_successful_empty_have_distinct_android_results(self):
        # Keep the real request router, MCP error mapping and Android bridge. The only
        # replaced boundary is the reply to an MCP tool call; no jar, login or network.
        campus = Campus.__new__(Campus)
        campus.read = {"njfu_jw_grades"}
        campus.authorized = True
        def response(data, error=False):
            return {"isError": error, "content": [{"text": json.dumps(data)}]}
        campus.rpc = Mock(side_effect=[
            response({"status": "sms_sent"}),
            response({"error": {"kind": "challenge_required"}}, True),
            response({"error": {"kind": "auth_expired"}}, True),
            response({"items": []}),
        ])
        with patch("campus_agent.Campus", return_value=campus):
            def bridge(req):
                return run("", "", "", "", "", json.dumps(req))
            self.assertEqual("sms", bridge({"action": "login"}))
            query = {"action": "academic", "kind": "grades", "today": "2026-12-23"}
            challenge, expired, empty = (bridge(query) for _ in range(3))
        self.assertTrue(challenge.startswith("REAUTH:") and "验证" in challenge)
        self.assertTrue(expired.startswith("REAUTH:") and "过期" in expired)
        self.assertNotEqual(challenge, expired)
        self.assertEqual([], json.loads(empty)["items"])
        self.assertEqual(4, campus.rpc.call_count)
    def test_empty_results_and_unrecognized_columns_are_distinct(self):
        result, _ = self.fetch("grades", [])
        self.assertEqual([], result["items"])
        self.assertEqual("—", result["gpa"])
        with self.assertRaises(Notice):
            self.fetch("grades", [{"未知列": "模拟数据"}])


if __name__ == "__main__":
    unittest.main()
