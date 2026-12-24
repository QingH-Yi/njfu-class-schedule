"""Actual Android Python entry, including the real urllib opener/redirects; only wire I/O is fake."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from email.message import Message
from email.utils import formatdate
import http.cookiejar
import io
import json
from pathlib import Path
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch
from urllib.parse import urlsplit
from urllib.response import addinfourl

MAIN=Path(__file__).resolve().parents[2]/"main"
sys.path.insert(0,str(MAIN/"python"))
from campus_agent import Campus, Notice
from njfu_mcp import jwxt_pacing as pacing
from njfu_mcp import http_client as transport
from njfu_mcp.errors import NjfuError


class PacingTests(unittest.TestCase):
    def setUp(self):
        stack=ExitStack()
        self.addCleanup(stack.close)
        self.now=10.0
        self.calls=[]
        self.reply=lambda req: (200,{},"")
        self.pacer=pacing.AcademicPacer(clock=lambda:self.now, wall=lambda:1700000000,
            wait=lambda cv,seconds:self.advance(seconds))
        stack.enter_context(patch.object(pacing,"PACER",self.pacer))
        stack.enter_context(patch("urllib.request.getproxies",return_value={}))
        stack.enter_context(patch.object(transport,"_throttle_host"))  # independent legacy 0.2s pacing
        stack.enter_context(patch("urllib.request.HTTPSHandler.do_open",new=lambda handler,conn,req,**kw:self.wire(req)))
        root=stack.enter_context(tempfile.TemporaryDirectory())
        skill=MAIN/"assets/skills/njfu-mcp"
        self.app=Campus(root,"synthetic","fixture",(skill/"SKILL.md").read_text("utf-8"),
                        (skill/"references/tools.md").read_text("utf-8"))
        stack.enter_context(patch.object(self.app.server.service.auth,"run_authenticated",
            side_effect=lambda **kw:kw["action"](http.cookiejar.CookieJar())))

    def wire(self,req):
        self.calls.append((self.now,req.get_method(),urlsplit(req.full_url).path))
        code,fields,body=self.reply(req)
        hdr=Message()
        for k,v in fields.items(): hdr[k]=v
        response=addinfourl(io.BytesIO(body.encode()),hdr,req.full_url,code)
        response.msg="test"
        return response

    def advance(self,seconds):
        self.now+=seconds

    def academic(self,kind):
        return self.app.answer({"action":"academic","kind":kind,"today":"2026-12-23"})

    def test_batch_pages_selection_grades_rooms_and_redirect_share_start_spacing(self):
        def result(req):
            path=urlsplit(req.full_url).path
            if path.endswith("xsksap_ksmc"):
                return 200,{},'[{"kw0401id":"a","ksmc":"A"},{"kw0401id":"b","ksmc":"B"}]'
            if path.endswith("xsksap_list"):
                return 302,{"Location":"/jsxsd/fixture_result"},""
            if path.endswith("fixture_result"):
                return 200,{},'<table><tr><th>课程名称</th><th>考试时间</th></tr><tr><td>模拟课程</td><td>2027-02-03</td></tr></table>'
            if path.endswith("loadXsxkjgList"):
                return 200,{},'<table><tr><th>课程名称</th><th>学分</th></tr><tr><td>示例甲</td><td>1</td></tr></table>'
            return 200,{},'<table id="dataList"><tr><th>课程名称</th><th>成绩</th></tr><tr><td>示例乙</td><td>90</td></tr></table>'
        self.reply=result
        self.assertEqual(len(json.loads(self.academic("exams"))["items"]),2)
        self.assertEqual(len(json.loads(self.academic("selection"))["items"]),1)
        self.academic("grades")
        self.app.rpc("tools/call",{"name":"njfu_jw_classrooms","arguments":{"week":1,"campus":"新庄"}})
        self.assertTrue(any("kbxx_classroom" in p for _,_,p in self.calls))
        self.assertEqual(self.calls[0][0],10.)
        self.assertEqual(sum(p.endswith("fixture_result") for _,_,p in self.calls),2)
        self.assertTrue(all(b[0]-a[0]>=10.0 for a,b in zip(self.calls,self.calls[1:])))

    def test_http429_seconds_date_and_default_reject_without_resend(self):
        for header,seconds in (("67",67),(formatdate(1700000000+125,usegmt=True),125),("invalid",30)):
            with self.subTest(header=header):
                self.reply=lambda req:(429,{"Retry-After":header},"private-fixture")
                sent=len(self.calls)
                for kind in ("exams","selection"):
                    with self.assertRaisesRegex(Notice, str(seconds)+" 秒"):
                        self.academic(kind)
                self.assertEqual(len(self.calls),sent+1)
                self.advance(seconds-1)
                with self.assertRaisesRegex(Notice,"1 秒"): self.academic("grades")
                self.assertEqual(len(self.calls),sent+1)
                self.advance(1)

    def test_gateway429_keeps_other_services_and_explicit_auth_immediate(self):
        self.reply=lambda req:(200,{"Retry-After":"80"},'{"status":429,"data":[]}')
        with self.assertRaisesRegex(Notice,"80 秒"):
            self.academic("exams")
        self.reply=lambda req:(200,{},"success")
        op=transport.build_opener()
        with pacing.read_scope(self.now+120):
            transport.fetch_url(op,"https://ehall.njfu.edu.cn/offline-fixture")
        transport.fetch_url(op,"https://uia.njfu.edu.cn/offline-fixture")
        transport.fetch_url(op,"https://jwxt.njfu.edu.cn/auth-callback-fixture",system="jwxt")
        self.assertEqual([x[0] for x in self.calls],[10.]*4)
        with self.assertRaisesRegex(Notice,"80 秒"): self.academic("selection")
        self.assertEqual(len(self.calls),4)

    def test_maintenance_retry_after_and_configuration_bounds(self):
        for value,expected in (("0",10.0),("2.5",10.0),("NaN",10.0),("12.5",12.5),("999",30.0)):
            with patch.dict("os.environ", {"NJFU_JWXT_READ_INTERVAL_SECONDS":value}):
                self.assertEqual(pacing.configured_interval(),expected)
        self.reply=lambda req:(503,{"Retry-After":"600"},"private-fixture")
        for kind in ("exams","grades"):
            with self.assertRaisesRegex(Notice,"教务暂不可用.*600 秒"):
                self.academic(kind)
        self.assertEqual(len(self.calls),1)

    def test_query_budget_returns_only_explicit_partial_rows(self):
        def slow(req):
            self.advance(pacing.QUERY_BUDGET/2)
            if urlsplit(req.full_url).path.endswith("xsksap_ksmc"):
                return 200,{},'[{"kw0401id":"a"},{"kw0401id":"b"}]'
            return 200,{},'<table><tr><th>课程名称</th><th>考试时间</th></tr><tr><td>示例</td><td>2027-02-03</td></tr></table>'
        self.reply=slow
        report=json.loads(self.academic("exams"))
        self.assertEqual(report["missingBatches"],1)
        self.assertEqual(report["exams"],"—")
        self.assertEqual(len(report["items"]),1)
        self.assertEqual(len(self.calls),2)
        def slow_empty(req):
            self.advance(pacing.QUERY_BUDGET/2)
            if urlsplit(req.full_url).path.endswith("xsksap_ksmc"):
                return 200,{},'[{"kw0401id":"c"},{"kw0401id":"d"}]'
            return 200,{},'<table><tr><th>课程名称</th><th>考试时间</th></tr><tr><td colspan=2>暂无数据</td></tr></table>'
        self.reply=slow_empty
        with self.assertRaisesRegex(Notice,"未更新"): self.academic("exams")

    def test_normal_sixty_batches_fit_budget_and_extra_batches_are_explicit_partial(self):
        for total in (60,63):
            start=len(self.calls)
            def many(req):
                if urlsplit(req.full_url).path.endswith("xsksap_ksmc"):
                    return 200,{},json.dumps([{"kw0401id":str(i),"ksmc":"批次"+str(i)} for i in range(total)])
                return 200,{},'<table><tr><th>课程名称</th><th>考试时间</th></tr><tr><td>示例</td><td>2027-02-03</td></tr></table>'
            self.reply=many
            report=json.loads(self.academic("exams"))
            current=self.calls[start:]
            self.assertEqual(len(current),61)
            self.assertEqual(current[-1][0]-current[0][0],600)
            self.assertEqual(len(report["items"]),60)
            self.assertEqual(report.get("missingBatches",0),total-60)
            self.assertEqual(report["exams"],"60" if total==60 else "—")

    def test_auth_pause_stops_old_batch_even_after_resuming_and_never_publishes_partial(self):
        def result(req):
            if urlsplit(req.full_url).path.endswith("xsksap_ksmc"):
                return 200,{},'[{"kw0401id":"a"},{"kw0401id":"b"}]'
            return 200,{},'<table><tr><th>课程名称</th><th>考试时间</th></tr><tr><td>示例</td><td>2027-02-03</td></tr></table>'
        self.reply=result
        def wait(cv,seconds):
            if len(self.calls)==2:
                pacing.pause_for_auth()
                pacing.resume_after_auth()
            else:
                self.advance(seconds)
        self.pacer.wait=wait
        with self.assertRaisesRegex(Notice,"已停止此前教务查询") as caught:
            self.academic("exams")
        self.assertNotIn("REAUTH",str(caught.exception))
        self.assertEqual(len(self.calls),2)
        self.pacer.wait=lambda cv,seconds:self.advance(seconds)
        self.reply=lambda req:(200,{},'<table><tr><th>课程名称</th><th>学分</th></tr><tr><td>新查询</td><td>1</td></tr></table>')
        self.assertEqual(json.loads(self.academic("selection"))["items"][0]["课程名称"],"新查询")
        self.assertEqual(self.calls[-1][0]-self.calls[-2][0],10.)

    def test_nested_pause_wakes_waiters_and_discards_inflight_result(self):
        ready,waiting,release=threading.Event(),threading.Event(),threading.Event()
        gate=pacing.AcademicPacer(clock=lambda:self.now,wait=lambda cv,seconds:(waiting.set(),cv.wait(seconds)))
        def original():
            ready.set()
            self.assertTrue(release.wait(4))
            # A real in-flight response can still supply a server cooldown.
            raise gate.cool("45")
        def send(work):
            try:
                gate.send(self.now+100,work)
                return "ok"
            except NjfuError as exc:
                return exc.kind
        with ThreadPoolExecutor(max_workers=2) as pool:
            active=pool.submit(send,original)
            try:
                self.assertTrue(ready.wait(3))
                queued=pool.submit(send,lambda:self.fail("paused request must not hit network"))
                self.assertTrue(waiting.wait(3))
                gate.pause_for_auth(); gate.pause_for_auth()
                self.assertEqual(queued.result(2),"academic_cancelled")
                self.assertFalse(active.done())
                self.assertEqual(send(lambda:None),"academic_cancelled")
                gate.resume_after_auth()
                self.assertEqual(send(lambda:None),"academic_cancelled")
            finally:
                release.set()
            self.assertEqual(active.result(3),"academic_cancelled")
            gate.resume_after_auth()
        self.assertEqual(send(lambda:None),"rate_limited")
        self.advance(45)
        self.assertEqual(send(lambda:None),"ok")

    def test_auth_pause_rejects_new_queries_but_not_explicit_auth_requests(self):
        pacing.pause_for_auth()
        try:
            with self.assertRaisesRegex(Notice,"已停止此前教务查询"):
                self.academic("exams")
            self.reply=lambda req:(200,{},"explicit auth fixture")
            self.assertEqual(transport.fetch_url(transport.build_opener(),
                "https://uia.njfu.edu.cn/fixture").text,"explicit auth fixture")
            self.assertEqual(len(self.calls),1)
        finally:
            pacing.resume_after_auth()

    def test_bounded_fifo_and_inflight_429_supersedes_waiters(self):
        for limited in (False,True):
            order=[]
            waiting=[threading.Event() for _ in range(7)]
            first,release=threading.Event(),threading.Event()
            label=threading.local()
            def wait(cv,seconds):
                waiting[label.i].set()
                cv.wait(seconds)
            gate=pacing.AcademicPacer(clock=lambda:self.now,wait=wait)
            def job(i):
                label.i=i
                def send():
                    order.append(i)
                    if i==0:
                        first.set()
                        if not release.wait(4): raise AssertionError("test gate was not released")
                        if limited: raise gate.cool("90")
                    self.advance(10)
                try:
                    gate.send(self.now+120,send)
                    return "ok"
                except NjfuError as exc:
                    return exc.kind
            with ThreadPoolExecutor(max_workers=7) as pool:
                futures=[pool.submit(job,0)]
                try:
                    self.assertTrue(first.wait(3))
                    for i in range(1,7):
                        futures.append(pool.submit(job,i))
                        self.assertTrue(waiting[i].wait(3))
                    with self.assertRaises(NjfuError) as full:
                        gate.send(self.now+120,lambda:self.fail("queue was not bounded"))
                    self.assertEqual(full.exception.kind,"academic_busy")
                finally:
                    release.set()
                self.assertEqual([f.result(4) for f in futures],["rate_limited" if limited else "ok"]*7)
                self.assertEqual(order,[0] if limited else list(range(7)))
