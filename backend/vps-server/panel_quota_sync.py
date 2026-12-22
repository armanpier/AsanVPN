"""
Cross-panel quota, remaining traffic, and expiration date reconciliation helpers.

Shared cleanly by:
1. `server.py` (10-minute background delta sync & immediate admin/user syncs)
2. `scripts/one_time_sync_min_quota.py` (initial one-time min-reference sync across all panels)
3. Unit tests (`scripts/test_panel_quota_sync.py`)
"""

import re
import time
from datetime import datetime, timezone

MIN_DISABLED_FINITE_LIMIT_BYTES = 1024
QUOTA_DIFF_TOLERANCE_BYTES = 64 * 1024
EXPIRE_DIFF_TOLERANCE_SEC = 60
BACKGROUND_SYNC_INTERVAL_SEC = 600


def parse_epoch_seconds(val) -> int:
    """Normalizes int/float/ms/ISO-8601 expiration timestamps into UNIX epoch seconds (0 = unlimited)."""
    if val is None or val == "":
        return 0
    if isinstance(val, (int, float)):
        iv = int(val)
        return iv // 1000 if iv > 10**12 else max(0, iv)
    s = str(val).strip()
    if not s:
        return 0
    if s.isdigit():
        iv = int(s)
        return iv // 1000 if iv > 10**12 else max(0, iv)
    try:
        dt = datetime.fromisoformat(s.replace("Z", "+00:00"))
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        return max(0, int(dt.timestamp()))
    except Exception:
        return 0


def parse_goguard_enabled(item: dict) -> bool:
    """Resolves active/enabled boolean cleanly from GoGuard /api/subscriptions items."""
    if not isinstance(item, dict):
        return True
    if "enabled" in item and item.get("enabled") is not None:
        return bool(item.get("enabled"))
    st = item.get("status")
    if st is None:
        return True
    if isinstance(st, bool):
        return st
    s = str(st).strip().lower()
    if s in ("0", "false", "disabled", "inactive", "expired", "limited"):
        return False
    return True


def is_conflicting_pin_username(username: str, pin: str) -> bool:
    """Returns True if username ends with `_DIGITS` (6-12 digits) belonging to a DIFFERENT PIN."""
    if not username or not pin:
        return False
    m = re.search(r"_(\d{6,12})$", str(username).strip())
    if not m:
        return False
    suf = m.group(1)
    pin_suffix = pin[-6:] if len(pin) >= 6 else pin
    return suf != pin and suf != pin_suffix


def match_user_in_panel_map(user_data: dict, panel_id: str, panel_map: dict):
    """
    Finds a user's live record inside a single panel's dict `{lower_username: stat_dict}`
    STRICTLY using `remote_panel_mappings`, explicit PIN, or unique `_PIN6` suffix.
    Never matches loose display names (`clean_name in ident`) or usernames stamped with another user's PIN.
    """
    if not isinstance(panel_map, dict) or not panel_map:
        return None

    pin = str(user_data.get("pin") or "").strip()
    pin_suffix = pin[-6:] if len(pin) >= 6 else ""

    mappings = user_data.get("remote_panel_mappings") or {}
    if isinstance(mappings, dict):
        mp = mappings.get(panel_id)
        if isinstance(mp, dict):
            mapped_u = str(mp.get("username") or "").strip().lower()
            if mapped_u and mapped_u in panel_map and not is_conflicting_pin_username(mapped_u, pin):
                return panel_map[mapped_u]

    if pin:
        for cand in (f"user_{pin}", f"user_{pin_suffix}" if pin_suffix else ""):
            if cand and cand in panel_map:
                return panel_map[cand]

        for uname_l, stat in panel_map.items():
            note_s = str(stat.get("note") or "")
            if f"AsanVPN:{pin}" in note_s or re.search(rf"(?<!\d){re.escape(pin)}(?!\d)", note_s):
                return stat
            if re.search(rf"(?<!\d){re.escape(pin)}(?!\d)", uname_l):
                return stat
            if pin_suffix and uname_l.endswith(f"_{pin_suffix}"):
                return stat

    return None


def compute_panel_target_limit(panel_used: int, target_remaining: int, is_unlimited: bool) -> int:
    """
    Computes the upstream panel's `limit` (`data_limit` / `limit_usage` / `total`)
    needed so its remaining traffic equals `target_remaining` while preserving `panel_used`.
    Never returns `0` for an exhausted finite user because panels treat `0` as Unlimited.
    """
    used = max(0, int(panel_used or 0))
    if is_unlimited or target_remaining < 0:
        return 0
    if target_remaining == 0:
        return max(used, MIN_DISABLED_FINITE_LIMIT_BYTES)
    return used + int(target_remaining)


def choose_pasarguard_default_group_ids(panel: dict, sampled_users: list = None, allowed_group_ids: list = None) -> list:
    """
    Selects safe non-empty PasarGuard group_ids using:
      1) Explicit panel configuration (`groupIds` / `group_ids`) intersected with `allowed_group_ids` (when known)
      2) Most frequent non-empty `group_ids` observed across sampled users ONLY when every ID is in `allowed_group_ids`
      3) Known panel defaults (`[4]` for AppleMarket, `[1, 2, 3, 6]` for DarkLink/TrafficFast) intersected with `allowed_group_ids`
      4) All `allowed_group_ids` when known
    Prevents ever provisioning PasarGuard accounts with legacy/disallowed IDs (HTTP 404 Group not found) or `group_ids=[]`.
    """
    from collections import Counter

    allowed_list = []
    if isinstance(allowed_group_ids, list):
        for g in allowed_group_ids:
            try:
                gi = int(g)
                if gi > 0 and gi not in allowed_list:
                    allowed_list.append(gi)
            except (TypeError, ValueError):
                pass
    allowed_set = set(allowed_list)

    explicit = (panel or {}).get("groupIds") or (panel or {}).get("group_ids")
    if isinstance(explicit, list) and explicit:
        exp_ids = [int(g) for g in explicit]
        if not allowed_set:
            return exp_ids
        filtered = [g for g in exp_ids if g in allowed_set]
        if filtered:
            return filtered

    if isinstance(sampled_users, list) and sampled_users:
        gid_counts = Counter()
        for u in sampled_users:
            if isinstance(u, dict) and isinstance(u.get("group_ids"), list) and u["group_ids"]:
                cand = tuple(int(g) for g in u["group_ids"])
                if not allowed_set or all(g in allowed_set for g in cand):
                    gid_counts[cand] += 1
        if gid_counts:
            return list(gid_counts.most_common(1)[0][0])

    if allowed_list:
        return list(allowed_list)

    p_id = str((panel or {}).get("id") or "").lower()
    p_url = str((panel or {}).get("url") or "").lower()
    sub_base = str((panel or {}).get("subBaseUrl") or "").lower()
    if "applemarket" in p_id or "applemarket" in p_url:
        return [4]
    if "pasarguard_default" in p_id or "darklink.ir" in p_url or "trafficfast.ir" in sub_base:
        return [1, 2, 3, 6]
    return []


def reconcile_user_quota_state(
    user_data: dict,
    assigned_panel_ids: list,
    live_panel_stats: dict,
    force_min_baseline: bool = False,
    tolerance_bytes: int = QUOTA_DIFF_TOLERANCE_BYTES,
    now_ts: int = None,
) -> dict:
    """
    Pure reconciliation engine computing:
      - `target_remaining`: synced remaining bytes (`-1` if unlimited, `>= 0` if finite)
      - `target_total`: canonical total quota in AsanVPN DB (`0` if unlimited, `> 0` if finite)
      - `target_expire`: canonical UNIX epoch expiry (`0` if unlimited/no-expiry)
      - `target_active`: False whenever finite quota reaches `0` (disables account cleanly)
      - `panel_actions`: per-panel desired state `{pid: {exists, needs_update, needs_create, ...}}`
      - `new_snapshots`: baseline snapshots `{pid: {"used", "limit", "expire"}}` for next 10m cycle
    """
    if now_ts is None:
        now_ts = int(time.time())

    prev_snaps = user_data.get("panel_usage_snapshots")
    has_baseline = (not force_min_baseline) and isinstance(prev_snaps, dict) and len(prev_snaps) > 0

    existing_stats = {}
    for pid in assigned_panel_ids:
        st = live_panel_stats.get(pid)
        if st and st.get("exists", True):
            lim = max(0, int(st.get("limit") or 0))
            used = max(0, int(st.get("used") or 0))
            exp = parse_epoch_seconds(st.get("expire"))
            rem = max(0, lim - used) if lim > 0 else -1
            existing_stats[pid] = {
                **st,
                "limit": lim,
                "used": used,
                "expire": exp,
                "rem": rem,
                "enabled": bool(st.get("enabled", True)),
            }

    # Exclude 1024-byte disabled sentinel placeholders from dragging an active user's quota to ~0
    # whenever at least one other panel (or DB) holds real finite quota > 1024 bytes.
    raw_finite = [(pid, st) for pid, st in existing_stats.items() if st["limit"] > 0]
    has_real_finite = any(st["limit"] > 1024 for _, st in raw_finite)
    db_total_chk = max(0, int(user_data.get("traffic_total_bytes") or 0))
    db_rem_chk = int(user_data.get("traffic_remaining_bytes") or 0) if user_data.get("traffic_remaining_bytes") is not None else -1
    if has_real_finite or (db_total_chk > 1024 and db_rem_chk > 1024):
        finite_panels = [(pid, st) for pid, st in raw_finite if not (st["limit"] <= 1024 and not st["enabled"])]
    else:
        finite_panels = raw_finite
    finite_exps = [st["expire"] for st in existing_stats.values() if st["expire"] > 1_000_000_000]

    db_total = max(0, int(user_data.get("traffic_total_bytes") or 0))
    db_rem_raw = user_data.get("traffic_remaining_bytes")
    db_rem = int(db_rem_raw) if db_rem_raw is not None else (-1 if db_total <= 0 else db_total)
    db_exp = parse_epoch_seconds(user_data.get("expires_at"))

    if not has_baseline:
        # Initial one-time min-reference reconciliation:
        # Lowest remaining finite traffic & earliest finite expiry across panels win.
        if finite_panels:
            ref_pid, ref_st = min(finite_panels, key=lambda kv: (kv[1]["rem"], -kv[1]["used"]))
            target_rem = ref_st["rem"]
            # Preserve the canonical total quota bought by the user (e.g. 20 GiB) instead of shrinking
            # traffic_total_bytes to a single panel's smaller remaining-adjusted limit.
            ref_total = max(db_total, ref_st["limit"], target_rem) if db_total > 0 else ref_st["limit"]
        elif db_total > 0:
            target_rem = max(0, db_rem)
            ref_total = db_total
        else:
            target_rem = -1
            ref_total = 0

        if finite_exps:
            target_exp = min(finite_exps)
        elif db_exp > 1_000_000_000:
            target_exp = db_exp
        else:
            target_exp = 0
    else:
        # Continuous 10-minute delta sync:
        # Captures latest usage deltas on whichever panel(s) the user connected to,
        # plus any external reduction made directly on a panel.
        total_delta_used = 0
        external_finite_rems = []
        changed_exps = []

        for pid, st in existing_stats.items():
            prev = prev_snaps.get(pid) or {}
            prev_used = max(0, int(prev.get("used") or 0))
            prev_lim = max(0, int(prev.get("limit") or 0))
            prev_exp = parse_epoch_seconds(prev.get("expire"))

            delta_u = max(0, st["used"] - prev_used)
            total_delta_used += delta_u

            if st["limit"] > 0 and not (st["limit"] <= 1024 and not st["enabled"] and (db_rem > 1024 or any(x["limit"] > 1024 for _, x in finite_panels))):
                if prev_lim > 0 and abs(st["limit"] - prev_lim) > tolerance_bytes:
                    external_finite_rems.append(st["rem"])
                elif st["rem"] >= 0:
                    external_finite_rems.append(st["rem"])

            if prev_exp > 0 and st["expire"] > 1_000_000_000 and abs(st["expire"] - prev_exp) > EXPIRE_DIFF_TOLERANCE_SEC:
                changed_exps.append(st["expire"])
            elif prev_exp == 0 and st["expire"] > 1_000_000_000 and db_exp == 0:
                changed_exps.append(st["expire"])

        if db_total > 0 or finite_panels:
            base_rem = db_rem if (db_total > 0 and db_rem >= 0) else (
                min(st["rem"] for _, st in finite_panels) if finite_panels else 0
            )
            delta_rem = max(0, base_rem - total_delta_used)
            if external_finite_rems:
                min_panel_rem = min(external_finite_rems)
                target_rem = min(delta_rem, min_panel_rem)
            else:
                target_rem = delta_rem

            if db_total > 0:
                # Grow canonical total only if panels clearly recorded more cumulative baseline,
                # otherwise preserve canonical total and reflect exact remaining bytes.
                ref_total = max(db_total, target_rem)
            else:
                ref_total = max((st["limit"] for _, st in finite_panels), default=0)
        else:
            target_rem = -1
            ref_total = 0

        if changed_exps:
            target_exp = min(changed_exps)
        elif db_exp > 1_000_000_000:
            target_exp = min([db_exp] + finite_exps) if finite_exps else db_exp
        elif finite_exps:
            target_exp = min(finite_exps)
        else:
            target_exp = 0

    is_unlimited = target_rem < 0 or ref_total <= 0
    is_expired = bool(target_exp > 1_000_000_000 and target_exp <= now_ts)
    if not is_unlimited and target_rem == 0:
        # Exhausted finite quota -> MUST disable user account everywhere (never turn into unlimited)
        target_active = False
    else:
        target_active = bool(user_data.get("active", True))
        # Auto-heal accidental non-manual disable whenever valid quota & expiry remain.
        # Explicit admin disables set manually_disabled=True and are strictly preserved.
        if (
            not target_active
            and not is_expired
            and (is_unlimited or target_rem > 0)
            and user_data.get("manually_disabled") is not True
        ):
            target_active = True

    panel_actions = {}
    new_snapshots = {}
    any_remote_update_needed = False

    for pid in assigned_panel_ids:
        st = existing_stats.get(pid)
        exists = st is not None
        curr_used = st["used"] if st else 0
        curr_limit = st["limit"] if st else 0
        curr_exp = st["expire"] if st else 0
        curr_enabled = st["enabled"] if st else True

        desired_limit = compute_panel_target_limit(curr_used, target_rem, is_unlimited)
        desired_exp = target_exp
        desired_enabled = target_active

        if not exists:
            needs_update = True
        else:
            limit_drift = (
                (desired_limit == 0 and curr_limit != 0)
                or (desired_limit > 0 and (curr_limit == 0 or abs(curr_limit - desired_limit) > tolerance_bytes))
            )
            exp_drift = (
                (desired_exp > 1_000_000_000 and abs(curr_exp - desired_exp) > EXPIRE_DIFF_TOLERANCE_SEC)
                or (desired_exp == 0 and curr_exp > 1_000_000_000)
            )
            status_drift = desired_enabled != curr_enabled
            needs_update = bool(limit_drift or exp_drift or status_drift)

        if needs_update:
            any_remote_update_needed = True

        panel_actions[pid] = {
            "exists": exists,
            "needs_create": not exists,
            "needs_update": needs_update,
            "curr_used": curr_used,
            "curr_limit": curr_limit,
            "curr_exp": curr_exp,
            "curr_enabled": curr_enabled,
            "desired_limit": desired_limit,
            "desired_expire": desired_exp,
            "desired_enabled": desired_enabled,
            "username": st.get("username") if st else "",
            "sub_url": st.get("sub_url") if st else "",
        }
        new_snapshots[pid] = {
            "used": curr_used,
            "limit": desired_limit,
            "expire": desired_exp,
        }

    db_changed = (
        int(user_data.get("traffic_total_bytes") or 0) != ref_total
        or user_data.get("traffic_remaining_bytes") != target_rem
        or parse_epoch_seconds(user_data.get("expires_at")) != target_exp
        or bool(user_data.get("active", True)) != target_active
    )

    return {
        "target_remaining": target_rem,
        "target_total": ref_total,
        "target_expire": target_exp,
        "target_active": target_active,
        "is_unlimited": is_unlimited,
        "panel_actions": panel_actions,
        "new_snapshots": new_snapshots,
        "any_remote_update_needed": any_remote_update_needed,
        "db_changed": db_changed,
    }
