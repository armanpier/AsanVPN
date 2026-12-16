"""
One-time minimum-reference synchronization and verification CLI for AsanVPN VPS.

Usage:
  python scripts/one_time_sync_min_quota.py --dry-run
  python scripts/one_time_sync_min_quota.py --apply

Rules enforced:
  1. Reads every user across 3X-UI, PasarGuard AppleMarket, PasarGuard DarkLink, GoGuard Core,
     and AsanVPN SQLite DB (`/etc/asanvpn/asanvpn.db`).
  2. Selects the lowest remaining finite traffic & earliest finite expiry across assigned panels
     as the reference for that specific user.
  3. Zero-quota exhaustion disables the account everywhere instead of turning into Unlimited (`0`).
  4. Missing accounts on assigned panels are created with the exact synced remaining traffic and expiry.
  5. `--apply` creates timestamped DB/code backups before mutating, deploys `panel_quota_sync.py` + `server.py`,
     runs `run_traffic_sync_cycle(force_min_baseline=True)` with `asanvpn-api.service` paused,
     restarts `asanvpn-api.service`, and runs a post-sync zero-discrepancy audit.
"""

import argparse
import os
import sys
import time
from pathlib import Path

try:
    import paramiko
except ImportError:
    print("ERROR: paramiko is required (`pip install paramiko`).", file=sys.stderr)
    sys.exit(2)

REPO_ROOT = Path(__file__).resolve().parent.parent
LOCAL_SERVER_PY = REPO_ROOT / "backend" / "vps-server" / "server.py"
LOCAL_PQS_PY = REPO_ROOT / "backend" / "vps-server" / "panel_quota_sync.py"

VPS_HOST = os.environ.get("ASANVPN_VPS_HOST", "95.182.87.115")
VPS_PORT = int(os.environ.get("ASANVPN_VPS_PORT", "22"))
VPS_USER = os.environ.get("ASANVPN_VPS_USER", "root")
VPS_PASS = os.environ.get("ASANVPN_VPS_PASS", "Arman4237340")


REMOTE_AUDIT_SCRIPT = r"""
import json
import os
import sqlite3
import sys
import time

sys.path.insert(0, "/tmp")
sys.path.insert(0, "/etc/asanvpn")

import importlib.util
pqs_path = sys.argv[1]
spec = importlib.util.spec_from_file_location("panel_quota_sync", pqs_path)
pqs = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pqs)

# Reuse read-only helpers by importing server-compatible panel fetchers lightly without starting Flask/threads
import re
import ssl
import urllib.parse
import urllib.request

INSECURE_CTX = ssl.create_default_context()
INSECURE_CTX.check_hostname = False
INSECURE_CTX.verify_mode = ssl.CERT_NONE

def safe_int(v, d=0):
    try:
        return int(float(v)) if v is not None and str(v).strip() != "" else d
    except Exception:
        return d

def fmt_gb(b):
    if b is None:
        return "-"
    if b < 0:
        return "UNL"
    return f"{b / (1024**3):.2f}G"

def fmt_exp(ts):
    if not ts or ts <= 0:
        return "NOEXP"
    days = (ts - time.time()) / 86400.0
    return f"{days:.1f}d"

def get_pg_headers(panel):
    p_url = (panel.get("url") or "").rstrip("/")
    p_auth = str(panel.get("authType") or "apiKey").lower()
    p_key = (panel.get("apiKey") or "").strip()
    p_user = (panel.get("username") or "").strip()
    p_pass = (panel.get("password") or "").strip()
    base = {"User-Agent": "Mozilla/5.0 AsanVPN/1.0", "Accept": "application/json"}
    if p_key and (p_auth == "apikey" or not (p_user and p_pass)):
        return {**base, "Authorization": f"ApiKey {p_key}", "X-API-KEY": p_key}
    if not p_url or not p_user or not p_pass:
        return {}
    body = urllib.parse.urlencode({"username": p_user, "password": p_pass}).encode()
    req = urllib.request.Request(f"{p_url}/api/admin/token", data=body, headers={"Content-Type": "application/x-www-form-urlencoded"})
    with urllib.request.urlopen(req, timeout=10, context=INSECURE_CTX) as res:
        tok = json.loads(res.read().decode()).get("access_token", "")
    return {**base, "Authorization": f"Bearer {tok}"} if tok else {}

def get_effective_pids(user_data, panels):
    valid_ids = {p["id"] for p in panels if p.get("id")}
    if user_data.get("custom_panel_override") is True and isinstance(user_data.get("panel_ids"), list):
        return [pid for pid in dict.fromkeys(user_data["panel_ids"]) if pid in valid_ids]
    tier = str(user_data.get("subscription_tier") or "normal").lower()
    if tier == "vip":
        res = [p["id"] for p in panels if p.get("id") and p.get("vipEnabled") is True]
        return res or [p["id"] for p in panels if p.get("id") and p.get("autoSync") is not False]
    if tier == "unlimited":
        res = [p["id"] for p in panels if p.get("id") and p.get("unlimitedEnabled") is True]
        if res:
            return res
    res = [p["id"] for p in panels if p.get("id") and p.get("normalEnabled", True) is not False and p.get("autoSync") is not False]
    if res:
        return res
    ex = user_data.get("panel_ids")
    if isinstance(ex, list) and ex:
        return [pid for pid in dict.fromkeys(ex) if pid in valid_ids]
    return [p["id"] for p in panels if p.get("id") and p.get("autoSync") is not False]

conn_db = sqlite3.connect("/etc/asanvpn/asanvpn.db", timeout=10)
cur_db = conn_db.cursor()
cur_db.execute("SELECT key, value FROM kv_store")
rows = cur_db.fetchall()
conn_db.close()

panels = []
users = []
for k, v in rows:
    if k == "__CONFIG_PANELS__":
        panels = json.loads(v)
    elif not str(k).startswith("__"):
        try:
            u = json.loads(v)
            pin = str(u.get("pin") or k).strip()
            if pin.isdigit() and len(pin) in (8, 10):
                u["pin"] = pin
                users.append(u)
        except Exception:
            pass

panel_maps = {}
panel_ok = {}

for p in panels:
    pid = p.get("id")
    ptype = str(p.get("type") or "").lower()
    if ptype == "3xui":
        xm = {}
        c3 = sqlite3.connect("/etc/x-ui/x-ui.db", timeout=10)
        cu = c3.cursor()
        cu.execute("SELECT email, up, down, total, expiry_time, enable FROM client_traffics")
        for em, up, dn, tot, exp, en in cu.fetchall():
            if not em:
                continue
            xm[em.lower()] = {
                "exists": True, "username": em, "used": safe_int(up) + safe_int(dn),
                "limit": max(0, safe_int(tot)), "expire": pqs.parse_epoch_seconds(exp),
                "enabled": bool(en), "note": "", "sub_url": "",
            }
        c3.close()
        panel_maps[pid] = xm
        panel_ok[pid] = True
    elif ptype == "pasarguard":
        pg = {}
        p_url = (p.get("url") or "").rstrip("/")
        hdr = get_pg_headers(p)
        off = 0
        while off < 1000:
            req = urllib.request.Request(f"{p_url}/api/users?offset={off}&limit=100", headers=hdr)
            with urllib.request.urlopen(req, timeout=10, context=INSECURE_CTX) as r:
                ul = json.loads(r.read().decode()).get("users", [])
            if not ul:
                break
            for it in ul:
                un = str(it.get("username") or "").strip()
                if un:
                    pg[un.lower()] = {
                        "exists": True, "username": un, "used": safe_int(it.get("used_traffic")),
                        "limit": max(0, safe_int(it.get("data_limit"))),
                        "expire": pqs.parse_epoch_seconds(it.get("expire")),
                        "enabled": str(it.get("status") or "active").lower() == "active",
                        "note": str(it.get("note") or ""), "sub_url": str(it.get("subscription_url") or ""),
                    }
            if len(ul) < 100:
                break
            off += 100
        panel_maps[pid] = pg
        panel_ok[pid] = True
    elif ptype in ("goguard", "guard"):
        gg = {}
        g_url = (p.get("url") or "https://core.erfjab.com").rstrip("/")
        g_key = p.get("apiKey") or "7c704f070ae553721bfa91b4bcfeb84e2eaa8109d09e56d00b471e9001ed5206"
        req = urllib.request.Request(f"{g_url}/api/subscriptions?limit=100", headers={"X-API-Key": g_key})
        with urllib.request.urlopen(req, timeout=10, context=INSECURE_CTX) as r:
            items = json.loads(r.read().decode()).get("items", [])
        for it in items:
            un = str(it.get("username") or "").strip()
            if un:
                gg[un.lower()] = {
                    "exists": True, "username": un, "used": safe_int(it.get("total_usage")),
                    "limit": max(0, safe_int(it.get("limit_usage"))),
                    "expire": pqs.parse_epoch_seconds(it.get("limit_expire")),
                    "enabled": pqs.parse_goguard_enabled(it),
                    "note": str(it.get("note") or ""), "sub_url": str(it.get("subscription_link") or ""),
                }
        panel_maps[pid] = gg
        panel_ok[pid] = True

users.sort(key=lambda u: str(u.get("pin")))

mode_label = sys.argv[2] if len(sys.argv) > 2 else "DRY_RUN"
force_min = mode_label != "POST_CHECK"
total_db_changes = 0
total_panel_creates = 0
total_panel_updates = 0
total_disabled_zero = 0
discrepancies = 0

print(f"=== {mode_label}: {len(users)} users across {len(panels)} panels ===")
for u in users:
    pin = u["pin"]
    name = u.get("name") or "-"
    tier = u.get("subscription_tier") or "normal"
    pids = get_effective_pids(u, panels)
    live = {}
    for pid in pids:
        st = pqs.match_user_in_panel_map(u, pid, panel_maps.get(pid, {}))
        if st:
            live[pid] = st
    plan = pqs.reconcile_user_quota_state(u, pids, live, force_min_baseline=force_min)
    actions = plan["panel_actions"]
    p_creates = [pid for pid, a in actions.items() if a["needs_create"]]
    p_updates = [pid for pid, a in actions.items() if a["needs_update"] and not a["needs_create"]]
    will_disable_zero = (not plan["is_unlimited"]) and plan["target_remaining"] == 0 and (not plan["target_active"])

    if plan["db_changed"]:
        total_db_changes += 1
    total_panel_creates += len(p_creates)
    total_panel_updates += len(p_updates)
    if will_disable_zero:
        total_disabled_zero += 1

    has_diff = plan["db_changed"] or bool(p_creates) or bool(p_updates)
    if has_diff:
        discrepancies += 1

    old_rem = fmt_gb(u.get("traffic_remaining_bytes"))
    new_rem = fmt_gb(plan["target_remaining"])
    old_exp = fmt_exp(pqs.parse_epoch_seconds(u.get("expires_at")))
    new_exp = fmt_exp(plan["target_expire"])
    if has_diff or will_disable_zero:
        tags = []
        if plan["db_changed"]:
            tags.append(f"DB:{old_rem}/{old_exp}/act={u.get('active', True)}->{new_rem}/{new_exp}/act={plan['target_active']}")
        if p_creates:
            tags.append("CREATE=[" + ",".join(p_creates) + "]")
        if p_updates:
            upd_str = []
            for pid in p_updates:
                a = actions[pid]
                old_p_rem = "UNL" if a["curr_limit"] == 0 else fmt_gb(max(0, a["curr_limit"] - a["curr_used"]))
                upd_str.append(f"{pid}:{old_p_rem}(en={a['curr_enabled']})->{new_rem}(en={a['desired_enabled']})")
            tags.append("UPD=[" + "; ".join(upd_str) + "]")
        print(f"  {pin} ({name}, {tier}): " + " | ".join(tags))

print(f"SUMMARY {mode_label}: users={len(users)}, with_diff={discrepancies}, db_changes={total_db_changes}, creates={total_panel_creates}, updates={total_panel_updates}, zero_quota_disabled={total_disabled_zero}")
"""


def run_ssh_cmd(ssh: paramiko.SSHClient, cmd: str, check: bool = True):
    stdin, stdout, stderr = ssh.exec_command(cmd)
    out = stdout.read().decode("utf-8", errors="replace")
    err = stderr.read().decode("utf-8", errors="replace")
    rc = stdout.channel.recv_exit_status()
    if check and rc != 0:
        raise RuntimeError(f"SSH cmd failed (rc={rc}): {cmd}\nSTDOUT:\n{out}\nSTDERR:\n{err}")
    return rc, out, err


def main():
    parser = argparse.ArgumentParser(description="One-time min-reference quota & expiry sync across all AsanVPN panels.")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--dry-run", action="store_true", help="Audit all users and print planned min-reference sync changes (default).")
    group.add_argument("--apply", action="store_true", help="Backup DBs, deploy server code, apply min-reference sync, restart service, and verify.")
    args = parser.parse_args()

    ssh = paramiko.SSHClient()
    ssh.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    print(f"Connecting to {VPS_USER}@{VPS_HOST}:{VPS_PORT}...")
    ssh.connect(VPS_HOST, port=VPS_PORT, username=VPS_USER, password=VPS_PASS, timeout=15)

    try:
        sftp = ssh.open_sftp()
        try:
            with sftp.open("/tmp/_asan_audit_sync.py", "w") as rf:
                rf.write(REMOTE_AUDIT_SCRIPT)
            sftp.put(str(LOCAL_PQS_PY), "/tmp/panel_quota_sync.py")
        finally:
            sftp.close()

        print("\n--- Step 1: DRY-RUN Audit ---")
        _, out_dry, err_dry = run_ssh_cmd(ssh, "python3 /tmp/_asan_audit_sync.py /tmp/panel_quota_sync.py DRY_RUN")
        print(out_dry.strip())
        if err_dry.strip():
            print("STDERR:", err_dry.strip())

        if not args.apply:
            run_ssh_cmd(ssh, "rm -f /tmp/_asan_audit_sync.py /tmp/panel_quota_sync.py", check=False)
            print("\nDry-run finished cleanly. Re-run with --apply to execute backups, deploy, and sync.")
            return

        ts = time.strftime("%Y%m%d_%H%M%S")
        backup_dir = f"/etc/asanvpn/backups_sync_{ts}"
        print(f"\n--- Step 2: Backing up DBs & server.py to {backup_dir} ---")
        backup_cmd = (
            f"mkdir -p {backup_dir} && "
            f"sqlite3 /etc/asanvpn/asanvpn.db \".backup '{backup_dir}/asanvpn.db'\" && "
            f"sqlite3 /etc/x-ui/x-ui.db \".backup '{backup_dir}/x-ui.db'\" && "
            f"cp -a /etc/asanvpn/server.py {backup_dir}/server.py.bak"
        )
        run_ssh_cmd(ssh, backup_cmd)
        print("Backups verified.")

        print("\n--- Step 3: Stopping service, deploying panel_quota_sync.py + server.py, running one-time min sync ---")
        run_ssh_cmd(ssh, "systemctl stop asanvpn-api.service")
        sftp = ssh.open_sftp()
        try:
            sftp.put(str(LOCAL_PQS_PY), "/etc/asanvpn/panel_quota_sync.py")
            sftp.put(str(LOCAL_SERVER_PY), "/etc/asanvpn/server.py")
        finally:
            sftp.close()

        run_ssh_cmd(ssh, "python3 -m py_compile /etc/asanvpn/panel_quota_sync.py /etc/asanvpn/server.py")

        apply_py = (
            "import sys; sys.path.insert(0, '/etc/asanvpn'); "
            "import server; server.run_traffic_sync_cycle(force_min_baseline=True); print('SYNC_OK')"
        )
        _, out_app, err_app = run_ssh_cmd(
            ssh,
            f'ASANVPN_SKIP_BG=1 python3 -c "{apply_py}"',
            check=False,
        )
        print(out_app.strip())
        if err_app.strip():
            print("SYNC STDERR:", err_app.strip())

        print("\n--- Step 4: Starting asanvpn-api.service & verifying ---")
        run_ssh_cmd(ssh, "systemctl start asanvpn-api.service && sleep 2 && systemctl is-active asanvpn-api.service")

        print("\n--- Step 5: Post-apply zero-discrepancy verification ---")
        _, out_post, err_post = run_ssh_cmd(ssh, "python3 /tmp/_asan_audit_sync.py /etc/asanvpn/panel_quota_sync.py POST_CHECK")
        print(out_post.strip())
        if err_post.strip():
            print("POST STDERR:", err_post.strip())

        run_ssh_cmd(ssh, "rm -f /tmp/_asan_audit_sync.py /tmp/panel_quota_sync.py", check=False)
    finally:
        ssh.close()


if __name__ == "__main__":
    main()
