import json
import os
import sys
import time
import pytest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import server


class _MemDB:
    def __init__(self):
        self.store = {}

    def get(self, key):
        return self.store.get(key)

    def put(self, key, value):
        self.store[key] = value


@pytest.fixture
def mem_db(monkeypatch):
    fake = _MemDB()
    monkeypatch.setattr(server, "db", fake)
    return fake


def test_is_tv_client_request_variants():
    assert server.is_tv_client_request({"edition": ["tv"]}, {}) is True
    assert server.is_tv_client_request({"edition": ["androidtv"]}, {}) is True
    assert server.is_tv_client_request({}, {"X-Asan-Edition": "tv"}) is True
    assert server.is_tv_client_request({}, {"User-Agent": "AsanVPN-TV/1.4.10"}) is True
    assert server.is_tv_client_request({}, {"User-Agent": "AsanVPN/1.4.10-TV"}) is True
    assert server.is_tv_client_request({"edition": ["mobile"]}, {"X-Asan-Edition": "mobile", "User-Agent": "AsanVPN-Android/1.4.11"}) is False
    assert server.is_tv_client_request({}, {}) is False


def test_create_list_filter_delete_notifications(mem_db):
    now = int(time.time())
    n_all = server.create_broadcast_notification("عمومی", "پیام برای همه موبایل", target_tier="all", expires_hours=24)
    n_vip = server.create_broadcast_notification("ویژه", "پیام مخصوص VIP", target_tier="vip", expires_hours=24)
    n_norm = server.create_broadcast_notification("عادی", "پیام مخصوص عادی", target_tier="normal", expires_hours=24)

    assert n_all["target_edition"] == "mobile"
    assert len(server._load_broadcast_notifications()) == 3

    # Strictly empty for TV
    assert server.filter_mobile_notifications(server._load_broadcast_notifications(), tier="vip", is_tv=True, now=now) == []

    # Tier filtering for mobile
    vip_items = server.filter_mobile_notifications(server._load_broadcast_notifications(), tier="vip", is_tv=False, now=now)
    assert {x["id"] for x in vip_items} == {n_all["id"], n_vip["id"]}

    norm_items = server.filter_mobile_notifications(server._load_broadcast_notifications(), tier="normal", is_tv=False, now=now)
    assert {x["id"] for x in norm_items} == {n_all["id"], n_norm["id"]}

    # Expired notifications excluded
    expired_list = server.filter_mobile_notifications(server._load_broadcast_notifications(), tier="all", is_tv=False, now=now + 25 * 3600)
    assert expired_list == []

    # Delete works and non-existent returns False
    assert server.delete_broadcast_notification(n_vip["id"]) is True
    assert server.delete_broadcast_notification("non_existent") is False
    assert len(server._load_broadcast_notifications()) == 2


def test_notifications_capped_at_50(mem_db):
    for i in range(60):
        server.create_broadcast_notification(f"T{i}", f"B{i}", target_tier="all", expires_hours=0)
    items = server._load_broadcast_notifications()
    assert len(items) == 50
    assert items[0]["title"] == "T59"


def test_create_validation_and_tier_normalization(mem_db):
    with pytest.raises(ValueError):
        server.create_broadcast_notification("", "body")
    with pytest.raises(ValueError):
        server.create_broadcast_notification("title", "   ")
    n = server.create_broadcast_notification("Hello", "World", target_tier="invalid_tier", expires_hours=0)
    assert n["target_tier"] == "all"
    assert n["expires_at"] == 0
    # Zero expiry remains visible even far in the future
    assert len(server.filter_mobile_notifications(server._load_broadcast_notifications(), tier="normal", now=int(time.time()) + 10_000_000)) == 1
