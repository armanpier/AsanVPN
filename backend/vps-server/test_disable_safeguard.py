import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import panel_quota_sync as pqs


def test_disabled_1024_sentinel_does_not_zero_active_user():
    now = int(time.time())
    user = {
        "pin": "5861428239",
        "active": True,
        "traffic_total_bytes": 16_000_000_000,
        "traffic_remaining_bytes": 6_000_000_000,
        "expires_at": now + 86400 * 10,
        "panel_usage_snapshots": {
            "panel_goguard_default": {"used": 10_000_000_000, "limit": 16_000_000_000, "expire": now + 86400 * 10},
            "panel_rebecca_default": {"used": 0, "limit": 1024, "expire": now + 86400 * 10},
        },
    }
    live = {
        "panel_goguard_default": {"exists": True, "used": 10_000_000_000, "limit": 16_000_000_000, "expire": now + 86400 * 10, "enabled": True},
        "panel_rebecca_default": {"exists": True, "used": 0, "limit": 1024, "expire": now + 86400 * 10, "enabled": False},
    }
    plan = pqs.reconcile_user_quota_state(user, list(live.keys()), live, now_ts=now)
    assert plan["target_remaining"] == 6_000_000_000
    assert plan["target_active"] is True


def test_auto_heals_accidental_disable_when_quota_and_expiry_valid():
    now = int(time.time())
    user = {
        "pin": "5861428239",
        "active": False,
        "manually_disabled": False,
        "traffic_total_bytes": 16_000_000_000,
        "traffic_remaining_bytes": 6_000_000_000,
        "expires_at": now + 86400 * 10,
        "panel_usage_snapshots": {
            "panel_goguard_default": {"used": 10_000_000_000, "limit": 16_000_000_000, "expire": now + 86400 * 10},
        },
    }
    live = {
        "panel_goguard_default": {"exists": True, "used": 10_000_000_000, "limit": 16_000_000_000, "expire": now + 86400 * 10, "enabled": False},
    }
    plan = pqs.reconcile_user_quota_state(user, ["panel_goguard_default"], live, now_ts=now)
    assert plan["target_active"] is True


def test_manual_disable_is_strictly_preserved():
    now = int(time.time())
    user = {
        "pin": "5861428239",
        "active": False,
        "manually_disabled": True,
        "disabled_reason": "manual_admin",
        "traffic_total_bytes": 16_000_000_000,
        "traffic_remaining_bytes": 6_000_000_000,
        "expires_at": now + 86400 * 10,
        "panel_usage_snapshots": {
            "panel_goguard_default": {"used": 10_000_000_000, "limit": 16_000_000_000, "expire": now + 86400 * 10},
        },
    }
    live = {
        "panel_goguard_default": {"exists": True, "used": 10_000_000_000, "limit": 16_000_000_000, "expire": now + 86400 * 10, "enabled": False},
    }
    plan = pqs.reconcile_user_quota_state(user, ["panel_goguard_default"], live, now_ts=now)
    assert plan["target_active"] is False


def test_exhausted_quota_still_disables_even_if_not_manual():
    now = int(time.time())
    user = {
        "pin": "15188776",
        "active": True,
        "traffic_total_bytes": 10_000_000_000,
        "traffic_remaining_bytes": 0,
        "expires_at": now + 86400 * 10,
        "panel_usage_snapshots": {
            "panel_pasarguard_default": {"used": 10_000_000_000, "limit": 10_000_000_000, "expire": now + 86400 * 10},
        },
    }
    live = {
        "panel_pasarguard_default": {"exists": True, "used": 10_000_000_000, "limit": 10_000_000_000, "expire": now + 86400 * 10, "enabled": True},
    }
    plan = pqs.reconcile_user_quota_state(user, ["panel_pasarguard_default"], live, now_ts=now)
    assert plan["target_remaining"] == 0
    assert plan["target_active"] is False


def test_initial_reconciliation_preserves_canonical_total_bytes():
    now = int(time.time())
    # User bought 20 GiB, used ~4.48 GiB on an older panel; another panel only carries limit=15.52 GiB (used=0).
    user = {
        "pin": "5861428239",
        "active": True,
        "traffic_total_bytes": 21_474_836_480,
        "traffic_remaining_bytes": 6_442_826_056,
        "expires_at": now + 86400 * 10,
        "panel_usage_snapshots": {},
    }
    live = {
        "panel_3xui_default": {"exists": True, "used": 0, "limit": 6_442_826_056, "expire": now + 86400 * 10, "enabled": True},
        "panel_goguard_default": {"exists": True, "used": 10_223_692_075, "limit": 16_666_518_131, "expire": now + 86400 * 10, "enabled": True},
    }
    plan = pqs.reconcile_user_quota_state(user, list(live.keys()), live, now_ts=now)
    assert plan["target_total"] == 21_474_836_480
    assert plan["target_remaining"] == 6_442_826_056
    assert plan["target_active"] is True
