"""Offline invariants. No real credentials, submissions, or school network calls."""
import json
import tempfile
import time
import unittest
from pathlib import Path
import sys

MAIN = Path(__file__).resolve().parents[2] / "main"
sys.path.insert(0,str(MAIN / "python"))
from campus_agent import Campus, Notice
import campus_tasks as tasks
from njfu_mcp.service import TOOL_BY_NAME
from njfu_mcp.errors import AuthExpiredError


class TaskGate(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.addCleanup(tasks.invalidate)
        assets = MAIN / "assets/skills/njfu-mcp"
        self.c = Campus(root.name, "", "", (assets / "SKILL.md").read_text("utf8"),
                        (assets / "references/tools.md").read_text("utf8"))

    def test_shipped_catalog(self):
        self.assertEqual(self.c.writes, tasks.WRITES)
        self.assertTrue(self.c.refresh)
        self.assertEqual(self.c.read | self.c.writes | {"njfu_login_begin","njfu_login_verify","njfu_refresh_login"},
                         set(TOOL_BY_NAME))
        self.assertEqual(36, self.c.count)
        for name in tasks.WRITES:
            with self.assertRaises(Notice):
                self.c.call(name, dryRun=False)
        with self.assertRaises(AuthExpiredError):
            self.c.server.service.auth.refresh_login()

    def test_no_unsolicited_submission(self):
        self.c.authorized = True
        def forbidden(*a, **kw):
            raise AssertionError("Unexpected RPC")
        self.c.server.call_tool = forbidden
        for name, args in [(tasks.APPLY,{}),(tasks.BOOK,{"action":"renew"}),
                           (tasks.BUS,{"dryRun":False}),(tasks.LEAVE,{"dryRun":True})]:
            with self.assertRaises(Notice):
                tasks.task(self.c,dict(stage="preview",tool=name,args=args))
        for who, ticket, expires in [(None,"t",60),(self.c.owner,"other",60),(self.c.owner,"t",-1)]:
            tasks._pending=(who,ticket,time.monotonic()+expires,tasks.COURT,{})
            with self.assertRaises(Notice):
                tasks.task(self.c,dict(stage="commit",ticket="t"))
            self.assertIsNone(tasks._pending)

    def test_attempt_is_bound_to_review_and_not_replayed(self):
        self.c.authorized = True
        calls=[]
        def intercept(tool,args):
            calls.append((tool,dict(args)))
            if args["dryRun"]:
                return {"dryRun":True,"executed":False,"preview":{"action":args["action"]}}
            raise TimeoutError
        self.c.server.call_tool=intercept
        args={"action":"read_notifications"}
        preview=tasks.task(self.c,dict(stage="preview",tool=tasks.COURT,args=args))
        args["action"]="cancel"
        commit=dict(stage="commit",ticket=preview["ticket"],tool=tasks.BUS,args=args)
        self.assertIn("未能确认",tasks.task(self.c,commit)["message"])
        with self.assertRaises(Notice):
            tasks.task(self.c,commit)
        self.assertEqual(calls,[(tasks.COURT,dict(action="read_notifications",dryRun=x)) for x in [True,False]])
