import pathlib
import re
import unittest

SERVER_PY = pathlib.Path(__file__).with_name("server.py").read_text(encoding="utf-8")


def _load_sync_helpers():
    """Extract and exec the pure sync-matching helpers from server.py without booting HTTP/SQLite."""
    import threading
    ns = {"re": re, "threading": threading}
    start = SERVER_PY.index("_SYNC_PANELS_LOCK = threading.Lock()")
    end = SERVER_PY.index("# ==========================================\n# 3X-UI LOCAL SQLITE SYNCHRONIZATION")
    exec(SERVER_PY[start:end], ns)
    return ns


H = _load_sync_helpers()


class PanelSyncDedupTests(unittest.TestCase):
    def test_strip_shadow_suffix_prevents_recursive_manglings(self):
        self.assertEqual(H["strip_shadow_suffix"]("FreeDom_vip_833132"), "FreeDom_vip")
        self.assertEqual(H["strip_shadow_suffix"]("FreeDom_vip_83_895506"), "FreeDom_vip_83")
        self.assertEqual(H["strip_shadow_suffix"]("FreeDom_vip_833132_895506"), "FreeDom_vip")
        self.assertEqual(H["normalize_sync_stem"]("FreeDom vip"), "freedom_vip")
        self.assertEqual(H["normalize_sync_stem"]("FreeDom_vip_833132"), "freedom_vip")

    def test_is_shadow_panel_username(self):
        self.assertTrue(H["is_shadow_panel_username"]("FreeDom_vip_833132"))
        self.assertTrue(H["is_shadow_panel_username"]("user_2376833132"))
        self.assertTrue(H["is_shadow_panel_username"]("FreeDom_vip_83_89550"))  # 20-char PasarGuard truncated
        self.assertTrue(H["is_shadow_panel_username"]("alice", "AsanVPN:1234567890"))
        self.assertFalse(H["is_shadow_panel_username"]("alice"))
        self.assertFalse(H["is_shadow_panel_username"]("ali_1234"))  # not a 6-digit pin suffix

    def test_dedupe_remote_users_collapses_4_inbounds(self):
        rem = [
            {"username": "FreeDom_vip_833132", "used_traffic": 0, "data_limit": 1000, "expire": 0, "status": "disabled"},
            {"username": "freedom_vip_833132", "used_traffic": 500, "data_limit": 1000, "expire": 1799000000, "status": "active", "subUrl": "https://x/sub/abcdef123456"},
            {"username": "FreeDom_vip_833132", "used_traffic": 200, "data_limit": 1000, "expire": 0, "status": "active"},
            {"username": "FreeDom_vip_833132", "used_traffic": 0, "data_limit": 1000, "expire": 0, "status": "active"},
        ]
        deduped = H["dedupe_remote_users"](rem)
        self.assertEqual(len(deduped), 1)
        self.assertEqual(deduped[0]["used_traffic"], 500)
        self.assertEqual(deduped[0]["expire"], 1799000000)
        self.assertEqual(deduped[0]["status"], "active")
        self.assertEqual(deduped[0]["subUrl"], "https://x/sub/abcdef123456")

    def test_match_freedom_vip_with_space_against_6digit_suffix(self):
        user_by_pin = {
            "2376833132": {
                "pin": "2376833132",
                "name": "FreeDom vip",
                "created_at": 1795354440,
                "remote_panel_mappings": {
                    "panel_goguard_default": {"username": "user_2376833132", "subUrl": "https://g/e44fdcd76c99f55a357db90f4b610ed0"}
                },
            }
        }
        ru = {"username": "FreeDom_vip_833132", "note": "", "subUrl": "https://95.182.87.115:2016/xx/1234"}
        matched = H["match_remote_user_to_arvan"](ru, "panel_3xui_default", user_by_pin)
        self.assertIsNotNone(matched)
        self.assertEqual(matched["pin"], "2376833132")

    def test_match_20char_pasarguard_truncated_username(self):
        user_by_pin = {
            "8560951258": {
                "pin": "8560951258",
                "name": "FreeDom_vip_83_895506",
                "created_at": 1795477460,
                "remote_panel_mappings": {},
            }
        }
        # Note 8560951258[-6:] == 951258; if generated with [:13]_951258 -> 20 chars, or if truncated 20 chars FreeDom_vip_83_89550
        user_by_pin["2252895506"] = {
            "pin": "2252895506",
            "name": "FreeDom_vip_83",
            "created_at": 1795358830,
            "remote_panel_mappings": {},
        }
        ru = {"username": "FreeDom_vip_83_89550", "note": ""}
        matched = H["match_remote_user_to_arvan"](ru, "panel_pasarguard_default", user_by_pin)
        self.assertIsNotNone(matched)
        self.assertEqual(matched["pin"], "2252895506")

    def test_no_substring_cross_user_hijack(self):
        user_by_pin = {
            "1111111111": {"pin": "1111111111", "name": "ali_vpn_vip", "remote_panel_mappings": {}},
        }
        ru = {"username": "ali_vpn", "note": ""}
        matched = H["match_remote_user_to_arvan"](ru, "panel_pasarguard_default", user_by_pin)
        self.assertIsNone(matched)

    def test_match_oldest_when_duplicate_stems_share_suffix(self):
        user_by_pin = {
            "9999833132": {"pin": "9999833132", "name": "FreeDom vip", "created_at": 2000, "remote_panel_mappings": {}},
            "2376833132": {"pin": "2376833132", "name": "FreeDom vip", "created_at": 1000, "remote_panel_mappings": {}},
        }
        ru = {"username": "FreeDom_vip_833132", "note": ""}
        matched = H["match_remote_user_to_arvan"](ru, "panel_3xui_default", user_by_pin)
        self.assertIsNotNone(matched)
        self.assertEqual(matched["pin"], "2376833132")

    def test_foreign_shadow_and_system_garbage_detection(self):
        self.assertTrue(H["is_shadow_panel_username"]("user_801459564_190572"))
        self.assertTrue(H["is_shadow_panel_username"]("user_APP_UPDATE_VERS"))
        self.assertFalse(H["is_foreign_shadow_name"]("user_90434718", "90434718"))
        self.assertTrue(H["is_foreign_shadow_name"]("user_8014595644", "9842190572"))
        self.assertTrue(H["is_foreign_shadow_name"]("user_APP_UPDATE_VERS", "3927906296"))
        self.assertFalse(H["is_foreign_shadow_name"]("FreeDom", "8014595644"))
        self.assertFalse(H["is_foreign_shadow_name"]("mom", "33438704"))

    def test_fetch_goguard_raw_items_paginates_all_pages(self):
        import io, json
        from unittest.mock import patch
        # Extract fetch_goguard_raw_items & safe_int into a namespace
        ns = {"re": re, "json": json, "logging": __import__("logging"), "urllib": __import__("urllib.request"), "INSECURE_SSL_CTX": None}
        exec("def safe_int(v, d=0):\n  try: return int(v or 0)\n  except: return d\n", ns)
        s = SERVER_PY.index("def fetch_goguard_raw_items(")
        e = SERVER_PY.index("def fetch_goguard_remote_users(")
        exec(SERVER_PY[s:e], ns)

        pages_called = []
        def fake_urlopen(req, timeout=8, context=None):
            url = req.full_url
            pg = int(url.split("page=")[1].split("&")[0])
            pages_called.append(pg)
            start_i = (pg - 1) * 100
            end_i = min(235, start_i + 100)
            items = [{"username": f"u_{i}"} for i in range(start_i, end_i)]
            payload = json.dumps({"items": items, "total": 235, "page": pg, "limit": 100}).encode("utf-8")
            cm = __import__("unittest.mock").mock.MagicMock()
            cm.__enter__.return_value = cm
            cm.status = 200
            cm.read.return_value = payload
            return cm

        with patch("urllib.request.urlopen", side_effect=fake_urlopen):
            res = ns["fetch_goguard_raw_items"]("https://core.example", "k")
        self.assertEqual(pages_called, [1, 2, 3])
        self.assertEqual(len(res), 235)
        self.assertEqual(res[0]["username"], "u_0")
        self.assertEqual(res[-1]["username"], "u_234")

    def test_canonical_username_rules_and_limits(self):
        b = H["build_canonical_username"]
        cre = H["CANONICAL_UNAME_RE"]

        # Telegram always mints tg_<pin> regardless of display label
        self.assertEqual(b("7053923325", "Telegram @93795023", source="telegram"), "tg_7053923325")
        self.assertEqual(b("36329986", "Test TG @93795023 - Ali", source="telegram"), "tg_36329986")
        self.assertEqual(b("8257138940", "", source="telegram"), "tg_8257138940")

        # Latin admin inputs get clean slug trimmed so total <= 20 chars
        self.assertEqual(b("8014595644", "FreeDom", source="admin"), "freedom_8014595644")
        long_latin = b("8014595644", "FreeDomSuperLongNameVIP", source="admin")
        self.assertLessEqual(len(long_latin), 20)
        self.assertTrue(cre.fullmatch(long_latin))

        # 8-digit PIN allows up to 11 prefix chars, total still <= 20
        u8 = b("12345678", "freedomvip123", source="admin")
        self.assertEqual(len(u8), 20)
        self.assertTrue(cre.fullmatch(u8))

        # Non-Latin, empty, leading digit, and reserved prefixes fall back to u_<pin>
        self.assertEqual(b("8014595644", "علی رضایی", source="admin"), "u_8014595644")
        self.assertEqual(b("8014595644", "", source="admin"), "u_8014595644")
        self.assertEqual(b("8014595644", "3dvpn", source="admin"), "u_8014595644")
        self.assertEqual(b("8014595644", "telegram93795023", source="admin"), "tg_8014595644")
        self.assertEqual(b("8014595644", "user_admin", source="admin"), "u_8014595644")

        # Idempotent when passed canonical name
        self.assertEqual(b("7053923325", "tg_7053923325", source="telegram"), "tg_7053923325")
        self.assertEqual(b("8014595644", "freedom_8014595644", source="admin"), "freedom_8014595644")

    def test_canonical_username_10000_pins_collision_free(self):
        b = H["build_canonical_username"]
        cre = H["CANONICAL_UNAME_RE"]
        seen = set()
        for i in range(10000):
            pin = str(1000000000 + i * 7919)
            u = b(pin, "Telegram @93795023", source="telegram")
            self.assertLessEqual(len(u), 20)
            self.assertIsNotNone(cre.fullmatch(u))
            seen.add(u)
        self.assertEqual(len(seen), 10000)

    def test_resolve_panel_username_option_a_and_canonical_match(self):
        resolve = H["resolve_panel_username"]
        note = H["build_panel_note"]
        match = H["match_remote_user_to_arvan"]

        # Grandfathered Option A user keeps existing per-panel mapped username untouched
        legacy_user = {
            "pin": "7053923325",
            "name": "Telegram @93795023",
            "telegram_id": "93795023",
            "remote_panel_mappings": {
                "panel_goguard_default": {"username": "user_7053923325", "subUrl": "https://g/1"},
                "panel_pasarguard_default": {"username": "telegram93795023_923", "subUrl": "https://p/1"},
            },
        }
        self.assertEqual(resolve(legacy_user, "panel_goguard_default"), "user_7053923325")
        self.assertEqual(resolve(legacy_user, "panel_pasarguard_default"), "telegram93795023_923")
        # New unmapped panel for the same user gets canonical tg_<pin>
        self.assertEqual(resolve(legacy_user, "panel_new_xui"), "tg_7053923325")
        self.assertEqual(note(legacy_user), "AsanVPN:7053923325;tg:93795023")

        # New canonical user gets identical username on every panel and matches via Tier 2b
        canon_user = {"pin": "7053923325", "name": "tg_7053923325", "telegram_id": "93795023", "remote_panel_mappings": {}}
        self.assertEqual(resolve(canon_user, "panel_3xui_default"), "tg_7053923325")
        self.assertEqual(resolve(canon_user, "panel_pasarguard_default"), "tg_7053923325")
        self.assertEqual(resolve(canon_user, "panel_goguard_default"), "tg_7053923325")
        matched = match({"username": "tg_7053923325", "note": ""}, "panel_goguard_default", {"7053923325": canon_user})
        self.assertIsNotNone(matched)
        self.assertEqual(matched["pin"], "7053923325")

    def test_option1_assign_no_create_and_deassign_disables_in_place(self):
        import json, sys, types
        from unittest.mock import patch
        # Load sync_user_to_panels in an isolated namespace with stubbed db & helpers
        panels = [
            {"id": "panel_3xui_default", "name": "3XUI", "type": "3xui", "priority": 1},
            {"id": "panel_pasarguard_default", "name": "PG", "type": "pasarguard", "priority": 2},
            {"id": "panel_goguard_default", "name": "GG", "type": "goguard", "priority": 3},
        ]
        class FakeDB:
            def get(self, k):
                return json.dumps(panels) if k == "__CONFIG_PANELS__" else None
        ns = {
            "json": json,
            "time": __import__("time"),
            "logging": __import__("logging"),
            "db": FakeDB(),
            "DEFAULT_INITIAL_PANELS": panels,
            "resolve_panel_username": H["resolve_panel_username"],
            "pqs": __import__("importlib.util").util.module_from_spec(
                __import__("importlib.util").util.spec_from_file_location(
                    "panel_quota_sync",
                    str(pathlib.Path(__file__).with_name("panel_quota_sync.py")),
                )
            ),
            "safe_int": lambda v, d=0: int(v or 0),
            "get_3xui_used_bytes_for_user": lambda u, primary_email=None: 0,
            "fetch_subscription_data": lambda u, timeout=6: {"nodes_raw": []},
            "parse_raw_proxy_link": lambda *a, **kw: None,
            "get_live_3xui_nodes_for_user": lambda u: [],
        }
        # Load pqs properly
        spec = __import__("importlib.util").util.spec_from_file_location(
            "panel_quota_sync",
            str(pathlib.Path(__file__).with_name("panel_quota_sync.py")),
        )
        pqs_mod = __import__("importlib.util").util.module_from_spec(spec)
        spec.loader.exec_module(pqs_mod)
        ns["pqs"] = pqs_mod

        # Also pull normalize + get_effective_panel_ids_for_user + _apply_stale_node_retention + sync_user_to_panels
        ns["PANEL_STALE_NODE_TTL_SEC"] = 1800
        s0 = SERVER_PY.index("def _apply_stale_node_retention(")
        e0 = SERVER_PY.index("def get_panel_coverage_snapshot(")
        s1 = SERVER_PY.index("def get_vip_panel_ids(")
        e1 = SERVER_PY.index("def get_3xui_used_bytes_for_user(")
        s2 = SERVER_PY.index("def sync_user_to_panels(")
        e2 = SERVER_PY.index("def delete_user_from_panels(")
        exec(SERVER_PY[s0:e0] + "\n" + SERVER_PY[s1:e1] + "\n" + SERVER_PY[s2:e2], ns)

        calls = []
        def fake_pg(panel, u, sname, pin, tot, exp, allow_create=False, force_disable=False):
            calls.append(("pg", allow_create, force_disable))
            return ("https://pg/sub/abc", "tg_7053923325", 0)
        def fake_gg(panel, u, sname, pin, tot, exp, allow_create=False, force_disable=False):
            calls.append(("gg", allow_create, force_disable))
            if allow_create or "panel_goguard_default" in (u.get("remote_panel_mappings") or {}) or "panel_goguard_default" in (u.get("disabled_panel_mappings") or {}):
                return ("https://gg/sub/xyz", "tg_7053923325", 0)
            return ("", "", 0)
        def fake_xui(u, allow_create=False, force_disable=False):
            calls.append(("xui", allow_create, force_disable))
            return ("subxui123", "tg_7053923325")

        ns["sync_pasarguard_user"] = fake_pg
        ns["sync_goguard_user"] = fake_gg
        ns["sync_3xui_sqlite"] = fake_xui

        # 1. Existing user assigned to GoGuard (no existing GG account) & de-assigned from PG
        user = {
            "pin": "7053923325",
            "name": "tg_7053923325",
            "active": True,
            "custom_panel_override": True,
            "panel_ids": ["panel_3xui_default", "panel_goguard_default"],
            "remote_panel_mappings": {
                "panel_3xui_default": {"username": "tg_7053923325", "subUrl": "https://x/sub/1", "panelType": "3xui"},
                "panel_pasarguard_default": {"username": "tg_7053923325", "subUrl": "https://pg/sub/abc", "panelType": "pasarguard"},
            },
        }
        out = ns["sync_user_to_panels"](user)  # default allow_create=False
        self.assertIn(("pg", False, True), calls)   # PG unassigned -> force_disable=True
        self.assertIn(("gg", False, False), calls)  # GG assigned -> allow_create=False
        self.assertIn(("xui", False, False), calls)
        self.assertNotIn("panel_pasarguard_default", out["remote_panel_mappings"])
        self.assertEqual(out["disabled_panel_mappings"]["panel_pasarguard_default"]["username"], "tg_7053923325")
        self.assertNotIn("panel_goguard_default", out["remote_panel_mappings"])  # wasn't created!

        # 2. Re-assign PG -> re-enables from disabled_panel_mappings and pops disabled entry
        calls.clear()
        out["panel_ids"] = ["panel_3xui_default", "panel_pasarguard_default"]
        out2 = ns["sync_user_to_panels"](out)
        self.assertIn(("pg", False, False), calls)
        self.assertIn("panel_pasarguard_default", out2["remote_panel_mappings"])
        self.assertNotIn("panel_pasarguard_default", out2["disabled_panel_mappings"])

        # 3. Brand-new user (allow_create=True) creates on assigned panels
        calls.clear()
        new_u = {"pin": "8860744645", "name": "tg_8860744645", "active": True, "custom_panel_override": True, "panel_ids": ["panel_goguard_default"], "remote_panel_mappings": {}}
        out3 = ns["sync_user_to_panels"](new_u, allow_create=True)
        self.assertIn(("gg", True, False), calls)
        self.assertIn("panel_goguard_default", out3["remote_panel_mappings"])


if __name__ == "__main__":
    unittest.main()
