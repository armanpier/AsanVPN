import base64
import json
import os
import sys
import time
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import server


def test_prefix_proxy_link_remark_vless_and_vmess():
    vless = "vless://uuid-1@example.com:443?security=tls#Germany%201"
    out = server.prefix_proxy_link_remark(vless, "[RB]")
    assert out.startswith("vless://uuid-1@example.com:443?security=tls#")
    assert urllib.parse.unquote(out.split("#", 1)[1]) == "[RB] Germany 1"
    # Idempotent
    assert server.prefix_proxy_link_remark(out, "[RB]") == out

    vm_obj = {"v": "2", "ps": "3X-Node", "add": "1.2.3.4", "port": "443", "id": "abc"}
    vm_raw = "vmess://" + base64.b64encode(json.dumps(vm_obj).encode()).decode()
    vm_out = server.prefix_proxy_link_remark(vm_raw, "[3X]")
    dec = json.loads(base64.b64decode(vm_out[8:] + "===").decode())
    assert dec["ps"] == "[3X] 3X-Node"


def test_unified_sub_hides_goguard_for_normal_and_adds_prefixes():
    panels = [
        {"id": "panel_rebecca_default", "name": "AbrGozar (Rebecca PRO)", "priority": 1},
        {"id": "panel_pasarguard_default", "name": "پاسارگاد (PasarGuard)", "priority": 2},
        {"id": "panel_goguard_default", "name": "سرور گوگارد (GoGuard Core)", "priority": 3},
    ]
    user = {
        "pin": "1234567890",
        "name": "Ali",
        "subscription_tier": "normal",
        "active": True,
        "custom_panel_override": True,
        "panel_ids": ["panel_rebecca_default", "panel_pasarguard_default", "panel_goguard_default"],
        "traffic_total_bytes": 100 * 1024**3,
        "traffic_remaining_bytes": 60 * 1024**3,
        "expires_at": int(time.time()) + 86400 * 10,
        "cached_nodes": [
            {"panel_id": "panel_goguard_default", "panel_priority": 3, "raw_link": "vless://gg@gg.bertly.top:443#GG1"},
            {"panel_id": "panel_pasarguard_default", "panel_priority": 2, "raw_link": "vless://pg@pg.darklink.ir:443#PG1"},
            {"panel_id": "panel_rebecca_default", "panel_priority": 1, "raw_link": "vless://rb@rb.starzio.ir:443#RB1"},
            {"panel_id": "panel_rebecca_default", "panel_priority": 1, "raw_link": "vless://rb@rb.starzio.ir:443#RB1"},
        ],
    }
    body, hdrs, status = server.build_unified_subscription_payload("1234567890", user, live_panels=panels)
    assert status == 200
    assert hdrs["X-Asan-Node-Count"] == "2"
    lines = base64.b64decode(body).decode("utf-8").splitlines()
    assert len(lines) == 2
    assert "[RB]" in urllib.parse.unquote(lines[0])
    assert "[PG]" in urllib.parse.unquote(lines[1])
    assert all("bertly.top" not in ln and "[GG]" not in urllib.parse.unquote(ln) for ln in lines)
    assert "total=" in hdrs["Subscription-Userinfo"]
    assert hdrs["Profile-Title"].startswith("base64:")


def test_unified_sub_disabled_user_returns_zero_quota():
    user = {
        "pin": "99998888",
        "name": "ExpiredUser",
        "subscription_tier": "normal",
        "active": False,
        "traffic_total_bytes": 50 * 1024**3,
        "traffic_remaining_bytes": 0,
        "expires_at": int(time.time()) + 86400,
    }
    body, hdrs, status = server.build_unified_subscription_payload("99998888", user, live_panels=[])
    assert status == 200
    assert hdrs["X-Asan-Status"] in ("exhausted", "disabled")
    assert f"download={50 * 1024**3}; total={50 * 1024**3}" in hdrs["Subscription-Userinfo"]
    dec = base64.b64decode(body).decode("utf-8")
    assert "127.0.0.1:443" in dec


def test_ios_portal_html_contains_only_verified_three_apps():
    html_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "ios_portal.html")
    with open(html_path, "r", encoding="utf-8") as f:
        html = f.read()
    # Verified live Apple App Store IDs
    assert "id6596777532" in html  # Hiddify
    assert "id6472431552" in html  # Karing
    assert "id6446814690" in html  # V2Box
    # Excluded / delisted / wrong IDs MUST NOT appear
    for bad in ("id6448898396", "id6477125270", "id6504287615", "id6476628950", "streisand://", "shadowrocket://"):
        assert bad not in html
    assert "hiddify://import/${subUrl}#AsanVPN" in html
    assert "hiddify://import/${encodeURIComponent" not in html
    assert "history.replaceState" in html
    assert "btn-install-pwa" in html
    assert "manifest.webmanifest" in html
