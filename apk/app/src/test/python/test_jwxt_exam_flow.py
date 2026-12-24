"""Drive the actual read-only JWXT HTTP flow against synthetic, account-free responses."""
import http.cookiejar
import json
import sys
import unittest
from pathlib import Path
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/python"))
from njfu_mcp.adapters.jwxt import JwxtAdapter, parse_exam_sessions
from njfu_mcp.http_client import HttpResponse
from njfu_mcp.errors import AuthExpiredError, SchemaChangedError


FORM = """<select name=xnxqid><option value='2028-2029-2' selected>测试学期</option></select>"""
TABLE = """<a href='Logon.do?method=logout'>退出</a><table id='dataList'><tr><th>课程名称</th>
<th>考试时间</th><th>考试地点</th></tr><tr><td>测试课程</td><td>2029-04-12 10:00</td>
<td>测试教室</td></tr></table>"""


class ExamFlow(unittest.TestCase):
    def fetch(self, form=FORM, sessions="[]", table=TABLE, entry=False):
        requests = []
        auth = Mock()
        auth.run_authenticated.side_effect = lambda **kw: kw["action"](http.cookiejar.CookieJar())
        adapter = JwxtAdapter(auth)
        def offline(op, req, **kw):
            url = req.full_url
            path = urlsplit(url).path
            requests.append((path, req.get_method(), parse_qs((req.data or b"").decode()), parse_qs(urlsplit(url).query)))
            if path.endswith("_query"):
                body = form
            elif path.endswith("_ksmc"):
                body = sessions
            elif path.endswith("_list"):
                return HttpResponse(200,url,{"Content-Type":"text/html; charset=GB2312"},table.encode("gbk"))
            else:
                self.fail("Unexpected request to " + path)
            if entry:
                url="https://jwxt.njfu.edu.cn/jsxsd/xsrkxz.htmlx"
            return HttpResponse(200,url,{},body.encode())
        with patch("njfu_mcp.adapters.base.fetch_url",side_effect=offline):
            return adapter.get_exams(semester="2028-2029-2"), requests

    def test_uses_schools_term_wrapped_batches_and_chinese_table(self):
        out, req = self.fetch(sessions=json.dumps({"data":[{"id":"f1","name":"模拟批次"}]}))
        self.assertEqual(["POST","POST"], [r[1] for r in req])
        self.assertEqual(["2028-2029-2"], req[0][3]["xnxqid"])
        self.assertEqual(["f1"], req[1][2]["kw0401id"])
        self.assertEqual("测试课程", out["items"][0]["课程名称"])

    def test_inline_batches_work_without_an_extra_ajax_call(self):
        form = FORM + "<select name='kw0401id'><option value=''>请选择</option><option value='b1'>期末</option></select>"
        out, req=self.fetch(sessions=form)
        self.assertEqual(2,len(req))
        self.assertEqual("期末",out["items"][0]["考试批次"])

    def test_valid_empty_is_distinct_from_error_login_choice_and_maintenance(self):
        out,_=self.fetch()
        self.assertEqual((0,0),(out["sessionCount"],out["count"]))
        for body in ("<html>网页异常</html>",'{"error":"unknown"}','[{"unexpected":1}]'):
            with self.subTest(body=body), self.assertRaises(SchemaChangedError) as cm:
                self.fetch(sessions=body)
            self.assertEqual("exam_schema",cm.exception.kind)
        with self.assertRaises(AuthExpiredError):
            self.fetch(sessions="<html><input type='password'></html>")
        with self.assertRaises(SchemaChangedError) as cm:
            self.fetch(entry=True)
        self.assertEqual("academic_entry",cm.exception.kind)
        with self.assertRaises(SchemaChangedError) as cm:
            self.fetch(sessions="<html>系统功能暂未开放</html>")
        self.assertEqual("exam_closed",cm.exception.kind)

    def test_rejects_unrelated_tables_and_retains_batch_thirteen(self):
        with self.assertRaises(SchemaChangedError):
            self.fetch(sessions='[{"kw0401id":"b1"}]',table="<table id='dataList'><tr><th>目录</th></tr></table>")
        sessions=json.dumps([{"kw0401id":k+1,"ksmc":f"批次{k+1}"} for k in range(13)])
        out,_=self.fetch(sessions=sessions)
        self.assertEqual("批次13",out["items"][-1]["考试批次"])
        self.assertEqual([],parse_exam_sessions('{"rows":[]}'))
