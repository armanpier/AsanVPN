import io
import json
import os
import sys
import urllib.request
import pytest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import server


class _FakeResp:
    def __init__(self, payload, status=200):
        self._raw = json.dumps(payload).encode("utf-8")
        self.status = status

    def read(self):
        return self._raw

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False


def test_rebecca_auth_headers_and_url_normalization():
    panel = {
        "id": "panel_rebecca_default",
        "type": "rebecca",
        "url": "https://ultra.starzio.ir/dashboard/",
        "apiKey": "rk_test_123",
    }
    assert server.normalize_panel_url(panel["url"]) == "https://ultra.starzio.ir"
    hdr = server.get_rebecca_auth_headers(panel)
    assert hdr["Authorization"] == "Bearer rk_test_123"
    assert server.resolve_panel_for_sub_url("https://ultra.starzio.ir/sub/abc", [panel])[0] == "panel_rebecca_default"


def test_rebecca_services_and_users_fetch(monkeypatch):
    seen_urls = []

    def fake_urlopen(req, timeout=10, context=None):
        seen_urls.append((req.full_url, req.headers.get("Authorization")))
        if "/api/v2/services" in req.full_url:
            return _FakeResp({"services": [{"id": 1, "name": "PRO"}], "total": 1})
        if "/api/users" in req.full_url:
            return _FakeResp({
                "users": [
                    {
                        "id": 42,
                        "username": "u_1234567890",
                        "status": "active",
                        "data_limit": 53687091200,
                        "used_traffic": 1024,
                        "expire": 1800000000,
                        "service_id": 1,
                        "subscription_url": "/sub/xyz",
                        "note": "AsanVPN:1234567890",
                    }
                ],
                "total": 1,
            })
        raise AssertionError(f"Unexpected URL: {req.full_url}")

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    panel = {"id": "panel_rebecca_default", "url": "https://ultra.starzio.ir/dashboard/", "apiKey": "rk_abc"}
    svcs = server.fetch_rebecca_services(panel, raise_on_error=True)
    assert svcs[0]["id"] == 1
    assert server.resolve_rebecca_service_id(panel) == 1

    users = server.fetch_rebecca_remote_users(panel, raise_on_error=True)
    assert len(users) == 1
    assert users[0]["username"] == "u_1234567890"
    assert users[0]["subUrl"] == "https://ultra.starzio.ir/sub/xyz"
    assert users[0]["enabled"] is True
    assert all(auth == "Bearer rk_abc" for _, auth in seen_urls)


def test_rebecca_sync_create_update_and_unlimited(monkeypatch):
    calls = []

    def fake_urlopen(req, timeout=10, context=None):
        body = json.loads(req.data.decode("utf-8")) if req.data else None
        calls.append((req.get_method(), req.full_url, body))
        if req.get_method() == "GET" and "/api/user/" in req.full_url:
            raise urllib.error.HTTPError(req.full_url, 404, "Not Found", None, io.BytesIO(b'{"detail":"User not found"}'))
        if req.get_method() == "POST" and req.full_url.endswith("/api/user"):
            return _FakeResp({"id": 7, "username": body["username"], "subscription_url": "https://ultra.starzio.ir/sub/new"}, status=201)
        if req.get_method() == "PUT" and "/api/user/" in req.full_url:
            return _FakeResp({"id": 7, "username": "u_9999999999", "used_traffic": 500, "subscription_url": "https://ultra.starzio.ir/sub/new"})
        raise AssertionError(f"Unexpected call: {req.get_method()} {req.full_url}")

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    panel = {"id": "panel_rebecca_default", "url": "https://ultra.starzio.ir", "apiKey": "rk_abc", "serviceId": 1}

    # Unlimited tier user -> data_limit MUST be 0
    u_data = {
        "pin": "9999999999",
        "subscription_tier": "unlimited",
        "traffic_total_bytes": 0,
        "traffic_remaining_bytes": -1,
        "active": True,
    }
    sub, uname, used = server.sync_rebecca_user(panel, u_data, "u_9999999999", "9999999999", 0, None, allow_create=True)
    assert sub == "https://ultra.starzio.ir/sub/new"
    assert uname == "u_9999999999"
    assert used == 0
    post_call = next(c for c in calls if c[0] == "POST")
    assert post_call[2]["service_id"] == 1
    assert post_call[2]["data_limit"] == 0
    assert post_call[2]["data_limit_reset_strategy"] == "no_reset"


def test_rebecca_create_disabled_and_error_logging(monkeypatch, caplog):
    calls = []

    def fake_urlopen(req, timeout=10, context=None):
        body = json.loads(req.data.decode("utf-8")) if req.data else None
        calls.append((req.get_method(), req.full_url, body))
        if req.get_method() == "GET" and "/api/user/" in req.full_url:
            raise urllib.error.HTTPError(req.full_url, 404, "Not Found", None, io.BytesIO(b'{"detail":"User not found"}'))
        if req.get_method() == "POST" and req.full_url.endswith("/api/user"):
            assert body["status"] == "active"
            return _FakeResp({"id": 8, "username": body["username"], "subscription_url": "/sub/dis"}, status=201)
        if req.get_method() == "PUT" and "/api/user/" in req.full_url:
            return _FakeResp({"id": 8, "username": "u_dis", "status": "disabled", "subscription_url": "/sub/dis"}, status=200)
        raise AssertionError(f"Unexpected call: {req.get_method()} {req.full_url}")

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    panel = {"id": "panel_rebecca_default", "url": "https://ultra.starzio.ir", "apiKey": "rk_abc", "serviceId": 1}

    # Inactive/unassigned user with force_disable=True + allow_create=True -> POST active/1024 then immediate PUT disabled
    u_dis = {
        "pin": "11112222",
        "subscription_tier": "unlimited",
        "traffic_total_bytes": 0,
        "traffic_remaining_bytes": -1,
        "active": True,
    }
    sub, uname, used = server.sync_rebecca_user(panel, u_dis, "u_11112222", "11112222", 0, 1000000001, allow_create=True, force_disable=True)
    assert sub == "https://ultra.starzio.ir/sub/dis"
    assert uname == "u_11112222"
    assert used == 0
    post_call = next(c for c in calls if c[0] == "POST")
    assert post_call[2]["status"] == "active"
    assert post_call[2]["data_limit"] == 1024
    assert post_call[2]["expire"] is None
    put_call = next(c for c in calls if c[0] == "PUT")
    assert put_call[2]["status"] == "disabled"

    # Past expire + rem=0 -> POST active/1024 then PUT disabled, expire=None
    calls.clear()
    u_zero = {
        "pin": "33334444",
        "subscription_tier": "normal",
        "traffic_total_bytes": 10737418240,
        "traffic_remaining_bytes": 0,
        "active": False,
    }
    server.sync_rebecca_user(panel, u_zero, "u_33334444", "33334444", 10737418240, 1000000001, allow_create=True, force_disable=False)
    post_call2 = next(c for c in calls if c[0] == "POST")
    assert post_call2[2]["status"] == "active"
    assert post_call2[2]["data_limit"] == 1024
    assert post_call2[2]["expire"] is None
    put_call2 = next(c for c in calls if c[0] == "PUT")
    assert put_call2[2]["status"] == "disabled"

    # allow_create=False with force_disable=True -> MUST NOT POST
    calls.clear()
    assert server.sync_rebecca_user(panel, u_dis, "u_11112222", "11112222", 0, None, allow_create=False, force_disable=True) == ("", "", 0)
    assert not any(c[0] == "POST" for c in calls)

    # HTTP 400 error body MUST be logged
    def fake_400(req, timeout=10, context=None):
        if req.get_method() == "GET":
            raise urllib.error.HTTPError(req.full_url, 404, "Not Found", None, io.BytesIO(b""))
        raise urllib.error.HTTPError(req.full_url, 400, "Bad Request", None, io.BytesIO(b'{"detail":"expire must be in future"}'))

    monkeypatch.setattr(urllib.request, "urlopen", fake_400)
    with caplog.at_level("WARNING"):
        res_400 = server.sync_rebecca_user(panel, u_dis, "u_bad", "55556666", 0, None, allow_create=True, force_disable=False)
    assert res_400 == ("", "", 0)
    assert "expire must be in future" in caplog.text


def test_rebecca_reassigned_409_fallback_by_id(monkeypatch):
    calls = []

    def fake_urlopen(req, timeout=10, context=None):
        body = json.loads(req.data.decode("utf-8")) if req.data else None
        calls.append((req.get_method(), req.full_url, body))
        if req.get_method() == "GET" and "/api/user/tg_2089538804" in req.full_url:
            raise urllib.error.HTTPError(
                req.full_url,
                409,
                "Conflict",
                None,
                io.BytesIO(b'{"detail":"Username has been reassigned. Use the user ID."}'),
            )
        if req.get_method() == "GET" and "/api/users?search=tg_2089538804" in req.full_url:
            return _FakeResp({
                "users": [
                    {
                        "id": 10662,
                        "username": "tg_2089538804",
                        "status": "active",
                        "used_traffic": 900000000,
                        "subscription_url": "/sub/fresh_tok",
                    }
                ],
                "total": 1,
            })
        if req.get_method() == "PUT" and req.full_url.endswith("/api/users/by-id/10662"):
            return _FakeResp({
                "id": 10662,
                "username": "tg_2089538804",
                "status": "active",
                "used_traffic": 900000000,
                "subscription_url": "/sub/fresh_tok",
            })
        raise AssertionError(f"Unexpected call: {req.get_method()} {req.full_url}")

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    panel = {"id": "panel_rebecca_default", "url": "https://ultra.starzio.ir", "apiKey": "rk_abc", "serviceId": 1}
    u_data = {
        "pin": "2089538804",
        "subscription_tier": "normal",
        "traffic_total_bytes": 131774158067,
        "traffic_remaining_bytes": 78192126682,
        "active": True,
        "remote_panel_mappings": {"panel_rebecca_default": {"username": "tg_2089538804"}},
    }
    sub, uname, used = server.sync_rebecca_user(
        panel, u_data, "tg_2089538804", "2089538804", 131774158067, 1804556317, allow_create=True
    )
    assert sub == "https://ultra.starzio.ir/sub/fresh_tok"
    assert uname == "tg_2089538804"
    assert used == 900000000
    assert any(c[0] == "PUT" and c[1].endswith("/api/users/by-id/10662") for c in calls)
    assert not any(c[0] == "POST" for c in calls)

