"""课表归档接口回归测试。"""
import http.client
import json
import os
import tempfile
import threading
import unittest
from unittest.mock import patch

import archive_server as srv


class ScheduleCapture(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        database = patch.object(srv, "DB_PATH", os.path.join(folder.name, "archive.db"))
        database.start()
        self.addCleanup(database.stop)
        srv.init_db()

    def test_capture_route_requires_token_and_saves_normalized_rows(self):
        fixture = {
            "id": "00000000-0000-0000-0000-000000000002",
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
            for method in ("GET", "POST"):
                conn = http.client.HTTPConnection(*server.server_address, timeout=3)
                try:
                    conn.request(method, "/api/vote")
                    response = conn.getresponse()
                    response.read()
                    self.assertEqual(404, response.status)
                finally:
                    conn.close()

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
