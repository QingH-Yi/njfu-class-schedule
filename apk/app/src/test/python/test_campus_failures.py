"""Exercise status classification at the HTTP/adapter boundaries, without real requests."""
import http.cookiejar
import io
import json
import sys
import unittest
import tempfile
from dataclasses import replace
from pathlib import Path
from urllib.error import HTTPError
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/python"))
from campus_agent import Campus, run
from njfu_mcp.adapters.jwxt import JwxtAdapter, parse_exam_sessions
from njfu_mcp.auth import UiaAuthManager
from njfu_mcp.config import get_paths
from njfu_mcp.errors import AuthExpiredError, NjfuError
from njfu_mcp.http_client import HttpResponse, fetch_url


class CampusFailureTests(unittest.TestCase):
    def assert_kind(self, expected, func, *args, **kwargs):
        with self.assertRaises(NjfuError) as cm:
            func(*args, **kwargs)
        self.assertEqual(expected, cm.exception.kind)

    def test_error_envelopes_never_become_zero_exams(self):
        for response, kind in [
            ({"success":False, "data":[]}, "exam_schema"),
            ({"ok":False, "error":"service unavailable", "rows":[]}, "exam_schema"),
            ({"code":401,"data":[]}, "auth_expired"),
            ({"code":403,"data":[]}, "access_denied"),
            ({"code":"429","data":[]}, "rate_limited"),
            ({"status":503,"data":[]}, "maintenance"),
            ({"code":1,"rows":[]}, "exam_schema"),
            ({"code":0,"count":2,"data":[]}, "exam_schema"),
            ({"code":0,"count":2,"data":[{"kw0401id":"batch1"}]}, "exam_schema"),
        ]:
            with self.subTest(response=response):
                self.assert_kind(kind,parse_exam_sessions,json.dumps(response))
        for response in ([], {"success":True,"data":[]},{"code":0,"rows":[]},{"code":"200","items":[]}):
            self.assertEqual([],parse_exam_sessions(json.dumps(response)))

    def test_http_429_separate_from_maintenance(self):
        req="https://jwxt.njfu.edu.cn/fixture"
        for code, kind in ((429,"rate_limited"),(503,"maintenance")):
            opener=Mock()
            opener.open.side_effect=HTTPError(req,code,"fixture",{},io.BytesIO(b""))
            self.assert_kind(kind,fetch_url,opener,req,throttle_seconds=0)
            self.assertEqual(1,opener.open.call_count)

    def test_missing_service_session_and_explicit_denial_do_not_show_success(self):
        from njfu_mcp.auth import JWXT_SERVICE
        with tempfile.TemporaryDirectory() as tmp:
            auth=UiaAuthManager(replace(get_paths(Path(tmp)),interactive_login_only=True))
            for status,kind in ((400,"jwxt_entry"),(404,"jwxt_entry"),(405,"jwxt_entry"),
                                (403,"access_denied"),(401,"jwxt_session")):
                callback=JWXT_SERVICE+"?ticket=fixture"
                responses=[HttpResponse(200,JWXT_SERVICE,{},b""),HttpResponse(status,callback,{},b"private-fixture")]
                with patch("njfu_mcp.auth.fetch_url",side_effect=responses):
                    self.assert_kind(kind,auth._exchange_service_ticket_locked,auth.load_jar(),JWXT_SERVICE,
                                     system="sso",issued=callback)
        app=Campus.__new__(Campus)
        app.read={"njfu_jw_exams"}
        app.authorized=True
        app.rpc=Mock(return_value={"content":[{"text":json.dumps({"error":{"kind":"jwxt_entry","httpStatus":404,
            "message":"private-fixture"}})}],"isError":True})
        with patch("campus_agent.Campus",return_value=app):
            answer=run("","","","","",json.dumps({"action":"exams","today":"2026-12-23"}))
        self.assertIn("JW-ENTRY",answer)
        self.assertIn("HTTP 404",answer)
        self.assertNotIn("private-fixture",answer)

    def test_explicit_denial_does_not_look_like_expired_login(self):
        adapter=JwxtAdapter(Mock())
        for status,body,kind in [
            (403,b"Forbidden","access_denied"),(401,b"Unauthorized","auth_expired"),
            (403,b"<input type='password'>","auth_expired"),
            (404,b"[]","schema_changed"),
        ]:
            with self.subTest(status=status), patch("njfu_mcp.adapters.base.fetch_url",
                    return_value=HttpResponse(status,"https://jwxt.njfu.edu.cn/fixture",{},body)):
                self.assert_kind(kind,adapter._raw_request,http.cookiejar.CookieJar(),"/fixture")

    def test_only_actual_cas_login_destination_requires_auth(self):
        adapter=JwxtAdapter(Mock())
        public_login="https://uia.njfu.edu.cn/authserver/login"
        ok=HttpResponse(200,"https://jwxt.njfu.edu.cn/fixture?lastPage="+public_login,{},b"<html></html>")
        self.assertFalse(adapter.is_unauthenticated(ok))
        login=HttpResponse(200,public_login+"?service=fixture",{},b"<html></html>")
        self.assertTrue(adapter.is_unauthenticated(login))

    def test_android_reads_can_renew_a_service_session_but_never_submit_passwords(self):
        for scenario in ("no-session","expired-school-session","renewed","still-rejected"):
            with self.subTest(scenario=scenario), tempfile.TemporaryDirectory() as tmp:
                auth=UiaAuthManager(replace(get_paths(Path(tmp)),interactive_login_only=True))
                auth.has_domain_cookie=Mock(return_value=scenario != "no-session")
                auth.find_tgc=Mock(return_value=None if scenario=="no-session" else object())
                expired=AuthExpiredError("test fixture")
                auth._exchange_service_ticket_locked=Mock(side_effect=expired if scenario=="expired-school-session" else None)
                auth._cas_password_login=Mock(side_effect=AssertionError("read submitted credentials"))
                action=Mock(side_effect=[expired, "ok" if scenario=="renewed" else expired])
                kwargs=dict(system="jwxt",service_url="https://jwxt.njfu.edu.cn/fixture",domain_hint="jwxt.njfu.edu.cn",action=action)
                with patch("njfu_mcp.auth.load_credential", side_effect=AssertionError("read fetched credentials")):
                    if scenario=="renewed":
                        self.assertEqual("ok",auth.run_authenticated(**kwargs))
                    elif scenario=="still-rejected":
                        self.assert_kind("jwxt_session",auth.run_authenticated,**kwargs)
                        self.assertEqual(2,action.call_count)
                    else:
                        self.assert_kind("auth_expired",auth.run_authenticated,**kwargs)
                auth._cas_password_login.assert_not_called()
                self.assertLessEqual(auth._exchange_service_ticket_locked.call_count,1)

    def test_android_keeps_session_for_denied_rate_limit_and_network_errors(self):
        app=Campus.__new__(Campus)
        app.read={"njfu_jw_exams"}
        app.authorized=True
        request=json.dumps({"action":"academic","kind":"exams","today":"2026-12-23"})
        for kind, text, reauth in (("access_denied","拒绝",False),("rate_limited","频繁",False),
                                  ("network_error","连接",False),("auth_expired","过期",True)):
            with self.subTest(kind=kind), patch("campus_agent.Campus",return_value=app):
                app.rpc=Mock(return_value={"content":[{"text":json.dumps({"error":{"kind":kind,
                    "message":"private-fixture-content"}})}],"isError":True})
                reply=run("", "", "", "", "", request)
                self.assertIn(text,reply)
                self.assertEqual(reauth,reply.startswith("REAUTH:"))
                self.assertNotIn("private-fixture-content",reply)
