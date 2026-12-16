import hmac
import hashlib
import json
import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import server  # noqa: E402


class PanelOutageAndTelemetryTest(unittest.TestCase):
    def setUp(self):
        self.tmp_dir = tempfile.TemporaryDirectory()
        self.orig_db = server.db
        self.test_db = server.Database(os.path.join(self.tmp_dir.name, "test.db"))
        server.db = self.test_db
        with server._TELEMETRY_LOCK:
            server._PANEL_HEALTH_STATE.clear()

    def tearDown(self):
        server.db = self.orig_db
        self.test_db.conn.close()
        self.tmp_dir.cleanup()

    def test_sanitize_strips_pii_and_secrets(self):
        raw = "Failed vless://aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee@85.202.207.115:443?pbk=secret123#n PIN 2089538804 https://irsub.trafficfast.ir:9090/sub/tok99"
        cleaned = server.sanitize_telemetry_text(raw)
        self.assertNotIn("vless://", cleaned)
        self.assertNotIn("85.202.207.115", cleaned)
        self.assertNotIn("2089538804", cleaned)
        self.assertNotIn("aaaaaaaa-bbbb", cleaned)
        self.assertNotIn("irsub.trafficfast.ir", cleaned)
        self.assertNotIn("tok99", cleaned)

    def test_verify_telemetry_signature(self):
        cohort_id = "ab12cd34ef56"
        ts = int(time.time())
        payload = f"telemetry:{cohort_id}:{ts}"
        sig = hmac.new(server.CLIENT_HMAC_SECRET.encode(), payload.encode(), hashlib.sha256).hexdigest()

        self.assertTrue(server.verify_telemetry_signature(cohort_id, {}, {"ts": ts, "sig": sig}))
        self.assertFalse(server.verify_telemetry_signature(cohort_id, {}, {"ts": ts, "sig": "deadbeef"}))
        self.assertFalse(server.verify_telemetry_signature(cohort_id, {}, {"ts": ts - 2000, "sig": sig}))

    def test_panel_degradation_requires_consensus_and_heals_on_ok(self):
        now = int(time.time())
        server.sanitize_and_store_telemetry_report({
            "cohort_id": "aaaa11112222",
            "event_type": "panel_all_failed",
            "panel_summary": [{
                "panel_id": "panel_pasarguard_default",
                "panel_name": "PasarGuard",
                "priority": 1,
                "tested_count": 4,
                "ok_count": 0,
                "fail_count": 4,
                "stages": {"proxy_http_failed": 4},
            }],
        }, now_ts=now)
        # Single user cohort does not immediately demote panel for everyone
        self.assertFalse(server.is_panel_degraded("panel_pasarguard_default", now_ts=now))

        # Second distinct user cohort confirms outage -> demote panel
        server.sanitize_and_store_telemetry_report({
            "cohort_id": "bbbb33334444",
            "event_type": "panel_all_failed",
            "panel_summary": [{
                "panel_id": "panel_pasarguard_default",
                "panel_name": "PasarGuard",
                "priority": 1,
                "tested_count": 4,
                "ok_count": 0,
                "fail_count": 4,
                "stages": {"proxy_http_failed": 4},
            }],
        }, now_ts=now + 10)
        self.assertTrue(server.is_panel_degraded("panel_pasarguard_default", now_ts=now + 15))

        # Once a client succeeds on that panel, heal immediately
        server.sanitize_and_store_telemetry_report({
            "cohort_id": "cccc55556666",
            "event_type": "connect_sample",
            "panel_summary": [{
                "panel_id": "panel_pasarguard_default",
                "panel_name": "PasarGuard",
                "priority": 1,
                "tested_count": 2,
                "ok_count": 2,
                "fail_count": 0,
                "best_latency_ms": 110,
                "stages": {},
            }],
        }, now_ts=now + 20)
        self.assertFalse(server.is_panel_degraded("panel_pasarguard_default", now_ts=now + 25))

    def test_sync_anomaly_flags_and_clears_panel_degraded(self):
        now = int(time.time())
        server.record_panel_sync_anomaly("panel_pasarguard_default", True, "HTTP 402 Quota Exhausted", now_ts=now)
        self.assertTrue(server.is_panel_degraded("panel_pasarguard_default", now_ts=now + 5))
        server.record_panel_sync_anomaly("panel_pasarguard_default", False, now_ts=now + 10)
        self.assertFalse(server.is_panel_degraded("panel_pasarguard_default", now_ts=now + 10))


if __name__ == "__main__":
    unittest.main()
