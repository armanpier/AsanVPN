import gc
import json
import os
import pathlib
import sqlite3
import sys
import tempfile
import unittest
from unittest import mock

SERVER_PY_PATH = pathlib.Path(__file__).with_name("server.py")


def _load_server_with_temp_dbs():
    tmp_dir = tempfile.TemporaryDirectory()
    db_path = os.path.join(tmp_dir.name, "test_asanvpn.db")
    backup_path = os.path.join(tmp_dir.name, "test_data.json")
    xui_db_path = os.path.join(tmp_dir.name, "test_xui.db")

    xconn = sqlite3.connect(xui_db_path)
    xcur = xconn.cursor()
    xcur.executescript(
        """
        CREATE TABLE clients (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            email TEXT, sub_id TEXT, uuid TEXT, password TEXT, auth TEXT, flow TEXT,
            security TEXT, reverse TEXT, wg_private_key TEXT, wg_public_key TEXT,
            wg_allowed_ips TEXT, wg_pre_shared_key TEXT, wg_keep_alive INTEGER,
            wg_forwarded_ports TEXT, secret TEXT, ad_tag TEXT, limit_ip INTEGER,
            limit_hwid INTEGER, total_gb INTEGER, expiry_time INTEGER, enable INTEGER,
            tg_id INTEGER, group_name TEXT, comment TEXT, reset INTEGER,
            reset_day INTEGER, reset_weekday INTEGER, reset_max INTEGER,
            traffic_reset TEXT, traffic_reset_day INTEGER,
            created_at INTEGER, updated_at INTEGER, sync_orphaned_at INTEGER
        );
        CREATE TABLE inbounds (
            id INTEGER PRIMARY KEY,
            remark TEXT, port INTEGER, protocol TEXT, enable INTEGER,
            settings TEXT, stream_settings TEXT
        );
        CREATE TABLE client_inbounds (
            client_id INTEGER,
            inbound_id INTEGER,
            flow_override TEXT,
            created_at INTEGER,
            PRIMARY KEY (client_id, inbound_id)
        );
        CREATE TABLE client_traffics (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            inbound_id INTEGER, enable INTEGER, email TEXT,
            up INTEGER, down INTEGER, expiry_time INTEGER, total INTEGER
        );
        """
    )
    xconn.commit()
    xconn.close()

    src = SERVER_PY_PATH.read_text(encoding="utf-8")
    src = src.replace('DB_PATH = "/etc/asanvpn/asanvpn.db"', f"DB_PATH = {db_path!r}", 1)
    src = src.replace('BACKUP_PATH = "/etc/asanvpn/data.json"', f"BACKUP_PATH = {backup_path!r}", 1)
    src = src.replace('XUI_DB_PATH = "/etc/x-ui/x-ui.db"', f"XUI_DB_PATH = {xui_db_path!r}", 1)
    src = src.replace("sync_thread.start()", "pass", 1)
    src = src.replace('if __name__ == "__main__":\n    run()', "pass", 1)

    ns = {"__file__": str(SERVER_PY_PATH), "__name__": "asanvpn_guard_gemini_test"}
    sys.path.insert(0, str(SERVER_PY_PATH.parent))
    exec(compile(src, str(SERVER_PY_PATH), "exec"), ns)
    return ns, tmp_dir


def _sample_nodes(user_uuid: str = "11111111-2222-3333-4444-555555555555"):
    enc = "mlkem768x25519plus.native.0rtt.TEST_PUBKEY"
    return [
        {
            "remark": "🇫🇷 France - 3XUI",
            "protocol": "vless",
            "server": "85.202.207.115",
            "port": 443,
            "uuid": "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
            "type": "xhttp",
            "security": "reality",
            "panel_id": "panel_3xui_default",
            "panel_priority": 1,
        },
        {
            "remark": "🇦🇱 AL",
            "protocol": "vless",
            "server": "ip5.fadaei.top",
            "port": 14903,
            "uuid": user_uuid,
            "encryption": enc,
            "type": "xhttp",
            "security": "none",
            "path": "/assets",
            "hostHeader": "upload.parsabr.com",
            "mode": "auto",
            "panel_id": "panel_goguard_default",
            "panel_priority": 3,
        },
        {
            "remark": "🇯🇵 JP",
            "protocol": "vless",
            "server": "ip5.fadaei.top",
            "port": 14910,
            "uuid": user_uuid,
            "encryption": enc,
            "type": "xhttp",
            "security": "none",
            "path": "/assets",
            "hostHeader": "upload.parsabr.com",
            "mode": "auto",
            "panel_id": "panel_goguard_default",
            "panel_priority": 3,
        },
        {
            "remark": "🇨🇭 CH",
            "protocol": "vless",
            "server": "ip5.fadaei.top",
            "port": 14904,
            "uuid": user_uuid,
            "encryption": enc,
            "type": "xhttp",
            "security": "none",
            "path": "/assets",
            "hostHeader": "upload.parsabr.com",
            "mode": "auto",
            "panel_id": "panel_goguard_default",
            "panel_priority": 3,
        },
        {
            "remark": "🇩🇪 DE",
            "protocol": "vless",
            "server": "ip5.fadaei.top",
            "port": 14900,
            "uuid": user_uuid,
            "encryption": enc,
            "type": "xhttp",
            "security": "none",
            "path": "/assets",
            "hostHeader": "upload.parsabr.com",
            "mode": "auto",
            "panel_id": "panel_goguard_default",
            "panel_priority": 3,
        },
    ]


class GuardGeminiRoutingTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ns, cls.tmp_dir = _load_server_with_temp_dbs()
        cls.db = cls.ns["db"]
        cls.pqs = cls.ns["pqs"]

    @classmethod
    def tearDownClass(cls):
        try:
            cls.db.conn.close()
        except Exception:
            pass
        cls.ns.clear()
        gc.collect()
        try:
            cls.tmp_dir.cleanup()
        except Exception:
            pass

    def test_option_b_excludes_non_guard_users(self):
        nodes = _sample_nodes("user-guard-uuid")
        user_unlimited = {
            "pin": "99990001",
            "tier": "unlimited",
            "cached_nodes": nodes,  # even if stale GoGuard nodes lingered
            "remote_panel_mappings": {"panel_3xui_default": {"username": "99990001"}},
        }
        res = self.ns["build_gemini_guard_nodes_for_user"](
            user_unlimited,
            [n for n in nodes if n["panel_id"] == "panel_3xui_default"],
            ["panel_3xui_default"],
        )
        self.assertEqual(res, [])

    def test_ranked_guard_nodes_exclude_blocked_and_preserve_pq_encryption(self):
        cache_key = self.ns["GUARD_GEMINI_CACHE_KEY"]
        self.db.put(
            cache_key,
            json.dumps(
                {
                    "tested_at": 9999999999,
                    "blocked_ports": [14903, 14910],
                    "working": [
                        {"port": 14900, "latency_ms": 3100, "ok": True},
                        {"port": 14904, "latency_ms": 3450, "ok": True},
                    ],
                }
            ),
        )
        nodes = _sample_nodes("user-2089538804-uuid")
        user_guard = {
            "pin": "2089538804",
            "tier": "normal",
            "cached_nodes": nodes,
            "remote_panel_mappings": {
                "panel_3xui_default": {"username": "2089538804"},
                "panel_goguard_default": {"username": "2089538804"},
            },
        }
        res = self.ns["build_gemini_guard_nodes_for_user"](
            user_guard,
            nodes,
            ["panel_3xui_default", "panel_goguard_default"],
        )
        self.assertEqual([n["port"] for n in res], [14900, 14904])
        self.assertEqual(res[0]["uuid"], "user-2089538804-uuid")
        self.assertEqual(res[0]["hostHeader"], "upload.parsabr.com")
        self.assertEqual(res[0]["encryption"], "mlkem768x25519plus.native.0rtt.TEST_PUBKEY")
        self.assertEqual(res[0]["latency"], 3100)

    def test_fallback_ranking_without_probe_cache_skips_albania(self):
        cache_key = self.ns["GUARD_GEMINI_CACHE_KEY"]
        self.db.delete(cache_key)
        nodes = _sample_nodes("user-fallback-uuid")
        user_guard = {"pin": "11223344", "tier": "vip", "cached_nodes": nodes}
        res = self.ns["build_gemini_guard_nodes_for_user"](
            user_guard,
            nodes,
            ["panel_3xui_default", "panel_goguard_default"],
        )
        ports = [n["port"] for n in res]
        self.assertNotIn(14903, ports)
        self.assertEqual(ports[0], 14900)  # DE preference comes before CH/JP
        self.assertLess(ports.index(14904), ports.index(14910))

    def test_partial_sync_preserves_untouched_panel_cached_nodes(self):
        panels = [
            {"id": "panel_3xui_default", "name": "3X-UI", "type": "3xui", "priority": 1, "subBaseUrl": "https://x/{subId}"},
            {"id": "panel_goguard_default", "name": "GoGuard", "type": "goguard", "priority": 3},
        ]
        user = {
            "pin": "55667788",
            "tier": "normal",
            "username": "55667788",
            "traffic_total_bytes": 10 * 1024**3,
            "traffic_remaining_bytes": 10 * 1024**3,
            "panel_overrides": ["panel_3xui_default", "panel_goguard_default"],
            "remote_panel_mappings": {
                "panel_goguard_default": {"username": "55667788", "subUrl": "https://guard.example/sub", "panelType": "goguard"}
            },
            "cached_nodes": [n for n in _sample_nodes("gg-uuid-keep") if n["panel_id"] == "panel_goguard_default"],
        }

        def fake_fetch(url, timeout=6):
            if "guard.example" in url:
                raise RuntimeError("transient GoGuard fetch timeout")
            return {"nodes_raw": []}

        self.db.put("__CONFIG_PANELS__", json.dumps(panels))
        try:
            with mock.patch.dict(self.ns, {
                "get_effective_panel_ids_for_user": lambda _u, _p=None: ["panel_3xui_default", "panel_goguard_default"],
                "sync_3xui_sqlite": lambda _u, allow_create=True, force_disable=False: ("sub123", "55667788"),
                "get_3xui_used_bytes_for_user": lambda _u, primary_email="": 0,
                "get_live_3xui_nodes_for_user": lambda _u: [{"remark": "3xui-fr", "protocol": "vless", "server": "85.202.207.115", "port": 443, "uuid": "xui-uuid"}],
                "fetch_subscription_data": fake_fetch,
            }):
                updated = self.ns["sync_user_to_panels"](user, allow_create=True, target_panel_ids={"panel_3xui_default"})
        finally:
            self.db.delete("__CONFIG_PANELS__")

        pids = {n.get("panel_id") for n in updated.get("cached_nodes") or []}
        self.assertIn("panel_3xui_default", pids)
        self.assertIn("panel_goguard_default", pids)

    def test_combined_3xui_and_goguard_delta_quota_deduction(self):
        user_data = {
            "pin": "77889900",
            "traffic_total_bytes": 10 * 1024**3,
            "traffic_remaining_bytes": 10 * 1024**3,
            "expires_at": 0,
            "panel_usage_snapshots": {
                "panel_3xui_default": {"used": 100 * 1024**2, "limit": 10 * 1024**3, "expire": 0},
                "panel_goguard_default": {"used": 50 * 1024**2, "limit": 10 * 1024**3, "expire": 0},
            },
        }
        live_stats = {
            "panel_3xui_default": {"exists": True, "used": 600 * 1024**2, "limit": 10 * 1024**3, "expire": 0},
            "panel_goguard_default": {"exists": True, "used": 250 * 1024**2, "limit": 10 * 1024**3, "expire": 0},
        }
        res = self.pqs.reconcile_user_quota_state(
            user_data,
            ["panel_3xui_default", "panel_goguard_default"],
            live_stats,
            now_ts=1_780_000_000,
        )
        expected_rem = 10 * 1024**3 - (500 + 200) * 1024**2
        self.assertEqual(res["target_remaining"], expected_rem)

    def test_normal_and_vip_always_receive_guard_even_with_custom_override(self):
        nodes = _sample_nodes("user-custom-normal-uuid")
        user_normal = {
            "pin": "3648009832",
            "subscription_tier": "normal",
            "custom_panel_override": True,
            "panel_ids": ["panel_3xui_default", "panel_pasarguard_default"],
            "cached_nodes": nodes,
        }
        res_normal = self.ns["build_gemini_guard_nodes_for_user"](
            user_normal,
            [n for n in nodes if n["panel_id"] == "panel_3xui_default"],
            ["panel_3xui_default", "panel_pasarguard_default"],
        )
        self.assertTrue(len(res_normal) > 0, "Every normal user must get Gemini VIP nodes")
        self.assertNotIn(14903, [n["port"] for n in res_normal])

        user_vip = {
            "pin": "55889911",
            "subscription_tier": "vip",
            "cached_nodes": nodes,
        }
        res_vip = self.ns["build_gemini_guard_nodes_for_user"](user_vip, nodes, ["panel_pasarguard_default"])
        self.assertTrue(len(res_vip) > 0, "Every vip user must get Gemini VIP nodes")

    def test_unlimited_excludes_goguard_from_effective_panels(self):
        panels = [
            {"id": "panel_3xui_default", "autoSync": True, "normalEnabled": True, "unlimitedEnabled": True},
            {"id": "panel_goguard_default", "autoSync": True, "normalEnabled": True, "vipEnabled": True, "unlimitedEnabled": True},
        ]
        user_unl = {
            "pin": "99990002",
            "subscription_tier": "unlimited",
            "custom_panel_override": True,
            "panel_ids": ["panel_3xui_default", "panel_goguard_default"],
        }
        self.assertEqual(self.ns["get_effective_panel_ids_for_user"](user_unl, panels), ["panel_3xui_default"])
        user_unl_auto = {"pin": "99990003", "subscription_tier": "unlimited"}
        self.assertEqual(self.ns["get_effective_panel_ids_for_user"](user_unl_auto, panels), ["panel_3xui_default"])

        # Normal user with unlimited traffic quota (0 total bytes, -1 remaining) MUST stay in 'normal' tier
        user_normal_unlimited_quota = {
            "pin": "3648009832",
            "subscription_tier": "normal",
            "traffic_total_bytes": 0,
            "traffic_remaining_bytes": -1,
            "cached_nodes": _sample_nodes("normal-unl-uuid"),
        }
        self.assertEqual(self.ns["_normalize_subscription_tier"](user_normal_unlimited_quota), "normal")
        self.assertTrue(len(self.ns["build_gemini_guard_nodes_for_user"](user_normal_unlimited_quota, [], ["panel_goguard_default"])) > 0)


if __name__ == "__main__":
    unittest.main()
