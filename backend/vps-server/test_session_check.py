import hashlib
import hmac
import json
import os
import pathlib
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request

SERVER_PY_PATH = pathlib.Path(__file__).with_name("server.py")


def _load_isolated_server_module():
    tmp_dir = tempfile.TemporaryDirectory()
    db_path = os.path.join(tmp_dir.name, "test_asanvpn.db")
    backup_path = os.path.join(tmp_dir.name, "test_data.json")
    src = SERVER_PY_PATH.read_text(encoding="utf-8")

    # Redirect DB and backup paths away from /etc/asanvpn and skip auto background threads/__main__
    src = src.replace('DB_PATH = "/etc/asanvpn/asanvpn.db"', f"DB_PATH = {db_path!r}", 1)
    src = src.replace('BACKUP_PATH = "/etc/asanvpn/data.json"', f"BACKUP_PATH = {backup_path!r}", 1)
    src = src.replace("sync_thread.start()", "pass", 1)
    src = src.replace("if __name__ == \"__main__\":\n    run()", "pass", 1)

    ns = {"__file__": str(SERVER_PY_PATH), "__name__": "asanvpn_server_under_test"}
    sys.path.insert(0, str(SERVER_PY_PATH.parent))
    exec(compile(src, str(SERVER_PY_PATH), "exec"), ns)
    return ns, tmp_dir


class SessionCheckEndpointTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ns, cls.tmp_dir = _load_isolated_server_module()
        cls.db = cls.ns["db"]
        cls.secret = cls.ns["CLIENT_HMAC_SECRET"]
        cls.deleted_panel_calls = []

        def fake_delete_user_from_panels(pin, user_dict=None):
            cls.deleted_panel_calls.append((pin, user_dict))
            return True

        cls.ns["delete_user_from_panels"] = fake_delete_user_from_panels
        cls.ns["sync_user_to_panels"] = lambda u: u
        cls.ns["get_or_register_warp_profile"] = lambda: None

        cls.server = cls.ns["ThreadedHTTPServer"](("127.0.0.1", 0), cls.ns["RequestHandler"])
        cls.port = cls.server.server_address[1]
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        try:
            cls.db.conn.close()
        except Exception:
            pass
        cls.tmp_dir.cleanup()

    def setUp(self):
        with self.db._lock, self.db.conn:
            self.db.conn.execute("DELETE FROM kv_store WHERE key NOT LIKE '\\_\\_%' ESCAPE '\\'")
        self.ns["clear_rate_limit"](clear_all=True)
        self.deleted_panel_calls.clear()

    def _sign_headers(self, pin: str) -> dict:
        ts = str(int(time.time()))
        sig = hmac.new(self.secret.encode("utf-8"), f"{pin}:{ts}".encode("utf-8"), hashlib.sha256).hexdigest()
        return {
            "Content-Type": "application/json",
            "X-App-Signature": sig,
            "X-App-Timestamp": ts,
            "X-Forwarded-For": "203.0.113.42",
        }

    def _request(self, method: str, path: str, body: dict = None, headers: dict = None):
        url = f"http://127.0.0.1:{self.port}{path}"
        data = json.dumps(body).encode("utf-8") if body is not None else None
        req = urllib.request.Request(url, data=data, headers=headers or {}, method=method)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as err:
            raw = err.read().decode("utf-8")
            return err.code, json.loads(raw)

    def _seed_user(self, pin: str, **overrides):
        now = int(time.time())
        record = {
            "pin": pin,
            "name": "Test User",
            "active": True,
            "expires_at": now + 86400 * 30,
            "traffic_total_bytes": 10 * 1024 * 1024 * 1024,
            "traffic_remaining_bytes": 5 * 1024 * 1024 * 1024,
            "max_devices": 2,
            "devices": [{"device_id": "dev-1", "last_seen": now}],
            "panel_ids": ["panel_3xui_default"],
            "cached_nodes": [{"protocol": "vless", "remark": "Node-1", "server": "85.202.207.115", "port": 443, "panel_id": "panel_3xui_default"}],
        }
        record.update(overrides)
        self.db.put(pin, json.dumps(record))

    def test_session_check_valid_user_returns_200_valid_and_user_info(self):
        pin = "1234567890"
        self._seed_user(pin, name="Ali Reza")
        status, data = self._request(
            "POST",
            "/api/v1/session/check",
            {"pin": pin, "device_id": "dev-1"},
            self._sign_headers(pin),
        )
        self.assertEqual(status, 200)
        self.assertEqual(data["status"], "valid")
        self.assertEqual(data["user_info"]["name"], "Ali Reza")
        self.assertNotIn("nodes", data)

    def test_session_check_deleted_pin_never_triggers_429_rate_limit(self):
        pin = "9988776655"
        headers = self._sign_headers(pin)
        for attempt in range(6):
            status, data = self._request(
                "POST",
                "/api/v1/session/check",
                {"pin": pin, "device_id": "dev-poll"},
                headers,
            )
            self.assertEqual(status, 403, f"Attempt {attempt + 1} returned {status}: {data}")
            self.assertEqual(data["status"], "invalid_pin")

    def test_connect_with_session_check_header_skips_429_while_normal_connect_enforces_it(self):
        pin = "9988776654"
        h_check = dict(self._sign_headers(pin))
        h_check["X-Session-Check"] = "1"
        for _ in range(5):
            status, data = self._request("POST", "/api/v1/connect", {"pin": pin, "device_id": "dev-check-hdr"}, h_check)
            self.assertEqual(status, 403)
            self.assertEqual(data["status"], "invalid_pin")

        # Normal interactive login without X-Session-Check must still lock out after 3 bad attempts
        bad_pin = "1122334455"
        h_normal = self._sign_headers(bad_pin)
        statuses = []
        for _ in range(3):
            st, body = self._request("POST", "/api/v1/connect", {"pin": bad_pin, "device_id": "dev-interactive"}, h_normal)
            statuses.append((st, body["status"]))
        self.assertEqual(statuses[:2], [(403, "invalid_pin"), (403, "invalid_pin")])
        self.assertEqual(statuses[2], (429, "rate_limited"))

    def test_session_check_all_revocation_statuses(self):
        now = int(time.time())
        cases = [
            ("2000000001", {"active": False}, "disabled", "dev-1"),
            ("2000000002", {"expires_at": now - 60}, "expired", "dev-1"),
            ("2000000003", {"traffic_total_bytes": 1000, "traffic_remaining_bytes": 0}, "traffic_exhausted", "dev-1"),
            ("2000000004", {"max_devices": 1, "devices": [{"device_id": "other-dev", "last_seen": now}]}, "device_locked", "dev-1"),
        ]
        for pin, overrides, expected_status, dev_id in cases:
            self._seed_user(pin, **overrides)
            status, data = self._request(
                "POST",
                "/api/v1/session/check",
                {"pin": pin, "device_id": dev_id},
                self._sign_headers(pin),
            )
            self.assertEqual(status, 403)
            self.assertEqual(data["status"], expected_status)

    def test_session_check_rejects_invalid_signature(self):
        status, data = self._request(
            "POST",
            "/api/v1/session/check",
            {"pin": "1234567890", "device_id": "dev-1"},
            {"Content-Type": "application/json", "X-App-Signature": "deadbeef", "X-App-Timestamp": str(int(time.time()))},
        )
        self.assertEqual(status, 403)
        self.assertEqual(data["status"], "forbidden")
        self.assertIn("server_time", data)

    def test_connect_returns_server_time_on_clock_skew_for_calibration(self):
        pin = "8014595644"
        self._seed_user(pin, name="ClockSkewTV")
        skewed_ts = int(time.time()) + 12600
        sig = hmac.new(self.secret.encode(), f"{pin}:{skewed_ts}".encode(), hashlib.sha256).hexdigest()
        status, data = self._request(
            "POST",
            "/api/v1/connect",
            {"pin": pin, "device_id": "tv-dev"},
            {"Content-Type": "application/json", "X-App-Signature": sig, "X-App-Timestamp": str(skewed_ts)},
        )
        self.assertEqual(status, 403)
        self.assertEqual(data["status"], "forbidden")
        srv_time = int(data["server_time"])
        self.assertTrue(abs(srv_time - int(time.time())) <= 10)

        # Retry with calibrated timestamp succeeds cleanly
        sig2 = hmac.new(self.secret.encode(), f"{pin}:{srv_time}".encode(), hashlib.sha256).hexdigest()
        status2, data2 = self._request(
            "POST",
            "/api/v1/connect",
            {"pin": pin, "device_id": "tv-dev"},
            {"Content-Type": "application/json", "X-App-Signature": sig2, "X-App-Timestamp": str(srv_time)},
        )
        self.assertEqual(status2, 200)
        self.assertEqual(data2["status"], "success")
        self.assertIn("server_time", data2)

    def test_dashboard_delete_endpoint_removes_from_panels_and_revokes_session(self):
        pin = "5544332211"
        self._seed_user(pin, name="Dashboard Victim")

        # Confirm active before delete
        st_before, body_before = self._request("POST", "/api/v1/session/check", {"pin": pin, "device_id": "dev-1"}, self._sign_headers(pin))
        self.assertEqual(st_before, 200)
        self.assertEqual(body_before["status"], "valid")

        # Delete via dashboard DELETE /api/v1/admin/user
        st_del, body_del = self._request(
            "DELETE",
            f"/api/v1/admin/user?pin={pin}",
            headers={"X-Admin-Token": self.ns["ADMIN_PASSWORD"]},
        )
        self.assertEqual(st_del, 200)
        self.assertTrue(body_del["success"])
        self.assertEqual(len(self.deleted_panel_calls), 1)
        self.assertEqual(self.deleted_panel_calls[0][0], pin)

        # Immediately invalid afterwards
        st_after, body_after = self._request("POST", "/api/v1/session/check", {"pin": pin, "device_id": "dev-1"}, self._sign_headers(pin))
        self.assertEqual(st_after, 403)
        self.assertEqual(body_after["status"], "invalid_pin")


if __name__ == "__main__":
    unittest.main()
