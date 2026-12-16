import http.server
import json
import os
import pathlib
import sys
import tempfile
import threading
import unittest
import urllib.parse
import urllib.request

SERVER_PY_PATH = pathlib.Path(__file__).with_name("server.py")


def _load_isolated_server_module():
    tmp_dir = tempfile.TemporaryDirectory()
    db_path = os.path.join(tmp_dir.name, "test_solidlayer.db")
    backup_path = os.path.join(tmp_dir.name, "test_data.json")
    src = SERVER_PY_PATH.read_text(encoding="utf-8")

    src = src.replace('DB_PATH = "/etc/asanvpn/asanvpn.db"', f"DB_PATH = {db_path!r}", 1)
    src = src.replace('BACKUP_PATH = "/etc/asanvpn/data.json"', f"BACKUP_PATH = {backup_path!r}", 1)
    src = src.replace("sync_thread.start()", "pass", 1)
    src = src.replace('if __name__ == "__main__":\n    run()', "pass", 1)

    ns = {"__file__": str(SERVER_PY_PATH), "__name__": "asanvpn_server_solidlayer_test"}
    sys.path.insert(0, str(SERVER_PY_PATH.parent))
    exec(compile(src, str(SERVER_PY_PATH), "exec"), ns)
    return ns, tmp_dir


class _MockSolidLayerState:
    def __init__(self):
        self.reset()

    def reset(self):
        self.services = [{"id": 4, "name": "Full"}]
        self.subs = {}
        self.requests = []
        self.put_batch_sizes = []
        self.sub_links_map = {}


def _make_mock_solidlayer_server(state: _MockSolidLayerState):
    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            pass

        def _send(self, status: int, body, content_type="application/json"):
            raw = (body if isinstance(body, str) else json.dumps(body)).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self):
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            state.requests.append(("GET", path, dict(self.headers)))
            if path == "/api/services":
                return self._send(200, {"items": state.services, "total": len(state.services), "page": 1, "limit": 100})
            if path == "/api/subscriptions":
                qs = urllib.parse.parse_qs(parsed.query)
                limit = int(qs.get("limit", ["100"])[0])
                items = list(state.subs.values())[:limit]
                return self._send(200, {"items": items, "total": len(state.subs), "page": 1, "limit": limit})
            if path.startswith("/access/"):
                key = path.split("/access/", 1)[1]
                uname = state.sub_links_map.get(key, "user")
                links = "\n".join([
                    f"vless://11111111-1111-1111-1111-111111111111@lu1.hyperlinklt.com:11219?type=tcp#%F0%9F%91%A4%20{uname}",
                    f"vless://11111111-1111-1111-1111-111111111111@lu1.hyperlinklt.com:11219?type=tcp#%F0%9F%94%8B%2050.00%20GB",
                    f"vless://11111111-1111-1111-1111-111111111111@lu1.hyperlinklt.com:11219?type=tcp#%E2%8F%B3%2030%20Days",
                    f"vless://11111111-1111-1111-1111-111111111111@lu1.hyperlinklt.com:11219?type=tcp&security=tls#LU%20Luxembourg",
                    f"vless://11111111-1111-1111-1111-111111111111@nl-ro.hyperlinkbt.com:11191?type=tcp&security=tls#NL%20Rotterdam",
                ])
                return self._send(200, links, content_type="text/plain")
            return self._send(404, {"error": "not found"})

        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0") or 0)
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            state.requests.append(("POST", self.path, body))
            if self.path == "/api/admins/token":
                if body.get("username") == "armando" and body.get("password") == "pass":
                    return self._send(200, {"token": "jwt_solid_tok", "type": "Bearer"})
                return self._send(401, {"error": "invalid"})
            if self.path == "/api/subscriptions":
                uname = body["username"]
                akey = f"key_{uname}"
                host = f"http://127.0.0.1:{self.server.server_address[1]}"
                item = {
                    "username": uname,
                    "access_key": akey,
                    "subscription_link": f"{host}/access/{akey}",
                    "limit_usage": int(body.get("limit_usage") or 0),
                    "limit_expire": int(body.get("limit_expire") or 0),
                    "total_usage": 0,
                    "services": body.get("services") or [4],
                    "enabled": True,
                    "note": body.get("note") or "",
                    "telegram_id": body.get("telegram_id") or "",
                }
                state.subs[uname] = item
                state.sub_links_map[akey] = uname
                return self._send(201, [item])
            if self.path == "/api/subscriptions/disable":
                for u in body.get("usernames", []):
                    if u in state.subs:
                        state.subs[u]["enabled"] = False
                return self._send(200, {"ok": True})
            if self.path == "/api/subscriptions/enable":
                for u in body.get("usernames", []):
                    if u in state.subs:
                        state.subs[u]["enabled"] = True
                return self._send(200, {"ok": True})
            return self._send(404, {"error": "not found"})

        def do_PUT(self):
            length = int(self.headers.get("Content-Length", "0") or 0)
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            state.requests.append(("PUT", self.path, body))
            if self.path == "/api/subscriptions":
                unames = body.get("usernames") or []
                state.put_batch_sizes.append(len(unames))
                if len(unames) > 10:
                    return self._send(400, {"error": "maxItems 10 exceeded"})
                for u in unames:
                    if u in state.subs:
                        for fld in ("limit_usage", "limit_expire", "enabled", "services", "note", "telegram_id"):
                            if fld in body:
                                state.subs[u][fld] = body[fld]
                return self._send(200, [state.subs[u] for u in unames if u in state.subs])
            return self._send(404, {"error": "not found"})

        def do_DELETE(self):
            length = int(self.headers.get("Content-Length", "0") or 0)
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            state.requests.append(("DELETE", self.path, body))
            unames = body.get("usernames") or []
            if len(unames) > 10:
                return self._send(400, {"error": "maxItems 10 exceeded"})
            for u in unames:
                state.subs.pop(u, None)
            return self._send(200, {"ok": True})

    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    return srv


class SolidLayerIntegrationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ns, cls.tmp_dir = _load_isolated_server_module()
        cls.db = cls.ns["db"]
        cls.mock_state = _MockSolidLayerState()
        cls.mock_panel = _make_mock_solidlayer_server(cls.mock_state)
        cls.mock_url = f"http://127.0.0.1:{cls.mock_panel.server_address[1]}"

        cls.server = cls.ns["ThreadedHTTPServer"](("127.0.0.1", 0), cls.ns["RequestHandler"])
        cls.port = cls.server.server_address[1]
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.mock_panel.shutdown()
        cls.mock_panel.server_close()
        try:
            cls.db.conn.close()
        except Exception:
            pass
        cls.tmp_dir.cleanup()

    def setUp(self):
        self.mock_state.reset()
        with self.db._lock, self.db.conn:
            self.db.conn.execute("DELETE FROM kv_store WHERE key NOT LIKE '\\_\\_%' ESCAPE '\\'")

    def _admin_req(self, method: str, path: str, body=None):
        url = f"http://127.0.0.1:{self.port}{path}"
        data = json.dumps(body).encode("utf-8") if body is not None else None
        headers = {
            "Content-Type": "application/json",
            "X-Admin-Token": self.ns["ADMIN_PASSWORD"],
        }
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        with urllib.request.urlopen(req, timeout=5) as res:
            return res.status, json.loads(res.read().decode("utf-8"))

    def test_banner_dummy_links_filtered_and_real_nodes_kept(self):
        parse_fn = self.ns["parse_raw_proxy_link"]
        self.assertIsNone(parse_fn("vless://11111111-1111-1111-1111-111111111111@lu1.hyperlinklt.com:11219?type=tcp#%F0%9F%91%A4%20adminnodex"))
        self.assertIsNone(parse_fn("vless://11111111-1111-1111-1111-111111111111@lu1.hyperlinklt.com:11219?type=tcp#%F0%9F%94%8B%20999.87%20GB"))
        self.assertIsNone(parse_fn("vless://11111111-1111-1111-1111-111111111111@lu1.hyperlinklt.com:11219?type=tcp#%E2%8F%B3%20299%20Days"))
        self.assertIsNone(parse_fn("vless://22222222-2222-2222-2222-222222222222@example.com:443#%F0%9F%91%A4Tv4%20%7C%20%E2%8C%9B%209%20%7C%20%E2%9C%85"))

        real_node = parse_fn(
            "vless://11111111-1111-1111-1111-111111111111@lu1.hyperlinklt.com:11219?type=tcp&security=tls#LU%20Full",
            panel_id="panel_solidlayer_default",
            panel_name="SolidLayer",
            priority=2,
        )
        self.assertIsNotNone(real_node)
        self.assertEqual(real_node["panel_id"], "panel_solidlayer_default")
        self.assertEqual(real_node["panel_priority"], 2)
        self.assertEqual(real_node["remark"], "LU Full")

    def test_resolve_panel_for_sub_url_no_hyperlink_collision(self):
        resolve_fn = self.ns["resolve_panel_for_sub_url"]
        panels = self.ns["DEFAULT_INITIAL_PANELS"]
        pid_sl, _, prio_sl = resolve_fn("https://link.gridpointgo.com/access/abc123", panels)
        self.assertEqual(pid_sl, "panel_solidlayer_default")
        self.assertEqual(prio_sl, 2)

        pid_sl_node, _, _ = resolve_fn("vless://id@nl-ro.hyperlinkbt.com:11191#NL", panels)
        self.assertEqual(pid_sl_node, "panel_solidlayer_default")

        pid_gg, _, _ = resolve_fn("https://versub.bertly.top/sub/xyz", panels)
        self.assertEqual(pid_gg, "panel_goguard_default")

    def test_sync_goguard_user_solidlayer_defaults_to_service_4_and_respects_user_isolation(self):
        panel = {
            "id": "panel_solidlayer_default",
            "name": "SolidLayer Full",
            "type": "solidlayer",
            "authType": "apiKey",
            "url": self.mock_url,
            "apiKey": "solid_test_key",
            "subBaseUrl": self.mock_url,
            "priority": 2,
            "normalEnabled": True,
            "vipEnabled": True,
            "unlimitedEnabled": False,
        }
        user_data = {
            "pin": "7053923325",
            "name": "tg_7053923325",
            "telegram_id": "93795023",
            "traffic_total_bytes": 50 * 1024**3,
            "traffic_remaining_bytes": 25 * 1024**3,
            "active": True,
            "goguard_services": [14],  # VIP user GoGuard override MUST NOT overwrite SolidLayer services
        }
        sub_url, uname, used = self.ns["sync_goguard_user"](
            panel, user_data, "tg_7053923325", "7053923325", 50 * 1024**3, 1823197068, allow_create=True
        )
        self.assertTrue(sub_url.startswith(f"{self.mock_url}/access/"))
        self.assertEqual(uname, "tg_7053923325")
        self.assertEqual(used, 0)
        created = self.mock_state.subs["tg_7053923325"]
        self.assertEqual(created["services"], [4])
        self.assertEqual(created["limit_usage"], 25 * 1024**3)
        self.assertEqual(created["telegram_id"], "93795023")
        self.assertIn("AsanVPN:7053923325", created["note"])

    def test_sync_goguard_user_solidlayer_past_expire_clamped_and_disabled(self):
        panel = {
            "id": "panel_solidlayer_default",
            "name": "SolidLayer Full",
            "type": "solidlayer",
            "authType": "apiKey",
            "url": self.mock_url,
            "apiKey": "solid_test_key",
            "subBaseUrl": self.mock_url,
            "priority": 2,
        }
        user_data = {
            "pin": "54192121",
            "name": "tg_54192121",
            "traffic_total_bytes": 10 * 1024**3,
            "traffic_remaining_bytes": 10 * 1024**3,
            "active": True,
        }
        past_exp = 1700000000
        sub_url, uname, _ = self.ns["sync_goguard_user"](
            panel, user_data, "tg_54192121", "54192121", 10 * 1024**3, past_exp, allow_create=True
        )
        self.assertTrue(sub_url.startswith(f"{self.mock_url}/access/"))
        created = self.mock_state.subs[uname]
        self.assertEqual(created["limit_expire"], 0)
        self.assertFalse(created["enabled"])

    def test_admin_save_test_services_and_chunked_batch_update_and_sync(self):
        # 1. Fetch services & test panel via userPass JWT
        st, svc_res = self._admin_req("POST", "/api/v1/admin/panels/goguard_services", {
            "type": "solidlayer",
            "authType": "userPass",
            "url": self.mock_url,
            "username": "armando",
            "password": "pass",
        })
        self.assertEqual(st, 200)
        self.assertEqual(svc_res["services"], [{"id": 4, "name": "Full"}])

        st, test_res = self._admin_req("POST", "/api/v1/admin/panels/test", {
            "type": "solidlayer",
            "authType": "apiKey",
            "url": self.mock_url,
            "apiKey": "solid_test_key",
        })
        self.assertEqual(st, 200)
        self.assertTrue(test_res["ok"])

        # 2. Save ONLY SolidLayer panel into __CONFIG_PANELS__ (priority 2) + create 12 users
        sl_panel = {
            "id": "panel_solidlayer_default",
            "name": "سولیدلیر (SolidLayer Full)",
            "type": "solidlayer",
            "authType": "apiKey",
            "url": self.mock_url,
            "apiKey": "solid_test_key",
            "subBaseUrl": self.mock_url,
            "priority": 2,
            "autoSync": True,
            "normalEnabled": True,
            "vipEnabled": True,
            "unlimitedEnabled": False,
            "goguardServices": [4],
            "goguardServiceLabels": {"4": "Full"},
        }
        self.db.put("__CONFIG_PANELS__", json.dumps([sl_panel]))

        for idx in range(12):
            pin = f"99000000{idx:02d}"
            u_obj = {
                "pin": pin,
                "name": f"u_{pin}",
                "subscription_tier": "normal",
                "traffic_total_bytes": 10 * 1024**3,
                "traffic_remaining_bytes": 8 * 1024**3,
                "expires_at": 1823197068,
                "active": True,
            }
            self.db.put(pin, json.dumps(u_obj))

        # 3. Trigger /api/v1/admin/panels/sync for SolidLayer -> auto-provisions all 12 normal users
        st, sync_res = self._admin_req("POST", "/api/v1/admin/panels/sync", {"id": "panel_solidlayer_default"})
        self.assertEqual(st, 200)
        self.assertTrue(sync_res["success"])

        # Wait briefly for background cross-push thread to finish creating 12 accounts + nodes
        deadline = threading.Event()
        for _ in range(40):
            if len(self.mock_state.subs) >= 12:
                u0 = json.loads(self.db.get("9900000000"))
                if u0.get("cached_nodes") and "panel_solidlayer_default" in (u0.get("remote_panel_mappings") or {}):
                    break
            deadline.wait(0.05)

        self.assertEqual(len(self.mock_state.subs), 12)
        u0 = json.loads(self.db.get("9900000000"))
        self.assertIn("panel_solidlayer_default", u0["remote_panel_mappings"])
        self.assertEqual(len(u0["cached_nodes"]), 2)  # 3 banner nodes dropped, 2 real nodes kept!
        self.assertTrue(all(n["panel_priority"] == 2 for n in u0["cached_nodes"]))

        # 4. Save panel update -> verifies chunked PUT (maxItems=10 -> batches of 10 and 2)
        st, save_res = self._admin_req("POST", "/api/v1/admin/panels/save", {**sl_panel, "goguardServices": [4]})
        self.assertEqual(st, 200)
        for _ in range(40):
            if len(self.mock_state.put_batch_sizes) >= 2:
                break
            deadline.wait(0.05)
        self.assertGreaterEqual(len(self.mock_state.put_batch_sizes), 2)
        self.assertTrue(all(sz <= 10 for sz in self.mock_state.put_batch_sizes))


if __name__ == "__main__":
    unittest.main()
