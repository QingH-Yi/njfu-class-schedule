"""Offline fixtures for the actual packaged MCP server, with campus I/O replaced."""
import datetime as dt
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock
from urllib.request import Request

MAIN = Path(__file__).resolve().parents[2] / "main"
sys.path.insert(0, str(MAIN / "python"))

from campus_agent import Campus, Notice, run
from njfu_mcp.config import load_credential
from njfu_mcp.errors import CredentialInvalidError, NetworkError
from njfu_mcp.http_client import CampusTransport

SKILL = MAIN / "assets/skills/njfu-mcp"
RULES = (SKILL / "SKILL.md").read_text("utf-8")
REFERENCE = (SKILL / "references/tools.md").read_text("utf-8")
DATE = dt.date(2026, 12, 23)


def row(name, busy=None, slots=5):
    cells = [name] + ["教学" if i == busy else "" for i in range(7 * slots)]
    return "<tr>" + "".join(f"<td>{cell}</td>" for cell in cells) + "</tr>"


class CampusTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = tmp.name
        self.agent = Campus(tmp.name, "sample", "dummy", RULES, REFERENCE)
        self.service = self.agent.server.service
        self.jw = self.service.jwxt
        self.jw.authenticated = lambda f: f(None)
        self.jw.get_calendar = Mock(return_value={
            "semester": "2026-2027-1", "weeks": [
                {"week": 17, "startDate": "2026-12-21", "endDate": "2026-12-27"},
                {"week": 18, "startDate": "2026-12-28", "endDate": "2027-01-03"}]})

    def test_boot_and_skill_gate(self):
        self.assertIn("36", self.agent.answer({"action": "status"}))
        self.assertNotIn("njfu_bus_action", self.agent.read)
        with self.assertRaises(Notice):
            self.agent.call("njfu_bus_action", dryRun=False)
        with self.assertRaises(Notice):
            Campus(self.root, "", "", "", REFERENCE).call("njfu_jw_calendar")

    def test_weekday_free_room_and_campus_mapping(self):
        self.jw._raw_request = Mock(return_value=row("四号楼4512", 12) + row("四号楼4513", 11) + row("A101"))
        answer = self.agent.rooms(DATE, "白马", "0506", "四号楼")
        self.assertIn("四号楼4513", answer)
        self.assertNotIn("4512", answer)
        self.assertNotIn("A101", answer)
        sent = self.jw._raw_request.call_args.kwargs["form_data"]
        self.assertEqual(sent["zc1"], "17")
        self.assertEqual(sent["xqid"], "5D80F90DBBD64C1E8A95AD0B8FAE290C")
        self.assertEqual(self.agent.academic_date(dt.date(2026, 12, 28))["week"], 18)

    def test_no_phantom_rooms(self):
        self.jw._raw_request = Mock(return_value=row("101", 0, 6))
        with self.assertRaisesRegex(Notice, "可靠"):
            self.agent.rooms(DATE, "淮安", "0304")
        with self.assertRaisesRegex(Notice, "周历"):
            self.agent.rooms(dt.date(2027, 2, 8), "新庄", "0304")
        self.jw._raw_request.assert_called_once()

    def test_calendar_html_to_empty_classrooms(self):
        # Keep both real parsers in the path. Five slots a day, Wednesday evening is index 14.
        del self.jw.get_calendar
        dates = "".join(f"<td title='2026年12月{day}'>{day}</td>" for day in range(21, 28))
        calendar = ("<select><option selected>2026-2027-1</option></select>"
                    f'<table id="kbtable"><tr><td>17</td>{dates}</tr></table>')
        self.jw._raw_request = Mock(side_effect=[calendar, row("A101", 14) + row("B101", 14)])
        text = self.agent.answer(dict(action="rooms", today=str(DATE), campus="淮安", slot="091011"))
        self.assertIn("第17周", text)
        self.assertIn("没有查到空教室", text)
        params = self.jw._raw_request.call_args.kwargs["form_data"]
        self.assertEqual(params["xqid"], "3")
        self.assertEqual(params["xnxqh"], "2026-2027-1")

    def test_actual_icard_record_amount_and_scope(self):
        card = self.service.icard
        card.authenticated = lambda action: action(None)
        records = [
            {"toMerchant": "校园支付", "resume": "公寓购电", "tranamt": 1850,
             "typeId": "1", "cardBalance": 987654, "orderId": "private-order"},
            {"toMerchant": "校园超市", "tranamt": 500, "typeId": "1"},
        ]
        card._get_json = Mock(side_effect=[
            {"success": True, "data": {"records": records, "pages": 1}},
            {"data": {"income": 0, "expenses": 2350}},
        ])
        text = self.agent.answer(dict(action="electricity", days=30, today=str(DATE)))
        self.assertIn("18.50", text)
        self.assertIn("公寓购电", text)
        for unrelated in ("9876", "private-order", "超市", "23.50"):
            self.assertNotIn(unrelated, text)

    def test_model_cannot_request_an_arbitrary_mcp_action(self):
        for name in ("njfu_login_begin", "njfu_jw_page", "njfu_lib_action", "njfu_bus_action"):
            with self.assertRaises(Notice):
                self.agent.answer({"action": name, "today": str(DATE), "dryRun": False})

    def test_bills_paging_and_refund(self):
        bill = dict(time="12-22", direction="expense", amount=29, merchant="宿舍购电", orderId="a")
        refund = dict(bill, direction="income", amount=10, orderId="b")
        self.service.icard.get_bills = Mock(side_effect=[
            dict(items=[dict(bill, merchant="食堂", orderId="c"), bill], pages=2),
            dict(items=[bill, refund], pages=2)])
        answer = self.agent.electricity(DATE, 7)
        self.assertEqual(answer.count("支出 ¥29.00"), 1)
        self.assertIn("收入 ¥10.00", answer)
        self.assertNotIn("食堂", answer)
        self.assertIn("2026-12-17", answer)
        self.assertEqual(self.service.icard.get_bills.call_args.kwargs["page"], 2)

    def test_login_once_without_secret_file(self):
        self.service.auth.login_begin = Mock(return_value={"status": "sms_sent"})
        self.service.auth.login_verify = Mock(return_value={"status": "ok"})
        self.assertEqual(self.agent.answer({"action": "login"}), "sms")
        self.assertEqual(self.agent.answer({"action": "verify", "code": "123456"}), "ok")
        self.service.auth.login_verify.assert_called_once_with(code="123456", trust_device=False)
        self.assertEqual(load_credential(self.service.paths)[:2], ("sample", "dummy"))
        self.assertFalse(self.service.paths.credential.exists())
        other = Campus(self.root, "other", "dummy", RULES, REFERENCE)
        self.assertNotEqual(other.server.service.paths.root, self.service.paths.root)

    def test_failed_login_stops_and_hides_details(self):
        self.service.auth.login_begin = Mock(side_effect=CredentialInvalidError("sensitive-value"))
        with self.assertRaisesRegex(Notice, "^学号或密码不正确，请核对后再登录。$"):
            self.agent.answer({"action": "login"})
        self.service.auth.login_begin.assert_called_once()
        answer = run(self.root, "", "", RULES, REFERENCE, json.dumps({"action":"balance","today":str(DATE)}))
        self.assertIn("登录", answer)

    def test_transport_upgrades_registered_service(self):
        transport = CampusTransport()
        req = transport.http_request(Request("http://jwxt.njfu.edu.cn/"))
        self.assertEqual(req.type, "https")
        with self.assertRaises(NetworkError):
            transport.https_request(Request("https://njfu.edu.cn.example.org/"))
        transport.https_request(Request("https://findnjfu.libsp.cn/"))


if __name__ == "__main__":
    unittest.main()
