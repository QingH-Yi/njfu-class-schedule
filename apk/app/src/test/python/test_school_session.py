"""Offline tests for projecting an already verified session into an isolated school profile."""
import hashlib
import sys
import tempfile
import time
import unittest
from email.utils import formatdate
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/python"))
from campus_agent import school_session
from njfu_mcp.auth import UiaAuthManager, _restore_jar_cookies
from njfu_mcp.config import get_paths


class SchoolSessionTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.user = "fixture-a"
        self.auth = UiaAuthManager(get_paths(self.root / hashlib.sha256(self.user.encode()).hexdigest()))

    def seed(self, **overrides):
        jar = self.auth.load_jar()
        values = dict(name="TGC", value="test-example", domain="uia.njfu.edu.cn", path="/", secure=True)
        values.update(overrides)
        _restore_jar_cookies([values], jar)
        self.auth.save_jar(jar)

    def test_account_partition_and_no_backflow(self):
        self.seed()
        self.assertEqual(school_session(self.root, "fixture-b"), "")
        self.assertEqual(school_session(self.root, ""), "")
        with self.assertRaises(TypeError):
            school_session(self.root, self.user, "ignored")
        header = school_session(self.root, self.user)
        self.assertEqual(header, "TGC=test-example; Path=/authserver; Secure; HttpOnly; SameSite=Strict")

    def test_does_not_extend_lifetime_or_path(self):
        expires = int(time.time()) + 600
        self.seed(path="/authserver/login", expires=expires)
        header = school_session(self.root, self.user)
        self.assertIn("Path=/authserver/login;", header)
        self.assertIn("Expires=" + formatdate(expires,usegmt=True), header)
        self.assertNotIn("Domain=", header)

    def test_refuses_expired_unrelated_or_insecure_cookies(self):
        self.seed(expires=int(time.time())-5)
        self.seed(domain="example.njfu.edu.cn")
        self.seed(domain=".njfu.edu.cn", secure=False)
        self.seed(path="/other")
        self.seed(name="SESSION")
        self.assertEqual(school_session(self.root, self.user), "")
