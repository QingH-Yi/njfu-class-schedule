"""Offline acceptance of the packaged JS against a rendered, fake university form.

No campus connection, browser profile, cookies or account are used. With Playwright
and Edge or its bundled Chromium installed, run: python -m unittest discover -s .
"""
import os
from pathlib import Path
import unittest
from urllib.parse import urlsplit
try:
    from playwright.sync_api import sync_playwright, Error
except ImportError:
    sync_playwright = None

ASSETS = Path(__file__).resolve().parents[2] / "main/assets"
URL = "https://icard.njfu.edu.cn/plat/shouyeUser"
FLOOR = {"service": "测试区电费", "building": "测试楼", "floor": "", "room": "A-000"}
FORM = """<!doctype html><meta charset=utf-8><title>测试区电费</title><h2>测试区电费</h2>
<div><span>楼栋</span><select id=b><option>请选择</option><option>测试楼</option></select></div>
<div><span>房间号</span><input id=r><span id=q onclick="window.queries++;document.getElementById('meter').textContent=window.reply">确认信息</span></div>
<div id=meter></div><div>卡余额40元</div><input id=amount placeholder=缴费金额>
<button onclick="window.paid=true">立即缴费</button><script>window.queries=0;window.paid=false;</script>"""


@unittest.skipUnless(sync_playwright, "Install Playwright to run rendered DOM fixtures")
class PowerDOMTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.pw = sync_playwright().start()
        edge = Path(os.environ.get("ProgramFiles(x86)", "")) / "Microsoft/Edge/Application/msedge.exe"
        try:
            cls.browser = cls.pw.chromium.launch(
                executable_path=str(edge) if edge.is_file() else None, headless=True,
                args=["--disable-background-networking", "--disable-component-update"],
                proxy={"server": "http://127.0.0.1:1"})
        except Error:
            cls.pw.stop()
            raise unittest.SkipTest("No local Edge or Playwright Chromium available")
        cls.addClassCleanup(cls.pw.stop)
        cls.addClassCleanup(cls.browser.close)
        cls.step = (ASSETS / "power.js").read_text("utf-8")
        cls.reader = (ASSETS / "power-reading.js").read_text("utf-8")

    def form(self, html=FORM):
        ctx = self.browser.new_context(service_workers="block")
        self.addCleanup(ctx.close)
        ctx.route("**/*", lambda route: route.fulfill(status=200, content_type="text/html; charset=utf-8",
                 body=html) if route.request.url == URL else route.abort())
        page = ctx.new_page()
        page.goto(URL)
        return page

    def sample(self, page, mode="auto"):
        return page.evaluate("([profile, mode]) => (" + self.step + ")(profile, 1, mode, " + self.reader + ")",
                             [FLOOR if mode == "auto" else None, mode])

    def test_saved_room_autofill_reads_both_labels_and_never_pays(self):
        page = self.form()
        page.evaluate("window.reply = '房间当前剩余电量为0.00度；剩余电费：12.50元'")
        result = {}
        for _ in range(10):
            result = self.sample(page)
            if result["stage"] == "reading":
                break
        self.assertEqual({"stage":"reading","profile":FLOOR,"value":"0.00","unit":"度","fee":"12.50"}, result)
        self.assertEqual(["测试楼", "A-000", 1, "", False], page.evaluate("[b.value,r.value,queries,amount.value,paid]"))

    def test_only_a_room_specific_currency_value_can_be_captured(self):
        page = self.form()
        page.select_option("#b", label="测试楼")
        page.fill("#r","A-000")
        for source, expected in [
            ("卡余额 31 元；应缴费用 10 元；缴费金额 11 元", None),
            ("电费余额：12.0", None),
            ("电费余额12.0元；电费余额13.0元", None),
            ("卡余额 31 元；房间电费余额：-2.30 元", {"value":"-2.30","unit":"元"}),
            ("房间剩余电量：0千瓦时", {"value":"0","unit":"度"}),
        ]:
            with self.subTest(source=source):
                page.locator("#meter").evaluate("(el, s) => el.textContent=s", source)
                result = self.sample(page, "capture")
                if expected is None:
                    self.assertNotEqual("reading", result["stage"])
                else:
                    self.assertEqual("reading", result["stage"])
                    for k,v in expected.items():
                        self.assertEqual(v, result[k])
        self.assertEqual([0,"",False],page.evaluate("[queries,amount.value,paid]"))

    def test_wrong_service_and_login_form_do_not_submit(self):
        page = self.form(FORM.replace("测试区电费","另一区电费"))
        self.assertEqual("mismatch", self.sample(page)["stage"])
        page.locator("body").evaluate("""el => el.insertAdjacentHTML('beforeend','<input type="password">')""")
        self.assertEqual("login", self.sample(page)["stage"])
        self.assertEqual([0,"",False],page.evaluate("[queries,amount.value,paid]"))

    def test_login_advice_does_not_interrupt_an_active_room_but_sms_stops_queries(self):
        page = self.form(FORM.replace("<h2>","<p>如有问题可尝试重新登录</p><h2>"))
        self.assertEqual("filling",self.sample(page)["stage"])
        page.evaluate("""document.body.insertAdjacentHTML('beforeend','<input autocomplete=one-time-code placeholder="验证码">')""")
        self.assertEqual("verify",self.sample(page)["stage"])
        self.assertEqual([0,"",False],page.evaluate("[queries,document.querySelector('[autocomplete]').value,paid]"))

    def test_single_same_origin_embedded_room_is_read_but_multiple_meters_are_not_guessed(self):
        page = self.form()
        page.evaluate("""() => { document.body.innerHTML='<div>服务加载中</div><iframe src="/fixture-meter"></iframe>' }""")
        # Intercept the frame too: nothing leaves the local test browser.
        for count in (1, 2):
            page.context.route("**/fixture-meter", lambda route:route.fulfill(status=200,
                content_type="text/html; charset=utf-8",body=FORM))
            page.evaluate("""count => {document.body.innerHTML='<div>服务加载中</div>'+
                 '<iframe src="/fixture-meter"></iframe>'.repeat(count)}""",count)
            page.frame_locator("iframe").first.locator("#q").wait_for()
            for node in page.locator("iframe").all():
                fr = node.element_handle().content_frame()
                fr.wait_for_selector("#q")
                fr.evaluate("window.reply='房间剩余电量12.5度'")
            for _ in range(8): result=self.sample(page)
            if count == 1: self.assertEqual(("reading","12.5"),(result["stage"],result["value"]))
            else: self.assertEqual("unknown",result["stage"])

    def test_same_reading_requires_the_meter_result_to_be_refreshed(self):
        for replace in (False, True):
            with self.subTest(meter_element_replaced=replace):
                page = self.form()
                page.select_option("#b",label="测试楼")
                page.fill("#r","A-000")
                page.locator("#meter").evaluate("(el) => el.textContent='剩余电量：20.0度'")
                page.evaluate("""replace => { q.onclick=()=>{ window.queries++;
                  if(replace) { const m=document.getElementById('meter'); m.replaceWith(m.cloneNode(true)); }
                  else { const e=document.createElement('span'); e.textContent='完成'; document.body.appendChild(e); }
                } }""",replace)
                for _ in range(4):
                    result = self.sample(page)
                self.assertEqual("reading" if replace else "unchanged", result["stage"])
                self.assertEqual([1,False],page.evaluate("[queries,paid]"))

    def test_lighting_result_must_match_the_room_even_in_manual_capture(self):
        page=self.form()
        page.select_option("#b",label="测试楼")
        page.fill("#r","A-000")
        for room,stage in (("A-001","query"),("A-000","reading")):
            page.locator("#meter").evaluate("(el,room)=>el.textContent='房间号:'+room+'，剩余电量0.00度'",room)
            self.assertEqual(stage,self.sample(page,"capture")["stage"])

    def test_xinzhuang_matches_service_and_exact_meter_before_reading(self):
        for service, building in (("本部其他公寓用电","01栋照明"),("本部其他公寓用电","01栋空调"),
                                  ("本部研楼及9-13栋照明","学生公寓9幢"),("本部玄武公寓电费","九栋照明")):
            with self.subTest(service=service,building=building):
                html=FORM.replace("测试区电费",service).replace("<option>测试楼</option>",
                    "<option>01栋照明</option><option>01栋空调</option><option>学生公寓9幢</option><option>九栋照明</option>")
                page=self.form(html)
                page.evaluate("window.reply='房间剩余电量12.50度'")
                profile=dict(FLOOR,service=service,building=building)
                def step(p):
                    return page.evaluate("p => ("+self.step+")(p,1,'auto',"+self.reader+")",p)
                wrong=dict(profile,service="本部玄武公寓电费" if service!="本部玄武公寓电费" else "本部其他公寓用电")
                self.assertEqual("mismatch",step(wrong)["stage"])
                for _ in range(8):
                    data=step(profile)
                self.assertEqual("reading",data["stage"])
                self.assertEqual(profile,data["profile"])
                self.assertEqual([building,1,False],page.evaluate("[b.value,queries,paid]"))

    def test_new_campus_and_building_group_picker_reaches_meter_without_paying(self):
        profile = {"service": "白马杉苑1-5幢竹1幢电费", "building": "杉苑2幢",
                   "floor": "", "room": "A-000"}
        home = """<!doctype html><meta charset=utf-8>
          <div class=card>新庄校区 支持寝室空调及照明充值<button onclick="location.href='/charge-campus/list?c=x'">缴费</button></div>
          <div class=card>白马校区 支持寝室空调及照明充值<button onclick="location.href='/charge-campus/list?c=b'">缴费</button></div>
          <div class=card>淮安校区 支持寝室空调及照明充值<button onclick="location.href='/charge-campus/list?c=h'">缴费</button></div>"""
        groups = """<!doctype html><meta charset=utf-8><h3>选择楼栋</h3><p>当前校区</p><p>白马校区</p>
          <p onclick="location.href='/charge-app/'">杉苑1-5幢、竹苑1幢</p>
          <p onclick="location.href='/charge-app/'">竹苑2-6幢</p>"""
        app = """<!doctype html><meta charset=utf-8><style>
          .vux-popup-picker{position:fixed;left:0;right:0;bottom:0;background:#eee}
          .scroller-component{position:relative;height:238px;overflow:hidden}
          .scroller-content{position:absolute;left:0;right:0;top:0}
          .scroller-item{height:34px;line-height:34px;text-align:center}
          </style><h2>白马杉苑1-5幢竹1幢电费</h2>
          <div><span>选择楼栋</span><input id=b readonly placeholder="请选择"></div>
          <div><span>房间</span><input id=r></div>
          <button id=q>确认信息</button><div id=meter></div>
          <div>缴费人 测试</div><div>应缴费用 <input type=number placeholder="请输入缴费金额"></div>
          <button id=pay onclick="window.paid=true">立即缴费</button>
          <div class="vux-popup-picker" id=picker style="display:none">
            <div class="vux-popup-header"><div class=vux-popup-header-left>取消</div>
            <div class=vux-popup-header-right>完成</div></div>
            <div class=vux-picker><div class=vux-picker-item><div class=scroller-component>
            <div class=scroller-content id=track></div></div></div></div></div>
          <script>
          window.queries=0; window.paid=false;
          const names=['杉苑4幢','杉苑1幢','杉苑5幢','杉苑3幢','竹苑1幢','杉苑2幢'];
          const track=document.getElementById('track'), picker=document.getElementById('picker');
          const component=track.parentElement, result=document.getElementById('meter');
          const items=names.map((name,index)=>{const e=document.createElement('div');e.className='scroller-item';e.textContent=name;e.onclick=()=>select(index);track.appendChild(e);return e;});
          let selected=0, startY=null, moved=0;
          function sync(){items.forEach((e,i)=>e.classList.toggle('scroller-item-selected',i===selected));track.style.transform=`translate3d(0px,${102-selected*34}px,0px)`;}
          function select(i){selected=i;sync();}
          sync();
          b.addEventListener('click',()=>{picker.style.display='block';select(selected);});
          component.addEventListener('mousedown',e=>{startY=e.clientY;moved=0;});
          component.addEventListener('mousemove',e=>{if(startY!==null){moved=e.clientY-startY;track.style.transform=`translate3d(0px,${102-selected*34+moved}px,0px)`;}});
          component.addEventListener('mouseup',e=>{if(startY!==null){select(Math.max(0,Math.min(names.length-1,selected+Math.round(-moved/34))));startY=null;}});
          document.querySelector('.vux-popup-header-right').onclick=()=>{b.value=names[selected];picker.style.display='none';};
          document.querySelector('.vux-popup-header-left').onclick=()=>{picker.style.display='none';};
          q.onclick=()=>{window.queries++;result.textContent='房间当前剩余电量为18.50度；剩余电费：12.30元';};
          </script>"""
        pages = {"/charge-campus/": home, "/charge-campus/list": groups, "/charge-app/": app}
        ctx = self.browser.new_context(service_workers="block")
        self.addCleanup(ctx.close)
        def route_request(route):
            parsed = urlsplit(route.request.url)
            if parsed.hostname == "icard.njfu.edu.cn" and parsed.path in pages:
                route.fulfill(status=200, content_type="text/html; charset=utf-8", body=pages[parsed.path])
            else:
                route.abort()
        ctx.route("**/*", route_request)
        page = ctx.new_page()
        page.goto("https://icard.njfu.edu.cn/charge-campus/")
        result = {}
        for _ in range(30):
            result = page.evaluate("([profile, mode]) => (" + self.step + ")(profile, 1, mode, " + self.reader + ")",
                                   [profile, "auto"])
            if result["stage"] == "reading":
                break
            page.wait_for_timeout(150)
        self.assertEqual({"stage":"reading","profile":profile,"value":"18.50","unit":"度","fee":"12.30"}, result)
        self.assertEqual(["杉苑2幢", "A-000", 1, False], page.evaluate("[b.value,r.value,queries,paid]"))
