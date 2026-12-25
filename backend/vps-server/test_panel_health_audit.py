import json
import os
import sys
import tempfile
import unittest
import urllib.error
from io import BytesIO
from unittest.mock import MagicMock, patch

sys.path.insert(0, os.path.dirname(__file__))

import server


class _FakeHttpResponse:
    def __init__(self, status: int, body_obj):
        self.status = status
        self._body = json.dumps(body_obj).encode("utf-8")

    def read(self):
        return self._body

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        return False


class _MemDb:
    def __init__(self, initial=None):
        self.store = dict(initial or {})

    def get(self, key):
        return self.store.get(key)

    def put(self, key, value, sync_3xui=False):
        self.store[key] = value

    def delete(self, key):
        self.store.pop(key, None)

    def get_all_full_users(self):
        out = []
        for k, v in self.store.items():
            if k.startswith("__") or k == "apk_meta":
                continue
            try:
                u = json.loads(v) if isinstance(v, str) else dict(v)
                u["pin"] = str(u.get("pin") or k)
                out.append(u)
            except Exception:
                pass
        return out

    def dump_to_backup_file(self):
        pass


class PanelHealthAuditTests(unittest.TestCase):
    def setUp(self):
        self.panels = [
            {
                "id": "panel_3xui_default",
                "name": "3X-UI",
                "type": "3xui",
                "priority": 1,
                "normalEnabled": True,
                "vipEnabled": False,
                "unlimitedEnabled": True,
                "autoSync": True,
            },
            {
                "id": "panel_rebecca_default",
                "name": "Rebecca",
                "type": "rebecca",
                "url": "https://ultra.starzio.ir",
                "apiKey": "rk_test",
                "priority": 1,
                "normalEnabled": True,
                "vipEnabled": True,
                "unlimitedEnabled": False,
                "autoSync": True,
            },
            {
                "id": "panel_solidlayer_default",
                "name": "SolidLayer",
                "type": "solidlayer",
                "url": "https://app.solidlayerco.com",
                "apiKey": "sl_test",
                "priority": 2,
                "normalEnabled": True,
                "vipEnabled": True,
                "unlimitedEnabled": False,
                "autoSync": True,
            },
            {
                "id": "panel_goguard_default",
                "name": "GoGuard",
                "type": "goguard",
                "url": "https://gg.example.com",
                "apiKey": "gg_test",
                "priority": 3,
                "normalEnabled": True,
                "vipEnabled": True,
                "unlimitedEnabled": False,
                "autoSync": True,
            },
        ]

    def test_panels_version_bumps_monotonically(self):
        mem = _MemDb()
        with patch.object(server, "db", mem):
            self.assertEqual(server.get_panels_version(), 1)
            v1 = server.bump_panels_version()
            v2 = server.bump_panels_version()
            self.assertGreater(v1, 1)
            self.assertGreater(v2, v1)
            self.assertEqual(server.get_panels_version(), v2)

    def test_stale_node_retention_within_and_after_30_minutes(self):
        now = 1_750_000_000
        user = {}
        fresh = [{"protocol": "vless", "remark": "DE-1", "server": "1.2.3.4", "port": 443}]
        nodes_1, stale_1 = server._apply_stale_node_retention(
            user, "panel_rebecca_default", "Rebecca", 1, fresh, "", now
        )
        self.assertFalse(stale_1)
        self.assertEqual(len(nodes_1), 1)
        self.assertTrue(user["panel_fetch_status"]["panel_rebecca_default"]["ok"])

        # Within 30 minutes (e.g. +20m): retain cached node and apply updated priority
        nodes_2, stale_2 = server._apply_stale_node_retention(
            user, "panel_rebecca_default", "Rebecca Renamed", 2, [], "fetch_error", now + 1200
        )
        self.assertTrue(stale_2)
        self.assertEqual(len(nodes_2), 1)
        self.assertEqual(nodes_2[0]["panel_priority"], 2)
        self.assertEqual(nodes_2[0]["panel_name"], "Rebecca Renamed")
        self.assertTrue(user["panel_fetch_status"]["panel_rebecca_default"]["stale"])

        # Past 30 minutes (+31m): expire stale cache
        nodes_3, stale_3 = server._apply_stale_node_retention(
            user, "panel_rebecca_default", "Rebecca Renamed", 2, [], "fetch_error", now + 1860
        )
        self.assertFalse(stale_3)
        self.assertEqual(nodes_3, [])
        self.assertEqual(user["panel_fetch_status"]["panel_rebecca_default"]["reason"], "fetch_error")

    def test_goguard_solidlayer_409_recovery_syncs_with_put(self):
        panel = self.panels[2]  # solidlayer
        user_data = {
            "pin": "2089538804",
            "name": "tg_2089538804",
            "active": True,
            "traffic_total_bytes": 10 * 1024**3,
            "traffic_remaining_bytes": 5 * 1024**3,
            "subscription_tier": "normal",
        }
        calls = []

        def fake_urlopen(req, timeout=8, context=None):
            method = req.get_method()
            calls.append((method, req.full_url, req.data))
            if method == "POST" and req.full_url.endswith("/api/subscriptions"):
                raise urllib.error.HTTPError(
                    req.full_url, 409, "Conflict", hdrs=None, fp=BytesIO(b'{"detail":"already exists"}')
                )
            if method == "PUT" and req.full_url.endswith("/api/subscriptions"):
                return _FakeHttpResponse(200, {"ok": True})
            return _FakeHttpResponse(200, {})

        with patch.object(server, "fetch_goguard_raw_items") as mock_list, patch.object(
            server.urllib.request, "urlopen", side_effect=fake_urlopen
        ):
            # Initial pre-POST list misses, post-409 conflict list finds existing account by PIN in note
            mock_list.side_effect = [
                [],
                [
                    {
                        "username": "legacy_user_x",
                        "note": "AsanVPN:2089538804",
                        "subscription_link": "https://app.solidlayerco.com/sub/abc",
                        "total_usage": 1024,
                        "enabled": True,
                    }
                ],
            ]
            sub_url, uname, used = server.sync_goguard_user(
                panel, user_data, "tg_2089538804", "2089538804", 10 * 1024**3, 1_900_000_000, allow_create=True
            )
            self.assertEqual(sub_url, "https://app.solidlayerco.com/sub/abc")
            self.assertEqual(uname, "legacy_user_x")
            self.assertEqual(used, 1024)
            put_calls = [c for c in calls if c[0] == "PUT"]
            self.assertEqual(len(put_calls), 1)
            put_body = json.loads(put_calls[0][2].decode("utf-8"))
            self.assertEqual(put_body["usernames"], ["legacy_user_x"])

    def test_audit_respects_custom_panel_override_and_tier_rules(self):
        now = 1_750_000_000
        u_override = {
            "pin": "7060944516",
            "name": "LockedUser",
            "active": True,
            "subscription_tier": "normal",
            "custom_panel_override": True,
            "panel_ids": ["panel_3xui_default"],
            "expires_at": now + 86400 * 10,
            "traffic_total_bytes": 0,
            "traffic_remaining_bytes": -1,
            "remote_panel_mappings": {"panel_3xui_default": {"username": "u_lock", "subUrl": "https://x/sub/1"}},
            "cached_nodes": [{"panel_id": "panel_3xui_default", "remark": "X1"}],
        }
        u_unlim = {
            "pin": "8014595644",
            "name": "UnlimUser",
            "active": True,
            "subscription_tier": "unlimited",
            "custom_panel_override": False,
            "expires_at": now + 86400 * 10,
            "traffic_total_bytes": 0,
            "traffic_remaining_bytes": -1,
            "remote_panel_mappings": {"panel_3xui_default": {"username": "u_unlim", "subUrl": "https://x/sub/2"}},
            "cached_nodes": [{"panel_id": "panel_3xui_default", "remark": "X2"}],
        }
        u_normal_missing = {
            "pin": "2089538804",
            "name": "NormalUser",
            "active": True,
            "subscription_tier": "normal",
            "custom_panel_override": False,
            "expires_at": now + 86400 * 10,
            "traffic_total_bytes": 0,
            "traffic_remaining_bytes": -1,
            "remote_panel_mappings": {},
            "cached_nodes": [],
        }
        mem = _MemDb({
            "__CONFIG_PANELS__": json.dumps(self.panels),
            u_override["pin"]: json.dumps(u_override),
            u_unlim["pin"]: json.dumps(u_unlim),
            u_normal_missing["pin"]: json.dumps(u_normal_missing),
        })
        healed_targets = []

        def fake_sync(u_obj, target_panel_ids=None, allow_create=False):
            healed_targets.append((u_obj["pin"], list(target_panel_ids or []), allow_create))
            return u_obj

        with patch.object(server, "db", mem), patch.object(server, "sync_user_to_panels", side_effect=fake_sync), patch.object(
            server, "maybe_send_admin_panel_alert"
        ):
            cov = server.audit_and_heal_panel_coverage(
                panels=self.panels, target_panel_id="panel_rebecca_default", attempt_heal=True, trigger_alert=False, now_ts=now
            )
            rb_cov = cov["panels"]["panel_rebecca_default"]
            self.assertEqual(rb_cov["eligible_count"], 1)
            self.assertEqual(rb_cov["missing_count"], 1)
            self.assertEqual(rb_cov["missing_users"][0]["pin"], "2089538804")
            self.assertEqual(healed_targets, [("2089538804", ["panel_rebecca_default"], True)])

    def test_telegram_alert_thresholds_cooldown_and_recovery(self):
        mem = _MemDb()
        sent_msgs = []
        now = 1_750_000_000

        with patch.object(server, "db", mem), patch.object(
            server, "_send_telegram_admin_message", side_effect=lambda txt: (sent_msgs.append(txt), True)[1]
        ):
            # 1 missing user for < 15 min -> NO alert
            cov_single_fresh = {
                "panels": {
                    "panel_rebecca_default": {
                        "panel_name": "Rebecca",
                        "eligible_count": 10,
                        "healthy_count": 9,
                        "stale_count": 0,
                        "missing_users": [{"pin": "2089538804", "name": "U1", "reason": "empty_sub"}],
                        "last_missing_since": now - 300,
                    }
                }
            }
            server.maybe_send_admin_panel_alert(cov_single_fresh, now_ts=now)
            self.assertEqual(len(sent_msgs), 0)

            # 1 missing user for >= 15 min -> ALERT sent
            cov_single_old = {
                "panels": {
                    "panel_rebecca_default": {
                        "panel_name": "Rebecca",
                        "eligible_count": 10,
                        "healthy_count": 9,
                        "stale_count": 0,
                        "missing_users": [{"pin": "2089538804", "name": "U1", "reason": "empty_sub"}],
                        "last_missing_since": now - 950,
                    }
                }
            }
            server.maybe_send_admin_panel_alert(cov_single_old, now_ts=now)
            self.assertEqual(len(sent_msgs), 1)
            self.assertIn("هشدار پوشش پنل", sent_msgs[0])

            # Repeated within 30-min cooldown -> suppressed
            cov_two_users = {
                "panels": {
                    "panel_rebecca_default": {
                        "panel_name": "Rebecca",
                        "eligible_count": 10,
                        "healthy_count": 8,
                        "stale_count": 0,
                        "missing_users": [
                            {"pin": "2089538804", "name": "U1", "reason": "empty_sub"},
                            {"pin": "1111222233", "name": "U2", "reason": "missing_mapping"},
                        ],
                        "last_missing_since": now - 950,
                    }
                }
            }
            server.maybe_send_admin_panel_alert(cov_two_users, now_ts=now + 600)
            self.assertEqual(len(sent_msgs), 1)

            # Past 30-min cooldown -> ALERT sent again
            server.maybe_send_admin_panel_alert(cov_two_users, now_ts=now + 1900)
            self.assertEqual(len(sent_msgs), 2)

            # Recovery -> "✅ رفع شد" sent
            cov_ok = {
                "panels": {
                    "panel_rebecca_default": {
                        "panel_name": "Rebecca",
                        "eligible_count": 10,
                        "healthy_count": 10,
                        "stale_count": 0,
                        "missing_users": [],
                        "last_missing_since": None,
                    }
                }
            }
            server.maybe_send_admin_panel_alert(cov_ok, now_ts=now + 2000)
            self.assertEqual(len(sent_msgs), 3)
            self.assertIn("رفع شد", sent_msgs[2])

    def test_merge_xui_comment_preserves_notes_and_adds_full_pin(self):
        self.assertEqual(server.merge_xui_comment("", "AsanVPN:22858950"), "AsanVPN:22858950")
        self.assertEqual(
            server.merge_xui_comment("VIP owner", "AsanVPN:22858950"),
            "VIP owner | AsanVPN:22858950",
        )
        # Idempotent when tag already present
        self.assertEqual(
            server.merge_xui_comment("VIP owner | AsanVPN:22858950", "AsanVPN:22858950"),
            "VIP owner | AsanVPN:22858950",
        )
        # Enriches existing tag with tg id without duplicating
        self.assertEqual(
            server.merge_xui_comment("AsanVPN:22858950", "AsanVPN:22858950;tg:12345"),
            "AsanVPN:22858950;tg:12345",
        )


if __name__ == "__main__":
    unittest.main()
