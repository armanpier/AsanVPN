import io
import json
import os
import sys
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import panel_quota_sync as pqs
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


def test_choose_pasarguard_groups_ignores_disallowed_legacy_ids():
    panel = {"id": "panel_pasarguard_default", "url": "https://irtun.darklink.ir"}
    sampled = [{"group_ids": [3, 18, 19]} for _ in range(10)]
    allowed = [1, 2, 3, 6, 11, 12, 13, 14, 15, 16]
    chosen = pqs.choose_pasarguard_default_group_ids(panel, sampled, allowed_group_ids=allowed)
    assert chosen == allowed
    assert 18 not in chosen and 19 not in chosen


def test_choose_pasarguard_groups_prefers_valid_sampled_ids():
    panel = {"id": "panel_pasarguard_default", "url": "https://irtun.darklink.ir"}
    sampled = [{"group_ids": [1, 2, 3, 6]} for _ in range(5)]
    allowed = [1, 2, 3, 6, 11, 12]
    assert pqs.choose_pasarguard_default_group_ids(panel, sampled, allowed_group_ids=allowed) == [1, 2, 3, 6]


def test_pasarguard_create_retries_on_group_404(monkeypatch):
    server.PASARGUARD_GROUP_CACHE["pg_test_retry"] = [3, 18, 19]
    posts = []

    def fake_urlopen(req, timeout=10, context=None):
        if req.get_method() == "GET" and "/api/user/" in req.full_url:
            raise urllib.error.HTTPError(req.full_url, 404, "Not Found", None, io.BytesIO(b'{"detail":"User not found"}'))
        if req.get_method() == "GET" and "/api/groups/simple" in req.full_url:
            return _FakeResp({"groups": [{"id": 1, "name": "all"}, {"id": 2, "name": "Tak"}, {"id": 3, "name": "Wair"}]})
        if req.get_method() == "GET" and "/api/users" in req.full_url:
            return _FakeResp({"users": [{"group_ids": [3, 18, 19]}]})
        if req.get_method() == "POST" and req.full_url.endswith("/api/user"):
            body = json.loads(req.data.decode("utf-8"))
            posts.append(body["group_ids"])
            if 18 in body["group_ids"]:
                raise urllib.error.HTTPError(req.full_url, 404, "Not Found", None, io.BytesIO(b'{"detail":"Group not found"}'))
            return _FakeResp({"username": body["username"], "subscription_url": "/sub/ok"}, status=201)
        raise AssertionError(f"Unexpected call: {req.get_method()} {req.full_url}")

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    panel = {"id": "pg_test_retry", "name": "PG", "url": "https://irtun.darklink.ir", "apiKey": "k"}
    u = {"pin": "7060944516", "name": "hamed m", "traffic_total_bytes": 53687091200, "traffic_remaining_bytes": 53687091200, "active": True}
    sub, uname, _ = server.sync_pasarguard_user(panel, u, "hamedm_7060944516", "7060944516", 53687091200, 1800541701, allow_create=True)
    assert posts == [[3, 18, 19], [1, 2, 3]]
    assert uname == "hamedm_7060944516"
    assert sub == "https://irtun.darklink.ir/sub/ok"
    server.PASARGUARD_GROUP_CACHE.pop("pg_test_retry", None)
