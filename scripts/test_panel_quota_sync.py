import os
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "backend", "vps-server"))
import panel_quota_sync as pqs

GB = 1024 ** 3


class PanelQuotaSyncTests(unittest.TestCase):
    def test_initial_sync_uses_lowest_remaining_and_lowest_date_across_panels(self):
        user = {
            "pin": "8014595644",
            "name": "FreeDom",
            "traffic_total_bytes": 100 * GB,
            "traffic_remaining_bytes": 97 * GB,
            "expires_at": 1881308481,
            "active": True,
        }
        assigned = ["panel_3xui_default", "panel_pasarguard_applemarket", "panel_pasarguard_default"]
        live = {
            "panel_pasarguard_applemarket": {
                "exists": True, "username": "FreeDom",
                "limit": 100 * GB, "used": int(2.61 * GB), "expire": 1881308481, "enabled": True,
            },
            "panel_3xui_default": {
                "exists": True, "username": "user_8014595644",
                "limit": 100 * GB, "used": int(0.11 * GB), "expire": 1881250000, "enabled": True,
            },
            "panel_pasarguard_default": {
                "exists": True, "username": "FreeDom",
                "limit": 100 * GB, "used": int(0.01 * GB), "expire": 1881308481, "enabled": True,
            },
        }
        plan = pqs.reconcile_user_quota_state(user, assigned, live, force_min_baseline=True)

        expected_rem = 100 * GB - int(2.61 * GB)
        self.assertEqual(plan["target_remaining"], expected_rem)
        self.assertEqual(plan["target_expire"], 1881250000)
        self.assertTrue(plan["target_active"])
        for pid in assigned:
            act = plan["panel_actions"][pid]
            self.assertEqual(act["desired_expire"], 1881250000)
            self.assertEqual(act["desired_limit"] - act["curr_used"], expected_rem)
            self.assertTrue(act["desired_enabled"])

    def test_zero_remaining_disables_every_panel_and_never_sets_unlimited(self):
        user = {
            "pin": "15188776",
            "name": "Mkhatab",
            "traffic_total_bytes": 10 * GB,
            "traffic_remaining_bytes": 10 * GB,
            "expires_at": 1797005429,
            "active": True,
        }
        assigned = ["panel_3xui_default", "panel_pasarguard_applemarket", "panel_pasarguard_default"]
        live = {
            "panel_3xui_default": {
                "exists": True, "username": "user_15188776",
                "limit": 10 * GB, "used": 0, "expire": 1797005429, "enabled": True,
            },
            "panel_pasarguard_applemarket": {
                "exists": True, "username": "Mkhtab",
                "limit": 10 * GB, "used": 10 * 1024 * 1024, "expire": 1797005429, "enabled": True,
            },
            "panel_pasarguard_default": {
                "exists": True, "username": "Mkhatab",
                "limit": 10 * GB, "used": 10 * GB + 20 * 1024 * 1024, "expire": 1797005429, "enabled": True,
            },
        }
        plan = pqs.reconcile_user_quota_state(user, assigned, live, force_min_baseline=True)

        self.assertEqual(plan["target_remaining"], 0)
        self.assertFalse(plan["target_active"])
        for pid in assigned:
            act = plan["panel_actions"][pid]
            self.assertFalse(act["desired_enabled"])
            self.assertGreater(act["desired_limit"], 0, "Must never send limit=0 (unlimited) when quota is 0")

    def test_missing_panel_account_is_marked_for_creation_with_exact_remaining_quota(self):
        user = {
            "pin": "9988776655",
            "name": "Ali",
            "traffic_total_bytes": 50 * GB,
            "traffic_remaining_bytes": 40 * GB,
            "expires_at": 1800000000,
            "active": True,
        }
        assigned = ["panel_3xui_default", "panel_pasarguard_applemarket", "panel_pasarguard_default"]
        live = {
            "panel_3xui_default": {
                "exists": True, "username": "user_9988776655",
                "limit": 50 * GB, "used": 10 * GB, "expire": 1800000000, "enabled": True,
            },
            "panel_pasarguard_applemarket": {
                "exists": True, "username": "Ali",
                "limit": 50 * GB, "used": 20 * GB, "expire": 1800000000, "enabled": True,
            },
            # Missing on panel_pasarguard_default!
        }
        plan = pqs.reconcile_user_quota_state(user, assigned, live, force_min_baseline=True)

        self.assertEqual(plan["target_remaining"], 30 * GB)
        missing_act = plan["panel_actions"]["panel_pasarguard_default"]
        self.assertTrue(missing_act["needs_create"])
        self.assertEqual(missing_act["desired_limit"], 30 * GB)
        self.assertEqual(missing_act["desired_expire"], 1800000000)
        self.assertTrue(missing_act["desired_enabled"])

    def test_10min_delta_sync_propagates_latest_panel_usage_to_all_other_panels(self):
        # User previously synced to 30 GB remaining across all 3 panels
        user = {
            "pin": "36329986",
            "name": "Telegram @93795023",
            "traffic_total_bytes": 105 * GB,
            "traffic_remaining_bytes": 30 * GB,
            "expires_at": 1799611439,
            "active": True,
            "panel_usage_snapshots": {
                "panel_3xui_default": {"used": 75 * GB, "limit": 105 * GB, "expire": 1799611439},
                "panel_pasarguard_applemarket": {"used": 10 * GB, "limit": 40 * GB, "expire": 1799611439},
                "panel_pasarguard_default": {"used": 2 * GB, "limit": 32 * GB, "expire": 1799611439},
            },
        }
        assigned = ["panel_3xui_default", "panel_pasarguard_applemarket", "panel_pasarguard_default"]
        # Over the last 10 minutes, user connected to AppleMarket and used +4 GB
        live = {
            "panel_3xui_default": {
                "exists": True, "username": "telegram93795023_329986",
                "limit": 105 * GB, "used": 75 * GB, "expire": 1799611439, "enabled": True,
            },
            "panel_pasarguard_applemarket": {
                "exists": True, "username": "user_36329986",
                "limit": 40 * GB, "used": 14 * GB, "expire": 1799611439, "enabled": True,
            },
            "panel_pasarguard_default": {
                "exists": True, "username": "telegram93795023_329986",
                "limit": 32 * GB, "used": 2 * GB, "expire": 1799611439, "enabled": True,
            },
        }
        plan = pqs.reconcile_user_quota_state(user, assigned, live, force_min_baseline=False)

        self.assertEqual(plan["target_remaining"], 26 * GB)
        self.assertEqual(plan["panel_actions"]["panel_3xui_default"]["desired_limit"], 101 * GB)
        self.assertEqual(plan["panel_actions"]["panel_pasarguard_default"]["desired_limit"], 28 * GB)
        # AppleMarket already has 14 + 26 = 40 GB -> no update needed there!
        self.assertFalse(plan["panel_actions"]["panel_pasarguard_applemarket"]["needs_update"])
        self.assertTrue(plan["panel_actions"]["panel_3xui_default"]["needs_update"])
        self.assertTrue(plan["panel_actions"]["panel_pasarguard_default"]["needs_update"])

    def test_strict_pin_matching_prevents_same_telegram_name_collision(self):
        user_a = {
            "pin": "8257138940",
            "name": "Telegram @93795023",
            "remote_panel_mappings": {"panel_3xui_default": {"username": "telegram93795023_138940"}},
        }
        xui_map = {
            "telegram93795023_329986": {"username": "telegram93795023_329986", "used": 32 * GB, "limit": 105 * GB},
            "telegram93795023_138940": {"username": "telegram93795023_138940", "used": 0, "limit": 10 * GB},
        }
        matched = pqs.match_user_in_panel_map(user_a, "panel_3xui_default", xui_map)
        self.assertIsNotNone(matched)
        self.assertEqual(matched["username"], "telegram93795023_138940")
        self.assertEqual(matched["used"], 0)

    def test_cross_pin_8_to_10_digit_mapped_username_is_rejected(self):
        panel_map = {
            "user_8014595644": {"exists": True, "username": "user_8014595644", "used": 3 * GB, "limit": 100 * GB, "expire": 1800000000, "enabled": True},
            "user_90434718": {"exists": True, "username": "user_90434718", "used": 1 * GB, "limit": 120 * GB, "expire": 1800000000, "enabled": True},
        }
        u_clone_10 = {"pin": "9842190572", "remote_panel_mappings": {"panel_3xui_default": {"username": "user_8014595644"}}}
        u_clone_8 = {"pin": "4602557475", "remote_panel_mappings": {"panel_3xui_default": {"username": "user_90434718"}}}
        self.assertIsNone(pqs.match_user_in_panel_map(u_clone_10, "panel_3xui_default", panel_map))
        self.assertIsNone(pqs.match_user_in_panel_map(u_clone_8, "panel_3xui_default", panel_map))

    def test_pasarguard_group_ids_never_empty_even_with_broken_leading_users_or_api_timeout(self):
        panel_pg = {
            "id": "panel_pasarguard_default",
            "url": "https://irtun.darklink.ir",
            "subBaseUrl": "https://irsub.trafficfast.ir:9090",
        }
        # Leading users with group_ids=[] must be ignored in favor of majority healthy [1, 2, 3, 6]
        sampled = [
            {"username": "broken1", "group_ids": []},
            {"username": "broken2", "group_ids": []},
            {"username": "broken3", "group_ids": []},
            {"username": "broken4", "group_ids": []},
            {"username": "broken5", "group_ids": []},
            {"username": "ok1", "group_ids": [1, 2, 3, 6]},
            {"username": "ok2", "group_ids": [1, 2, 3, 6]},
        ]
        self.assertEqual(pqs.choose_pasarguard_default_group_ids(panel_pg, sampled), [1, 2, 3, 6])
        # Even if upstream API timed out (empty sample), fallback prevents empty groups
        self.assertEqual(pqs.choose_pasarguard_default_group_ids(panel_pg, []), [1, 2, 3, 6])
        self.assertEqual(
            pqs.choose_pasarguard_default_group_ids({"id": "panel_pasarguard_applemarket"}, []),
            [4],
        )

    def test_connect_endpoint_reports_expired_and_traffic_exhausted_before_disabled(self):
        server_path = os.path.join(os.path.dirname(__file__), "..", "backend", "vps-server", "server.py")
        with open(server_path, "r", encoding="utf-8") as f:
            src = f.read()
        connect_src = src[src.index('if path == "/api/v1/connect":'):]
        idx_exp = connect_src.find('"status": "expired"')
        idx_trf = connect_src.find('"status": "traffic_exhausted"')
        idx_dis = connect_src.find('"status": "disabled"')
        self.assertTrue(idx_exp != -1 and idx_trf != -1 and idx_dis != -1)
        self.assertLess(idx_exp, idx_dis, "Expired check must run before disabled check")
        self.assertLess(idx_trf, idx_dis, "Traffic exhausted check must run before disabled check")

    def test_reconcile_user_devices_cleans_synthetic_and_prunes_stale(self):
        import re
        server_path = os.path.join(os.path.dirname(__file__), "..", "backend", "vps-server", "server.py")
        with open(server_path, "r", encoding="utf-8") as f:
            src = f.read()
        ns = {"re": re}
        start = src.index("_SYNTHETIC_TEST_DEVICE_RE =")
        end = src.index("class RequestHandler(")
        exec(src[start:end], ns)
        reconcile = ns["reconcile_user_devices"]

        now = 1_800_000_000
        # 1. User with max_devices=10 polluted with synthetic test IDs allows new real phone
        user = {
            "max_devices": 10,
            "devices": [
                "340f058cd4f7278f", "0e84f3df53c2aaa3", "test-inspect", "fc2a447c22ef558d",
                "test", "sync_test", "debug_device_36329986", "test_verification", "test_script", "test-emu"
            ],
        }
        allowed, max_dev, mutated = reconcile(user, "new_real_phone_1234", now)
        self.assertTrue(allowed)
        self.assertEqual(max_dev, 10)
        self.assertTrue(mutated)
        self.assertEqual(
            user["devices"],
            ["340f058cd4f7278f", "0e84f3df53c2aaa3", "fc2a447c22ef558d", "new_real_phone_1234"],
        )

        # 2. Synthetic test ID connecting does NOT consume a real device slot
        allowed_test, _, _ = reconcile(user, "test-probe-99", now)
        self.assertTrue(allowed_test)
        self.assertEqual(len(user["devices"]), 4)

        # 3. Stale device (>30 days inactive) is pruned when a new device connects at capacity
        user2 = {
            "max_devices": 2,
            "devices": ["old_phone_a", "active_phone_b"],
            "device_last_seen": {
                "old_phone_a": now - (35 * 86400),
                "active_phone_b": now - 3600,
            },
        }
        allowed2, _, _ = reconcile(user2, "new_phone_c", now)
        self.assertTrue(allowed2)
        self.assertEqual(user2["devices"], ["active_phone_b", "new_phone_c"])

        # 4. Active full capacity rejects genuinely new device
        allowed3, max3, _ = reconcile(user2, "extra_phone_d", now)
        self.assertFalse(allowed3)
        self.assertEqual(max3, 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
