import gc
import hashlib
import hmac
import json
import os
import pathlib
import sqlite3
import sys
import tempfile
import threading
import time
import unittest
import urllib.request

SERVER_PY_PATH = pathlib.Path(__file__).with_name("server.py")


def _load_server_with_temp_dbs():
    tmp_dir = tempfile.TemporaryDirectory()
    db_path = os.path.join(tmp_dir.name, "test_asanvpn.db")
    backup_path = os.path.join(tmp_dir.name, "test_data.json")
    xui_db_path = os.path.join(tmp_dir.name, "test_xui.db")

    # Seed realistic x-ui.db schema with inbounds 21 (disabled) & 22 (enabled) -- NO 1/9/10/11!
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
    stream22 = json.dumps(
        {
            "network": "xhttp",
            "security": "reality",
            "xhttpSettings": {"path": "/xhttp-fr", "mode": "auto"},
            "realitySettings": {
                "serverNames": ["www.samsung.com"],
                "shortIds": ["2609e064"],
                "settings": {"publicKey": "testPubKey123", "spiderX": "/", "fingerprint": "chrome"},
            },
        }
    )
    xcur.execute(
        "INSERT INTO inbounds (id, remark, port, protocol, enable, settings, stream_settings) VALUES (?, ?, ?, ?, ?, ?, ?)",
        (21, "FRANCE-HU-Enc", 2086, "vless", 0, json.dumps({"clients": []}), "{}"),
    )
    xcur.execute(
        "INSERT INTO inbounds (id, remark, port, protocol, enable, settings, stream_settings) VALUES (?, ?, ?, ?, ?, ?, ?)",
        (22, "FRANCE-XHTTP-Reality", 443, "vless", 1, json.dumps({"clients": []}), stream22),
    )
    xconn.commit()
    xconn.close()

    src = SERVER_PY_PATH.read_text(encoding="utf-8")
    src = src.replace('DB_PATH = "/etc/asanvpn/asanvpn.db"', f"DB_PATH = {db_path!r}", 1)
    src = src.replace('BACKUP_PATH = "/etc/asanvpn/data.json"', f"BACKUP_PATH = {backup_path!r}", 1)
    src = src.replace('XUI_DB_PATH = "/etc/x-ui/x-ui.db"', f"XUI_DB_PATH = {xui_db_path!r}", 1)
    src = src.replace("sync_thread.start()", "pass", 1)
    src = src.replace('if __name__ == "__main__":\n    run()', "pass", 1)

    ns = {"__file__": str(SERVER_PY_PATH), "__name__": "asanvpn_3xui_under_test"}
    sys.path.insert(0, str(SERVER_PY_PATH.parent))
    exec(compile(src, str(SERVER_PY_PATH), "exec"), ns)
    return ns, tmp_dir, xui_db_path


class Dynamic3XUISyncTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ns, cls.tmp_dir, cls.xui_db_path = _load_server_with_temp_dbs()
        cls.db = cls.ns["db"]
        cls.secret = cls.ns["CLIENT_HMAC_SECRET"]
        cls.ns["get_or_register_warp_profile"] = lambda: None
        cls.ns["fetch_subscription_data"] = lambda url, timeout=6: {"nodes_raw": []}
        cls.ns["sync_pasarguard_user"] = lambda p, u, *a, **kw: ("https://pg.test/sub/1", "pg_user", 0)
        cls.ns["sync_goguard_user"] = lambda p, u, *a, **kw: ("https://gg.test/sub/1", "gg_user", 0)
        cls.ns["fetch_pasarguard_remote_users"] = lambda *a, **kw: []
        cls.ns["fetch_goguard_raw_items"] = lambda *a, **kw: []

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
        gc.collect()
        try:
            cls.tmp_dir.cleanup()
        except PermissionError:
            pass

    def setUp(self):
        with self.db._lock, self.db.conn:
            self.db.conn.execute("DELETE FROM kv_store WHERE key NOT LIKE '\\_\\_%' ESCAPE '\\'")
        self.ns["clear_rate_limit"](clear_all=True)
        with sqlite3.connect(self.xui_db_path) as conn:
            conn.execute("DELETE FROM clients")
            conn.execute("DELETE FROM client_inbounds")
            conn.execute("DELETE FROM client_traffics")
            conn.execute("UPDATE inbounds SET settings = ?", (json.dumps({"clients": []}),))
            conn.commit()

    def _sign_headers(self, pin: str) -> dict:
        ts = str(int(time.time()))
        sig = hmac.new(self.secret.encode("utf-8"), f"{pin}:{ts}".encode("utf-8"), hashlib.sha256).hexdigest()
        return {"Content-Type": "application/json", "X-App-Signature": sig, "X-App-Timestamp": ts}

    def test_create_client_attaches_to_live_inbounds_21_22(self):
        now = int(time.time())
        user = {
            "pin": "7766554433",
            "name": "tg_7766554433",
            "active": True,
            "expires_at": now + 86400 * 30,
            "traffic_total_bytes": 10 * 1024**3,
            "traffic_remaining_bytes": 10 * 1024**3,
            "panel_ids": ["panel_3xui_default"],
        }
        sub_id, email = self.ns["sync_3xui_sqlite"](user, allow_create=True, force_disable=False)
        self.assertIsNotNone(sub_id)
        self.assertIsNotNone(email)

        with sqlite3.connect(self.xui_db_path) as conn:
            cur = conn.cursor()
            cid = cur.execute("SELECT id FROM clients WHERE email = ?", (email,)).fetchone()[0]
            inb_ids = sorted(r[0] for r in cur.execute("SELECT inbound_id FROM client_inbounds WHERE client_id = ?", (cid,)).fetchall())
            self.assertEqual(inb_ids, [21, 22])

            tr_rows = cur.execute("SELECT inbound_id, enable FROM client_traffics WHERE email = ?", (email,)).fetchall()
            self.assertEqual(tr_rows, [(22, 1)])

            s22 = json.loads(cur.execute("SELECT settings FROM inbounds WHERE id = 22").fetchone()[0])
            self.assertTrue(any(c.get("email") == email and c.get("subId") == sub_id for c in s22["clients"]))

        nodes = self.ns["get_live_3xui_nodes_for_user"](user)
        self.assertEqual(len(nodes), 1)
        self.assertEqual(nodes[0]["panel_id"], "panel_3xui_default")
        self.assertEqual(nodes[0]["port"], 443)

    def test_orphaned_2089538804_heals_inbounds_and_connect_returns_3xui(self):
        now = int(time.time())
        pin = "2089538804"
        email = "tg_2089538804"
        sub_id = "65c5d45124552427"
        client_uuid = "f8a14264-18d4-46b5-b77c-db34a67bf885"

        # Recreate the exact broken state seen in production x-ui.db:
        # client exists in `clients`, `client_inbounds` points to dead (1,9,10,11), `client_traffics` points to 1,
        # and inbound 22 settings['clients'] is missing this user!
        with sqlite3.connect(self.xui_db_path) as conn:
            cur = conn.cursor()
            cur.execute(
                "INSERT INTO clients (email, sub_id, uuid, enable, total_gb, expiry_time, comment) VALUES (?, ?, ?, 1, ?, ?, ?)",
                (email, sub_id, client_uuid, 38 * 1024**3, (now + 86400 * 30) * 1000, f"AsanVPN:{pin}"),
            )
            cid = cur.lastrowid
            for old_inb in (1, 9, 10, 11):
                cur.execute("INSERT INTO client_inbounds (client_id, inbound_id, flow_override, created_at) VALUES (?, ?, '', ?)", (cid, old_inb, now * 1000))
            cur.execute(
                "INSERT INTO client_traffics (inbound_id, enable, email, up, down, expiry_time, total) VALUES (1, 1, ?, 1234, 5678, ?, ?)",
                (email, (now + 86400 * 30) * 1000, 38 * 1024**3),
            )
            conn.commit()

        user = {
            "pin": pin,
            "name": email,
            "active": True,
            "expires_at": now + 86400 * 30,
            "traffic_total_bytes": 38 * 1024**3,
            "traffic_remaining_bytes": 30 * 1024**3,
            "subscription_tier": "normal",
            "custom_panel_override": True,
            "panel_ids": ["panel_3xui_default", "panel_pasarguard_default", "panel_goguard_default"],
            "remote_panel_mappings": {
                "panel_3xui_default": {
                    "username": email,
                    "subUrl": f"https://85.202.207.115:2016/xx11fs28c0ea3gr5/{sub_id}",
                    "panelType": "3xui",
                },
                "panel_pasarguard_default": {"username": email, "subUrl": "https://pg.test/sub/1", "panelType": "pasarguard"},
                "panel_goguard_default": {"username": email, "subUrl": "https://gg.test/sub/1", "panelType": "goguard"},
            },
            "cached_nodes": [
                {"panel_id": "panel_pasarguard_default", "remark": "PG-1", "server": "1.1.1.1", "port": 2018, "panel_priority": 1},
            ],
        }
        self.db.put(pin, json.dumps(user))

        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}/api/v1/connect",
            data=json.dumps({"pin": pin, "device_id": "dev-2089"}).encode(),
            headers=self._sign_headers(pin),
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=5) as resp:
            data = json.loads(resp.read().decode())

        self.assertEqual(data["status"], "success")
        node_pids = [n["panel_id"] for n in data["nodes"]]
        self.assertIn("panel_3xui_default", node_pids)
        xui_nodes = [n for n in data["nodes"] if n["panel_id"] == "panel_3xui_default"]
        self.assertEqual(xui_nodes[0]["uuid"], client_uuid)

        # Verify x-ui.db was healed cleanly
        with sqlite3.connect(self.xui_db_path) as conn:
            cur = conn.cursor()
            cid = cur.execute("SELECT id FROM clients WHERE email = ?", (email,)).fetchone()[0]
            inb_ids = sorted(r[0] for r in cur.execute("SELECT inbound_id FROM client_inbounds WHERE client_id = ?", (cid,)).fetchall())
            self.assertEqual(inb_ids, [21, 22])
            tr = cur.execute("SELECT inbound_id, up, down FROM client_traffics WHERE email = ?", (email,)).fetchall()
            self.assertEqual(tr, [(22, 1234, 5678)])

        # Also verify delete_user_from_panels cleans live inbounds 21 & 22!
        self.ns["delete_user_from_panels"](pin, json.loads(self.db.get(pin)))
        with sqlite3.connect(self.xui_db_path) as conn:
            cur = conn.cursor()
            self.assertIsNone(cur.execute("SELECT id FROM clients WHERE email = ?", (email,)).fetchone())
            s22 = json.loads(cur.execute("SELECT settings FROM inbounds WHERE id = 22").fetchone()[0])
            self.assertFalse(any(c.get("email") == email for c in s22["clients"]))


if __name__ == "__main__":
    unittest.main()
