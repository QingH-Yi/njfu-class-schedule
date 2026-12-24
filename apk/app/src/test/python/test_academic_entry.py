"""Same action/kind as the Android tabs, through bundled Skill -> JSON-RPC -> JWXT.
Public anonymous GETs returned the JS contract below. Result tables are synthetic, not student records.
"""
import http.cookiejar
import json
from pathlib import Path
import sys
import tempfile
import unittest
from urllib.parse import parse_qs, quote, urlsplit
from unittest.mock import patch

MAIN=Path(__file__).resolve().parents[2]/"main"
sys.path.insert(0,str(MAIN/"python"))
from campus_agent import Campus, Reconnect, run
from njfu_mcp.http_client import HttpResponse
from njfu_mcp.adapters.jwxt import JwxtAdapter
from njfu_mcp.auth import _restore_jar_cookies, _copy_trusted_cookies


class AcademicEntry(unittest.TestCase):
    def setUp(self):
        temp=tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        skill=MAIN/"assets/skills/njfu-mcp"
        self.app=Campus(temp.name,"synthetic","fixture",(skill/"SKILL.md").read_text("utf-8"),
                        (skill/"references/tools.md").read_text("utf-8"))
        self.inst=self.app.server.service.auth
        self.root=temp.name
        self.skill=skill

    def test_fresh_login_discards_stale_jwxt_and_survives_new_mcp_instance(self):
        auth = self.inst
        jar = auth.load_jar()
        old = dict(name="bzb_jsxsd",value="old",domain="jwxt.njfu.edu.cn",path="/jsxsd",secure=True)
        _restore_jar_cookies([old,{**old,"name":"TGC","domain":"uia.njfu.edu.cn","path":"/"}],jar)
        auth.save_jar(jar)
        def password(user,pwd,digest,jar,service):
            fresh=http.cookiejar.MozillaCookieJar()
            _copy_trusted_cookies(jar,fresh)
            _restore_jar_cookies([{**old,"name":"TGC","domain":"uia.njfu.edu.cn","path":"/authserver","value":"fresh"}],fresh)
            return fresh,None,"",HttpResponse(302,"",{},b"")
        stages=[]
        def exchange(op,url,**kwargs):
            stages.append(kwargs["system"])
            if kwargs["system"]=="uia":
                return HttpResponse(302,url,{"location":"https://jwxt.njfu.edu.cn/?ticket=fixture"},b"")
            if kwargs["system"]=="sso":
                _restore_jar_cookies([{**old,"path":"/","value":"new"}],op)
                return HttpResponse(404,url,{},b"no landing page")
            if url.endswith("xsMainV.jsp"):
                _restore_jar_cookies([{**old,"value":"portal"}],op)
            return HttpResponse(200,url,{},b"")
        with patch.object(auth,"_submit_password_step",side_effect=password),patch.object(auth,"_opener_factory",side_effect=lambda jar,**kw:jar),patch("njfu_mcp.auth.fetch_url",side_effect=exchange):
            self.assertEqual("ok",self.app.answer({"action":"login"}))
        self.assertNotIn("old",[c.value for c in auth.load_jar()])
        self.assertNotIn("portal",[c.value for c in auth.load_jar()])
        self.assertIn("new",[c.value for c in auth.load_jar()])
        self.assertEqual(stages.count("uia"),1)
        seen=[]
        def school(jar,req,**kw):
            path=urlsplit(req.full_url).path
            seen.append(path)
            if path.endswith("xsksap_ksmc"):
                _restore_jar_cookies([{**old,"value":"rotated"}],jar)
                body='[{"kw0401id":"b","ksmc":"期末"}]'
            elif path.endswith("xsksap_list"):
                body="<table><tr><th>课程名称</th><th>考试时间</th></tr><tr><td>课程甲</td><td>2027-01-01</td></tr></table>"
            else:
                self.assertIn("rotated",[c.value for c in jar])
                body="<table id='dataList'><tr><th>课程名称</th><th>成绩</th></tr><tr><td>课程乙</td><td>88</td></tr></table>"
            return HttpResponse(200,req.full_url,{},body.encode())
        def query(action):
            return run(self.root,"synthetic","",(self.skill/"SKILL.md").read_text("utf-8"),
                       (self.skill/"references/tools.md").read_text("utf-8"),json.dumps({"action":action,"today":"2026-12-23"}))
        with patch("njfu_mcp.adapters.base.build_opener",side_effect=lambda jar,**kw:jar),patch("njfu_mcp.adapters.base.fetch_url",side_effect=school),patch("njfu_mcp.auth.fetch_url",side_effect=AssertionError("unexpected login")):
            self.assertIn("课程甲",query("exams"))
            self.assertIn("课程乙",query("grades"))
        self.assertEqual(len(seen),3)

    def test_login_warning_in_script_is_not_a_login_page(self):
        url="https://jwxt.njfu.edu.cn/jsxsd/xsks/xsksap_list"
        def expired(body):
            return JwxtAdapter(None).is_unauthenticated(HttpResponse(200,url,{},body.encode()))
        self.assertFalse(expired("<script>function timeout(){alert('请重新登录')}</script><table id=dataList></table>"))
        self.assertFalse(expired("<p>遇到问题请重新登录</p><select name=kw0401id></select>"))
        self.assertTrue(expired("<script>alert('请重新登录')</script>"))
        self.assertTrue(expired("<html><input type=password></html>"))
        self.assertTrue(expired("<html>用户没有登录</html>"))

    def test_one_time_ticket_does_not_require_another_cas_login(self):
        auth = self.inst
        redirect = "http://jwxt.njfu.edu.cn/?ticket=fixture"
        def password(*args):
            return http.cookiejar.MozillaCookieJar(),None,"",HttpResponse(302,"",{"location":redirect},b"")
        requests=[]
        def school(jar,url,**kw):
            requests.append(url)
            if url==redirect:
                _restore_jar_cookies([dict(name="bzb_jsxsd",value="fresh",domain="jwxt.njfu.edu.cn",path="/jsxsd")],jar)
            return HttpResponse(200,url,{},b"")
        with patch.object(auth,"_submit_password_step",side_effect=password),patch.object(auth,"_opener_factory",side_effect=lambda jar,**kw:jar),patch("njfu_mcp.auth.fetch_url",side_effect=school):
            self.assertEqual("ok",self.app.answer({"action":"login"}))
        self.assertEqual(requests,["https://jwxt.njfu.edu.cn/",redirect])
        self.assertTrue(auth.has_domain_cookie(auth.load_jar(),"jwxt.njfu.edu.cn"))

    @staticmethod
    def guest(path):
        # The school's public wrapper spells 'languge' this way. No cookies, ticket or student values.
        return "<script languge='javascript'>window.location.href='https://uia.njfu.edu.cn/authserver/login?service=" + quote("http://jwxt.njfu.edu.cn"+path,safe="") + "';</script>"

    def test_cas_script_is_reauth_at_both_real_client_entries(self):
        for kind,part,code in (("exams","xsks/xsksap_ksmc","E1"),("selection","xkgl/loadXsxkjgList","S1")):
            expected="/jsxsd/"+part
            def run(**kw):
                self.assertEqual("http://jwxt.njfu.edu.cn/",kw["service_url"])
                return kw["action"](http.cookiejar.CookieJar())
            def guest(op,req,**kw):
                path=urlsplit(req.full_url).path
                self.assertEqual(path,expected)
                return HttpResponse(200,req.full_url,{},self.guest(path).encode())
            with self.subTest(kind=kind), patch.object(self.inst,"run_authenticated",side_effect=run), patch("njfu_mcp.adapters.base.fetch_url",side_effect=guest):
                with self.assertRaisesRegex(Reconnect,code):
                    self.app.answer({"action":"academic","kind":kind,"today":"2026-12-23"})
        url="https://jwxt.njfu.edu.cn/jsxsd/xkgl/xsxkjgcx"
        body="<html><a href='https://uia.njfu.edu.cn/authserver/login'>统一认证</a><table></table></html>"
        self.assertFalse(JwxtAdapter(None).is_unauthenticated(HttpResponse(200,url,{},body.encode())))

    def test_upstream_rpc_paths_without_form_get_or_deep_link_cas(self):
        sem="2027-2028-1"
        for kind,requests in [
            ("exams", [("xsksap_ksmc","xsksap_query"),("xsksap_list","xsksap_query")]),
            ("selection",[("loadXsxkjgList","xsxkjgcx")])]:
            seen=[]
            def authenticated(**kw):
                self.assertEqual("http://jwxt.njfu.edu.cn/",kw["service_url"])
                return kw["action"](http.cookiejar.CookieJar())
            def read(op, req, **kw):
                url=urlsplit(req.full_url)
                name,ref=requests[len(seen)]
                self.assertEqual("POST",req.get_method())
                self.assertTrue(url.path.endswith("/"+name))
                self.assertTrue(req.get_header("Referer").endswith("/"+ref))
                seen.append(name)
                if name=="xsksap_ksmc":
                    self.assertEqual(parse_qs(url.query),{"xnxqid":[sem]})
                    body='[{"kw0401id":"batch","ksmc":"期末"}]'
                else:
                    self.assertEqual(parse_qs(req.data.decode())["xnxqid"],[sem])
                    col="考试时间" if kind=="exams" else "学分"
                    body=f"<table id=dataList><tr><th>课程名称</th><th>{col}</th></tr><tr><td>模拟课程</td><td>1</td></tr></table>"
                return HttpResponse(200,req.full_url,{},body.encode())
            with patch.object(self.inst,"run_authenticated",side_effect=authenticated), patch("njfu_mcp.adapters.base.fetch_url",side_effect=read):
                answer=json.loads(self.app.answer({"action":"academic","kind":kind,"semester":sem,"today":"2026-12-23"}))
                self.assertEqual(len(seen),len(requests))
                self.assertEqual("模拟课程",answer["items"][0]["课程名称"])
                self.assertEqual(sem,answer["semester"])

    def app_result(self, kind, replies, **options):
        """Same Python bridge as Chaquopy, with no real account, keychain or network."""
        seen = []
        # Synthetic cases choose their semester explicitly unless testing calendar inference.
        if "semester" not in options and replies[0][2].get("xnxqid"):
            options["semester"]=replies[0][2]["xnxqid"]
        def transport(op, req, **kw):
            u = urlsplit(req.full_url)
            self.assertEqual(u.hostname, "jwxt.njfu.edu.cn")
            method, suffix, expected, response = replies[len(seen)]
            self.assertTrue(u.path.endswith(suffix),u.path)
            self.assertEqual(req.get_method(),method)
            actual = parse_qs((req.data or b"").decode() if method=="POST" else u.query,keep_blank_values=True)
            self.assertEqual(actual,{k:[v] for k,v in expected.items()})
            seen.append(suffix)
            return HttpResponse(200,req.full_url,{},response.encode("utf-8"))
        with patch.object(self.inst,"run_authenticated",side_effect=lambda **kw:kw["action"](http.cookiejar.CookieJar())), patch("njfu_mcp.adapters.base.fetch_url",side_effect=transport), patch("campus_agent.Campus", return_value=self.app):
            answer = run("","synthetic","","","",json.dumps({"action":"academic","kind":kind,"today":"2026-12-23",**options}))
        self.assertEqual(len(seen),len(replies))
        return answer

    def test_explicit_term_changes_query_and_skips_previous_batch(self):
        sem="2026-2027-2"
        form="<select name=xnxqid><option selected value=2026-2027-1>秋</option></select>"
        form+="<select name=kw0401id><option value=old>旧批次</option></select>"
        report=json.loads(self.app_result("exams",[
            ("POST","xsksap_ksmc",{},'[{"KW0401ID":"new","KSMC":"期末"}]'),
            ("POST","xsksap_list",{"xnxqid":sem,"kw0401id":"new","xqlb":""},
             '{"code":0,"count":1,"data":[{"KC_MC":"测试甲","KSSJ":"2027-06-09","KSDD":"测试楼"}]}')],semester=sem))
        self.assertEqual(report["semester"],sem)
        self.assertEqual(report["items"][0]["考试地点"],"测试楼")
        report=json.loads(self.app_result("selection",[
            ("POST","loadXsxkjgList",{"xnxqid":sem},
             '{"code":200,"total":1,"rows":[{"KCMC":"测试乙","SKJS":"教师甲","XM":"不公开","XF":2}]}')],semester=sem))
        self.assertEqual(report["items"],[{"课程名称":"测试乙","教师":"教师甲","学分":"2"}])

    def test_partial_exam_batch_visible_but_never_reports_total(self):
        sem="2026-2027-1"
        form="<select name=xnxqid><option selected value="+sem+">秋</option></select>"
        form+="<select name=kw0401id><option value=a>补考</option><option value=b>期末</option></select>"
        report=json.loads(self.app_result("exams",[
            ("POST","xsksap_ksmc",{},form),
            ("POST","xsksap_list",{"xnxqid":sem,"kw0401id":"a","xqlb":""},"<table></table>"),
            ("POST","xsksap_list",{"xnxqid":sem,"kw0401id":"b","xqlb":""},
             "<table><tr><th>课程名称</th><th>考试时间</th></tr><tr><td>示例</td><td>2026-12-27</td></tr></table>")]))
        self.assertEqual(report["items"][0]["课程名称"],"示例")
        self.assertEqual(report["missingBatches"],1)
        self.assertEqual(report["exams"],"—")

    def test_merged_headings_and_course_rows(self):
        sem="2026-2027-1"
        form="<select name=xnxqid><option selected value="+sem+">秋</option></select>"
        table="""<table><tr><th rowspan=2>课程名称</th><th colspan=2>上课安排</th><th rowspan=2>选课状态</th></tr>
          <tr><th>上课时间</th><th>上课地点</th></tr>
          <tr><td rowspan=2>示例甲</td><td>周一</td><td>一号楼</td><td rowspan=2>通过</td></tr>
          <tr><td>周三</td><td>二号楼</td></tr></table>"""
        report=json.loads(self.app_result("selection",[
            ("POST","loadXsxkjgList",{"xnxqid":sem},table)]))
        self.assertEqual([r["上课地点"] for r in report["items"]],["一号楼","二号楼"])
        self.assertEqual(report["items"][1]["选课状态"],"通过")

    def test_legacy_empty_batch_followed_by_personal_exam_and_selection_variants(self):
        sem="2026-2027-1"
        form="<select name=xnxqid><option selected value="+sem+">秋</option></select>"
        batches="<select name=kw0401id><option value=a>期中</option><option value=b>期末</option></select>"
        header="<table id=dataList><tr><th>校区</th><th>考试校区</th><th>考试场次</th><th>课程编号</th><th>课程名称</th><th>授课教师</th><th>考试时间</th><th>考场</th></tr>"
        present=header+"<tr><td>甲</td><td>甲</td><td>001</td><td>002</td><td>示例</td><td>教师甲</td><td>2027-01-07 14:00~16:00</td><td>测试楼</td></tr></table>"
        for empty,missing in [("",1),("<tr><td colspan=8>未查询到相关数据！</td></tr>",0)]:
            report=json.loads(self.app_result("exams",[
                ("POST","xsksap_ksmc",{},form+batches),
                ("POST","xsksap_list",{"xnxqid":sem,"kw0401id":"a","xqlb":""},header+empty+"</table>"),
                ("POST","xsksap_list",{"xnxqid":sem,"kw0401id":"b","xqlb":""},present)]))
            self.assertEqual(report.get("missingBatches",0),missing)
            self.assertEqual(report["items"][0]["考场"],"测试楼")
            self.assertEqual(report["exams"],"—" if missing else "1")
        header="<table id=dataList><tr><th>课程名称（课程编号）</th><th>学分</th><th>选课结果</th><th>操作</th></tr>"
        def read(body):
            return self.app_result("selection",[("POST","loadXsxkjgList",{"xnxqid":sem},header+body+"</table>")])
        self.assertIn("S2-H",read(""))
        self.assertEqual(json.loads(read("<tr><td>示例</td><td>1</td><td>待审核</td></tr>"))["items"][0]["选课状态"],"待审核")

    def test_e3_batch_result_is_json_not_html(self):
        sem = "2027-2028-1"
        term = "<select name=xnxqid><option selected value="+sem+">学期</option></select>"
        # Keep the school-selected batch. Never re-send credentials or guess a second endpoint.
        answer=json.loads(self.app_result("exams",[
            ("POST","xsksap_ksmc",{},term+"<select name=kw0401id><option value=b>考试批次</option></select>"),
            ("POST","xsksap_list",{"xnxqid":sem,"kw0401id":"b","xqlb":""},
             json.dumps({"code":0,"count":1,"data":[{"kskcmc":"模拟课程","kssj":"2027-12-13 10:00","js_mc":"模拟教室","xm":"private-fixture"}]}))]))
        self.assertEqual(answer["exams"],"1")
        self.assertEqual(answer["items"][0],{"课程名称":"模拟课程","考试时间":"2027-12-13 10:00","考场":"模拟教室","考试批次":"考试批次"})

    def test_declared_exam_whole_term_uses_paged_get_and_distinguishes_empty(self):
        sem="2028-2029-2"
        term="<select name=xnxqid><option selected value="+sem+">学期</option></select><table data-url='xsksap_list'></table>"
        req=[("POST","xsksap_ksmc",{},term),("GET","xsksap_list",{"xnxqid":sem,"xqlb":"","pageNum":"1","pageSize":"100"},'{"code":0,"count":0,"data":[]}')]
        report=json.loads(self.app_result("exams",req))
        self.assertEqual(report["items"],[]); self.assertNotIn("批次",report["emptyReason"])
        for body,code in [('{"code":0,"count":1,"data":[]}',"E3-P"),('{"code":0,"count":1,"data":[{"unrecognized":"private-fixture"}]}',"E3-J")]:
            with self.subTest(code=code):
                failed=self.app_result("exams",req[:1]+[(*req[1][:3],body)])
                self.assertIn(code,failed); self.assertNotIn("private-fixture",failed)

    def test_selection_shell_is_read_only_and_log_is_not_registration(self):
        sem="2028-2029-2"
        form="<select name=xnxqid><option value="+sem+">学期</option></select>"
        args={"lx":"xkrz","type":"list","xnxqid":sem,"pageNum":"1","pageSize":"100"}
        shell='<table data-url="loadXsxkjgList?lx=xkrz&amp;type=list"></table>'
        report=json.loads(self.app_result("selection",[
            ("POST","loadXsxkjgList",{"xnxqid":sem},shell),
            ("GET","loadXsxkjgList",args,json.dumps({"code":0,"count":2,"data":[{"kc_mc":"示例甲","shzt":"待审核"}]})),
            ("GET","loadXsxkjgList",{**args,"pageNum":"2"},json.dumps({"code":0,"count":2,"data":[{"kc_mc":"示例乙","shzt":"未通过"}]}))]))
        self.assertTrue(report["selectionLog"])
        self.assertEqual([r["选课状态"] for r in report["items"]],["待审核","未通过"])

    def test_lay_data_on_selection_shell_uses_only_fixed_school_route(self):
        sem = "2026-2027-2"
        form = "<select name=xnxqid><option value="+sem+">春</option></select>"
        shell = """<table lay-data="{url:'/jsxsd/xkgl/loadXsxkjgList?type=list',page:true}"></table>"""
        report=json.loads(self.app_result("selection",[
            ("POST","loadXsxkjgList",{"xnxqid":sem},shell),
            ("GET","loadXsxkjgList",{"xnxqid":sem,"type":"list","pageNum":"1","pageSize":"100"},
                '{"code":0,"data":[{"kcmc":"测试课","xkzt":"待确认"}],"count":1}')]))
        self.assertEqual(report["items"],[{"课程名称":"测试课","选课状态":"待确认"}])

    def test_legacy_selection_title_and_tfoot_do_not_generate_empty_objects(self):
        sem="2028-2029-2"
        form="<select name=xnxqid><option value="+sem+">学期</option></select>"
        html="<table><thead><tr><th>序号</th><th>课程</th><th>学分</th></tr></thead><tbody><tr><td>1</td><td>模拟课程</td><td></td></tr></tbody><tfoot><tr><td colspan=3>汇总</td></tr></tfoot></table>"
        response=json.loads(self.app_result("selection",[("POST","loadXsxkjgList",{"xnxqid":sem},html)]))
        self.assertEqual(response["items"],[{"课程名称":"模拟课程"}])

    def test_selection_skips_serial_only_blank_row_but_rejects_malformed_course_row(self):
        sem="2026-2027-1"
        header=("<table><tr><th>序号</th><th>课程名称</th><th>课程编号</th><th>上课教师</th>"
                "<th>总学时</th><th>学分</th><th>课程属性</th><th>课程性质</th></tr>")
        rows=("<tr><td>13</td><td>模拟甲</td><td>0001</td><td>教师甲</td><td>16</td><td>1</td><td>必修</td><td>公共</td></tr>"
              "<tr><td>14</td><td></td><td></td><td></td><td></td><td></td><td></td><td></td></tr>"
              "<tr><td>15</td><td>模拟乙</td><td>0002</td><td>教师乙</td><td>32</td><td>2</td><td>选修</td><td>专业</td></tr>")
        answer=json.loads(self.app_result("selection",[
            ("POST","loadXsxkjgList",{"xnxqid":sem},header+rows+"</table>")]))
        self.assertEqual([item["课程名称"] for item in answer["items"]],["模拟甲","模拟乙"])
        malformed=(header+"<tr><td>15</td><td></td><td>0002</td><td>教师乙</td><td>32</td>"
                   "<td>2</td><td>选修</td><td>专业</td></tr></table>")
        self.assertIn("S2-R",self.app_result("selection",[
            ("POST","loadXsxkjgList",{"xnxqid":sem},malformed)]))

    def test_selection_table_render_and_post_use_only_declared_list_parameters(self):
        sem="2026-2027-2"
        form="<select name=xnxqid><option value="+sem+">春</option></select>"
        for method in ("GET","POST"):
            shell="""<table id="selection"></table><script>
                layui.table.render({elem:'#selection',url:'/jsxsd/xkgl/loadXsxkjgList?lx=xkjg&type=list',method:'%s'});
                </script>""" % method
            answer=self.app_result("selection",[
                ("POST","loadXsxkjgList",{"xnxqid":sem},shell),
                (method,"loadXsxkjgList",{"xnxqid":sem,"lx":"xkjg","type":"list","pageNum":"1","pageSize":"100"},
                 '{"code":0,"count":1,"data":[{"kcmc":"模拟课程","xkzt":"通过"}]}')])
            self.assertEqual(json.loads(answer)["items"],[{"课程名称":"模拟课程","选课状态":"通过"}])
            self.assertNotIn("selectionLog",answer)

    def test_selection_form_supplies_header_for_row_fragment_only(self):
        sem="2026-2027-2"
        form="<select name=xnxqid><option value="+sem+">春</option></select>"
        header="<table id=dataList><thead><tr><th>序号</th><th>课程号/课程名称</th><th>学分</th><th>选课状态</th></tr></thead></table>"
        def fetch(page,body):
            replies=[("POST","loadXsxkjgList",{"xnxqid":sem},body)]
            if body.startswith(("<tr","<tbody")):
                replies.append(("GET","xsxkjgcx",{},form+page))
            return self.app_result("selection",replies)
        fragment="<tbody><tr><td>1</td><td>[A]模拟甲</td><td>3</td><td>已选</td></tr></tbody>"
        answer=fetch(header,fragment)
        self.assertEqual(json.loads(answer)["items"],[{"课程名称":"[A]模拟甲","学分":"3","选课状态":"已选"}])
        self.assertIn("S2",fetch(header+header,fragment))
        self.assertIn("S2",fetch(header,"<html><div>查询失败</div></html>"))
        self.assertIn("S2",fetch(header,"<tr><td>1</td><td>未知课程</td></tr>"))

    def test_selection_declared_frame_honors_term_without_forwarding_hidden_inputs(self):
        form="""<input type=hidden name=xnxqid value=2027-2028-1><input type=hidden name=student value=private-fixture>
            <iframe src='/jsxsd/xkgl/loadXsxkjgList?lx=xkjg&amp;xnxqid=2027-2028-1'></iframe>"""
        body="<table><tr><th>课程名称</th><th>学分</th></tr><tr><td>甲</td><td>1</td></tr></table>"
        for explicit in ("","2027-2028-2"):
            term=explicit or "2027-2028-1"
            answer=self.app_result("selection",[("POST","loadXsxkjgList",{"xnxqid":explicit or JwxtAdapter._infer_current_semester()},form),
                ("GET","loadXsxkjgList",{"lx":"xkjg","xnxqid":term},body)],semester=explicit)
            self.assertEqual(json.loads(answer)["semester"],term)
            self.assertNotIn("private-fixture",answer)

    def test_selection_table_with_summary_and_annotated_columns(self):
        sem="2026-2027-2"
        form="<select name=xnxqid><option value="+sem+">春</option></select>"
        table="""<table><tr><th>课程名称[课程号]</th><th>授课老师</th><th>学分</th><th>选课结果</th></tr>
          <tr><td>模拟甲</td><td>教师甲</td><td>1</td><td>已选</td></tr>
          <tr><td colspan=4>合计：1 门，1 学分</td></tr></table>"""
        def read(body):
            return self.app_result("selection",[("POST","loadXsxkjgList",{"xnxqid":sem},body)])
        self.assertEqual(json.loads(read(table))["items"],[{"课程名称":"模拟甲","授课教师":"教师甲","学分":"1","选课状态":"已选"}])
        self.assertIn("S2",read(table.replace("合计：1 门，1 学分","合计：3 门，3 学分")))
        self.assertIn("S2",read(table.replace("合计：1 门，1 学分","出现异常")))
        self.assertTrue(json.loads(read("<title>学生选课日志</title>"+table))["selectionLog"])

    def test_selection_unrecognized_html_is_diagnostic_without_private_content(self):
        sem="2026-2027-2"
        form="<select name=xnxqid><option value="+sem+">春</option></select>"
        for body,code in [
            ("<div>private-fixture</div>","S2-N"),
            ("<table><tr><th>private-fixture</th></tr></table>","S2-C"),
            ("<table><tr><th>课程名称</th><th>学分</th></tr><tr><td>private-fixture</td></tr></table>","S2-R"),
            ("<iframe src='https://invalid.example/private-fixture'></iframe>","S2-D"),
            ("<p>系统功能暂未开放</p>","未开放")]:
            answer=self.app_result("selection",[("POST","loadXsxkjgList",{"xnxqid":sem},body)])
            self.assertIn(code,answer)
            self.assertNotIn("private-fixture",answer)

    def test_result_shell_school_term_wins_over_calendar_guess(self):
        guessed, selected="2026-2027-1","2028-2029-2"
        shell="<select name=xnxqid><option selected value="+selected+">学期</option></select><table data-url='loadXsxkjgList?type=list'></table>"
        with patch.object(JwxtAdapter,"_infer_current_semester",return_value=guessed):
            report=json.loads(self.app_result("selection",[
                ("POST","loadXsxkjgList",{"xnxqid":guessed},shell),
                ("GET","loadXsxkjgList",{"xnxqid":selected,"pageNum":"1","pageSize":"100","type":"list"},
                 '{"code":0,"count":0,"data":[]}')],semester=""))
        self.assertEqual(report["semester"],selected)
        self.assertNotIn("selectionLog",report)

    def test_empty_html_requires_result_evidence_and_does_not_hide_later_rows(self):
        sem="2028-2029-2"
        form="<select name=xnxqid><option value="+sem+">学期</option></select>"
        header="<tr><th>课程名称</th><th>学分</th></tr>"
        blank="<table>"+header+"</table>"
        zero="<tr><td colspan=2>暂无数据</td></tr>"
        shell="<table data-url='unrecognized-read-template'>"+header+zero+"</table>"
        present="<table>"+header+"<tr><td>合成课程</td><td>1</td></tr></table>"
        def reply(result):
            return self.app_result("selection",[("POST","loadXsxkjgList",{"xnxqid":sem},result)])
        transient="<table>"+header+"<tr><td colspan=2>查询失败，暂无数据</td></tr></table>"
        for raw in (blank,shell,transient):
            with self.subTest(result=raw):
                self.assertIn("S2",reply(raw))
        self.assertEqual(json.loads(reply("<table>"+header+zero+"</table>"))["items"],[])
        self.assertEqual(json.loads(reply(blank+present))["items"],[{"课程名称":"合成课程","学分":"1"}])

    def test_explicit_gateway_failure_overrides_empty_success_in_result(self):
        sem="2028-2029-2"
        form="<select name=xnxqid><option value="+sem+">学期</option></select>"
        for key,value,hint in (("status",403,"拒绝"),("statusCode",429,"频繁"),("status",503,"暂时不可用"),("status",401,"REAUTH:")):
            with self.subTest(key=key,value=value):
                raw=json.dumps({"code":0,key:value,"count":0,"data":[],"msg":"请重新登录 private-fixture"},ensure_ascii=False)
                report=self.app_result("selection",[("POST","loadXsxkjgList",{"xnxqid":sem},raw)])
                self.assertIn(hint,report)
                self.assertNotIn("private-fixture",report)

    def test_reordered_duplicate_page_is_not_a_complete_report(self):
        sem="2028-2029-2"
        header="<select name=xnxqid><option value="+sem+">学期</option></select><table data-url='xsksap_list'></table>"
        first=[{"kskcmc":"合成A","kssj":"2029-03-01"},{"kskcmc":"合成B","kssj":"2029-03-02"}]
        first_args={"xnxqid":sem,"xqlb":"","pageSize":"100","pageNum":"1"}
        def fetch(other):
            return self.app_result("exams",[("POST","xsksap_ksmc",{},header),
                ("GET","xsksap_list",first_args,json.dumps({"code":0,"count":4,"data":first})),
                ("GET","xsksap_list",{**first_args,"pageNum":"2"},json.dumps({"code":0,"count":4,"data":other}))])
        self.assertIn("E3-P",fetch(first[::-1]))
        valid=fetch([{**r,"kssj":"2029-03-05"} for r in first])
        self.assertEqual(len(json.loads(valid)["items"]),4)

    def test_jwxt_maintenance_rpc_does_not_export_school_response(self):
        import io
        from urllib.error import HTTPError
        from unittest.mock import Mock
        opener=Mock()
        opener.open.side_effect=HTTPError("https://jwxt.njfu.edu.cn/fixture",503,"fixture",{},
            io.BytesIO(b"<html>private-fixture-identifier</html>"))
        with patch.object(self.inst,"run_authenticated",side_effect=lambda **kw: kw["action"](http.cookiejar.CookieJar())), patch.object(self.app.server.service.jwxt,"_opener_factory",return_value=opener), patch("njfu_mcp.http_client._throttle_host"):
            result=self.app.rpc("tools/call",{"name":"njfu_jw_exams","arguments":{}})
        self.assertTrue(result["isError"])
        data=json.loads(result["content"][0]["text"])
        self.assertEqual(data["error"]["kind"],"maintenance")
        self.assertEqual(data["error"]["httpStatus"],503)
        self.assertNotIn("private-fixture-identifier",str(result))
