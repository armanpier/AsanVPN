#!/usr/bin/env python3
"""
AsanVPN Standalone Edge Backend API Server & SSOT (Single Source of Truth)
Runs on VPS (Port 80) providing persistent, sub-millisecond API for mobile clients,
Admin Dashboard, Telegram Bot, and ArvanCloud Edge Gateway.
Zero external pip dependencies (Python 3 standard library: http.server, sqlite3, json, urllib, ssl, threading).
"""

import sys
import os
import re
import json
import sqlite3
import time
import base64
import logging
import threading
import ssl
import uuid
import secrets
import hmac
import hashlib
import subprocess
from http.server import HTTPServer, BaseHTTPRequestHandler
from socketserver import ThreadingMixIn
import urllib.parse
import urllib.request
import urllib.error
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import panel_quota_sync as pqs

# Configuration
PORT = 80
DB_PATH = "/etc/asanvpn/asanvpn.db"
BACKUP_PATH = "/etc/asanvpn/data.json"
DASHBOARD_HTML_PATH = "/etc/asanvpn/dashboard.html"
IOS_PORTAL_HTML_PATH = "/etc/asanvpn/ios_portal.html"
SUB_PUBLIC_BASE_URL = os.environ.get("ASANVPN_SUB_URL", "https://sub.asancloud.top").rstrip("/")
IOS_PUBLIC_BASE_URL = os.environ.get("ASANVPN_PUBLIC_URL", "https://asancloud.top").rstrip("/")
PANEL_SHORT_PREFIXES = {
    "panel_rebecca_default": "[RB]",
    "panel_pasarguard_default": "[PG]",
    "panel_pasarguard_applemarket": "[AM]",
    "panel_solidlayer_default": "[SL]",
    "panel_3xui_default": "[3X]",
    "panel_goguard_default": "[GG]",
}
ADMIN_PASSWORD = "Arman4237340"
SUPPORT_PHONE = "+989120000000"
SUPPORT_TELEGRAM = "AsanSupport"
APP_VERSION = "1.4.12"
APP_VERSION_CODE = 118
GITHUB_APK_URL = "https://github.com/armanpier/AsanVPN/releases/download/v1.4.12/AsanVPN-v1.4.12-universal.apk"
EDGE_SECRET = "asanvpn-edge-internal-secret-2026"
CLIENT_HMAC_SECRET = "AsanVpn_HmacSec_2026_SecureKey_9f8b2c"

DEFAULT_INITIAL_PANELS = [
    {
        "id": "panel_3xui_default",
        "name": "سرور ۳X-UI اصلی",
        "type": "3xui",
        "authType": "apiKey",
        "url": "https://85.202.207.115:14393/eX6Vvc2csV2GKtzmPF",
        "apiKey": "Wg6BrJKRiJzcNr4NKnjlxjZSAxMUIYkh7lzvWUDUQn3gxmW9",
        "subBaseUrl": "https://85.202.207.115:2016/xx11fs28c0ea3gr5/{subId}",
        "autoSync": True,
        "priority": 2,
        "userCount": 8,
        "createdAt": 1794227465
    },
    {
        "id": "panel_pasarguard_applemarket",
        "name": "اپل‌مارکت (AppleMarket)",
        "type": "pasarguard",
        "authType": "userPass",
        "url": "https://pl.applemarket13.ir",
        "username": "P9502331E507",
        "password": "AB!8c9c8e207dxy9$",
        "subBaseUrl": "https://cb13.farsistar.ir",
        "autoSync": True,
        "priority": 1,
        "userCount": 18,
        "createdAt": 1794900000
    },
    {
        "id": "panel_pasarguard_default",
        "name": "پاسارگاد (PasarGuard)",
        "type": "pasarguard",
        "authType": "apiKey",
        "url": "https://irtun.darklink.ir:8000",
        "apiKey": "pg_key_f85f5abb-13cc-4dc5-b3fc-8a77c2026e94",
        "subBaseUrl": "https://irsub.trafficfast.ir:9090",
        "autoSync": True,
        "priority": 2,
        "userCount": 11,
        "createdAt": 1794227484
    },
    {
        "id": "panel_goguard_default",
        "name": "سرور گوگارد (GoGuard Core)",
        "type": "goguard",
        "authType": "apiKey",
        "url": "https://core.erfjab.com",
        "apiKey": "7c704f070ae553721bfa91b4bcfeb84e2eaa8109d09e56d00b471e9001ed5206",
        "subBaseUrl": "https://versub.bertly.top",
        "autoSync": True,
        "priority": 3,
        "userCount": 12,
        "createdAt": 1792621000
    },
    {
        "id": "panel_solidlayer_default",
        "name": "سولیدلیر (SolidLayer Full)",
        "type": "solidlayer",
        "authType": "apiKey",
        "url": "https://app.solidlayerco.com",
        "apiKey": "e6230ad3b6bc9a471203256d4048ebfd1b8818def686b6978526d7cbb4828f70",
        "username": "armando",
        "password": "J#49q3y&z2fF4f",
        "subBaseUrl": "https://link.gridpointgo.com",
        "autoSync": True,
        "priority": 2,
        "normalEnabled": True,
        "vipEnabled": True,
        "unlimitedEnabled": False,
        "goguardServices": [4],
        "goguardServiceLabels": {"4": "Full"},
        "userCount": 0,
        "createdAt": 1797279000
    },
    {
        "id": "panel_rebecca_default",
        "name": "ربکا (Rebecca PRO)",
        "type": "rebecca",
        "authType": "apiKey",
        "url": "https://ultra.starzio.ir",
        "apiKey": "rk_e4kUeGh9WRTuKKh9InkPdIaG95xkIB2BLuK5QA1fHcA",
        "subBaseUrl": "https://ultra.starzio.ir",
        "autoSync": True,
        "priority": 1,
        "normalEnabled": True,
        "vipEnabled": True,
        "unlimitedEnabled": False,
        "serviceId": 1,
        "userCount": 0,
        "createdAt": 1797932000
    }
]

def resolve_panel_for_sub_url(url: str, panels: list):
    """
    Identifies the source panel for a subscription URL and returns (panel_id, panel_name, priority).
    Dynamically maps against live panels configuration so user dashboard priority changes are strictly honored.
    """
    if not url:
        return "panel_unknown", "External", 99

    url_lower = url.lower()

    # Precompute live priority and name map
    prio_map = {}
    name_map = {}
    for p in (panels or []):
        pid = p.get("id")
        if pid:
            prio_map[pid] = int(p.get("priority", 1))
            name_map[pid] = p.get("name")

    for p in (panels or []):
        p_sub = (p.get("subBaseUrl") or "").lower()
        p_url = (p.get("url") or "").lower()
        try:
            p_sub_host = urllib.parse.urlparse(p_sub).netloc.lower() if p_sub else ""
            p_url_host = urllib.parse.urlparse(p_url).netloc.lower() if p_url else ""
            u_host = urllib.parse.urlparse(url_lower).netloc.lower()
            if (p_sub_host and p_sub_host in u_host) or (p_url_host and p_url_host in u_host):
                pid = p.get("id", "")
                return pid, p.get("name", ""), prio_map.get(pid, int(p.get("priority", 1)))
        except Exception:
            pass
        if (p_sub and p_sub in url_lower) or (p_url and p_url in url_lower):
            pid = p.get("id", "")
            return pid, p.get("name", ""), prio_map.get(pid, int(p.get("priority", 1)))

    # Comprehensive fallback heuristics for all known domains
    if any(k in url_lower for k in ["starzio.ir", "rebecca"]):
        pid = "panel_rebecca_default"
        return pid, name_map.get(pid, "ربکا (Rebecca PRO)"), prio_map.get(pid, 2)
    elif any(k in url_lower for k in ["gridpointgo.com", "solidlayerco.com", "hyperlinklt.com", "hyperlinkbt.com", "solidlayer"]):
        pid = "panel_solidlayer_default"
        return pid, name_map.get(pid, "سولیدلیر (SolidLayer Full)"), prio_map.get(pid, 2)
    elif any(k in url_lower for k in ["bertly.top", "erfjab.com", "goguard", "fadaei.top", "sudopen.org"]):
        pid = "panel_goguard_default"
        return pid, name_map.get(pid, "سرور گوگارد (GoGuard Core)"), prio_map.get(pid, 1)
    elif any(k in url_lower for k in ["farsistar.ir", "applemarket", "applemarket13.ir"]):
        pid = "panel_pasarguard_applemarket"
        return pid, name_map.get(pid, "اپل‌مارکت (AppleMarket)"), prio_map.get(pid, 2)
    elif any(k in url_lower for k in ["85.202.207.115", ":2016", "3x"]):
        pid = "panel_3xui_default"
        return pid, name_map.get(pid, "سرور ۳X-UI اصلی"), prio_map.get(pid, 2)
    elif any(k in url_lower for k in ["trafficfast.ir", "darklink.ir", "pasarguard"]):
        pid = "panel_pasarguard_default"
        return pid, name_map.get(pid, "پاسارگاد (PasarGuard)"), prio_map.get(pid, 3)

    return "custom_panel", "سرور پشتیبان", 99

logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(message)s")

# SSL context that skips verification for remote self-signed or internal panel certs
INSECURE_SSL_CTX = ssl.create_default_context()
INSECURE_SSL_CTX.check_hostname = False
INSECURE_SSL_CTX.verify_mode = ssl.CERT_NONE

# Rate limiting storage for failed authentication attempts (IP and Device level)
RATE_LIMIT_STORE = {} # key -> {"count": int, "locked_until": int}
RATE_LIMIT_LOCK = threading.Lock()

def get_ip_subnet(ip: str) -> str:
    """Calculates IPv4 /24 subnet or returns clean IP. Excludes reverse proxy/internal addresses."""
    if not ip or ip in ("unknown", "127.0.0.1", "::1", "localhost"):
        return ""
    if ip.startswith("37.32.") or ip.startswith("185.143."):
        return ""
    if "." in ip:
        parts = ip.split(".")
        if len(parts) >= 3:
            return ".".join(parts[:3]) + ".0/24"
    return ip

def check_rate_limit(ip_key: str, dev_key: str) -> tuple:
    """Check if either IP or Device is locked out. Returns (is_locked, remaining_seconds)."""
    now = int(time.time())
    with RATE_LIMIT_LOCK:
        for k in [ip_key, dev_key]:
            if k and k in RATE_LIMIT_STORE:
                entry = RATE_LIMIT_STORE[k]
                if entry.get("locked_until", 0) > now:
                    return True, entry["locked_until"] - now
    return False, 0

def record_failed_attempt(ip_key: str, dev_key: str) -> tuple:
    """Record failure and lock out if threshold reached. Returns (locked, remaining_seconds, remaining_attempts)."""
    now = int(time.time())
    with RATE_LIMIT_LOCK:
        dev_entry = RATE_LIMIT_STORE.setdefault(dev_key, {"count": 0, "locked_until": 0}) if dev_key else None
        ip_entry = RATE_LIMIT_STORE.setdefault(ip_key, {"count": 0, "locked_until": 0}) if ip_key else None

        dev_count = (dev_entry["count"] + 1) if dev_entry else 1
        ip_count = (ip_entry["count"] + 1) if ip_entry else 1

        if dev_entry:
            dev_entry["count"] = dev_count
        if ip_entry:
            ip_entry["count"] = ip_count

        if (dev_entry and dev_count >= 3) or (ip_entry and ip_count >= 5):
            lock_until = now + 1800 # 30 min lockout
            if dev_entry:
                dev_entry["locked_until"] = lock_until
            if ip_entry:
                ip_entry["locked_until"] = lock_until
            return True, 1800, 0

        rem = max(0, 3 - dev_count) if dev_entry else max(0, 5 - ip_count)
        return False, 0, rem

def clear_rate_limit(ip_key: str = "", dev_key: str = "", clear_all: bool = False):
    """Clear failed attempts upon successful login or admin reset."""
    with RATE_LIMIT_LOCK:
        if clear_all:
            RATE_LIMIT_STORE.clear()
            return
        if ip_key and ip_key in RATE_LIMIT_STORE:
            del RATE_LIMIT_STORE[ip_key]
        if dev_key and dev_key in RATE_LIMIT_STORE:
            del RATE_LIMIT_STORE[dev_key]

def is_secure_10digit_pin(pin: str) -> bool:
    if not isinstance(pin, str) or len(pin) != 10 or not pin.isdigit():
        return False
    if len(set(pin)) < 6:
        return False
    for i in range(len(pin) - 2):
        if pin[i] == pin[i+1] == pin[i+2]:
            return False
    for i in range(len(pin) - 2):
        d1, d2, d3 = int(pin[i]), int(pin[i+1]), int(pin[i+2])
        if (d2 == d1 + 1 and d3 == d2 + 1) or (d2 == d1 - 1 and d3 == d2 - 1):
            return False
    if pin[:5] == pin[5:]:
        return False
    if pin[:2] * 5 == pin:
        return False
    if pin[0] == pin[1] and pin[2] == pin[3] and pin[4] == pin[5] and pin[6] == pin[7] and pin[8] == pin[9]:
        return False
    if pin == pin[::-1]:
        return False
    return True

def is_valid_pin_format(pin: str) -> bool:
    if not pin or not isinstance(pin, str):
        return False
    pin = pin.strip()
    return pin.isdigit() and len(pin) in (8, 10)

def verify_client_signature(pin: str, headers) -> tuple:
    """
    Verifies cryptographic client request signature (HMAC-SHA256) and timestamp.
    Returns (is_valid: bool, error_message_fa: str).
    """
    sig = (headers.get("X-App-Signature") or headers.get("x-app-signature") or "").strip()
    ts_str = (headers.get("X-App-Timestamp") or headers.get("x-app-timestamp") or "").strip()

    if sig and ts_str:
        try:
            ts = int(ts_str)
            now = int(time.time())
            if abs(now - ts) > 900:  # 15 minutes window for clock drift tolerance
                return False, "اعتبار زمانی درخواست منقضی شده است. لطفاً تاریخ و ساعت دستگاه خود را تنظیم نمایید."
            payload = f"{pin}:{ts}"
            expected = hmac.new(CLIENT_HMAC_SECRET.encode("utf-8"), payload.encode("utf-8"), hashlib.sha256).hexdigest()
            if not hmac.compare_digest(sig.lower(), expected.lower()):
                return False, "امضای امنیتی درخواست نامعتبر است."
            return True, ""
        except Exception:
            return False, "خطا در ارزیابی امضای امنیتی درخواست."
    return True, ""

# ==========================================
# PRIVACY-SAFE TELEMETRY & PANEL HEALTH MONITOR
# ==========================================
_TELEMETRY_LOCK = threading.Lock()
_PANEL_HEALTH_STATE = {}  # panel_id -> {"sync_anomaly_until": int, "sync_reason": str, "samples": [(ts, cohort, ok, fail, stages_dict)]}
_PANEL_OUTAGE_WINDOW_SEC = 900  # 15 minutes rolling consensus window
_MAX_TELEMETRY_REPORTS = 200

_TEL_URI_RE = re.compile(r'(?i)\b(?:vless|vmess|trojan|ss|shadowsocks|hysteria2?|hy2|tuic|wireguard|wg)://\S+')
_TEL_URL_RE = re.compile(r'(?i)https?://([a-zA-Z0-9.-]+)(?::\d+)?(?:/[^\s"\'<>]*)?')
_TEL_ALLOWED_HOSTS = {"cp.cloudflare.com", "www.gstatic.com", "www.google.com", "gemini.google.com", "www.youtube.com", "cloudflare.com", "speed.cloudflare.com"}
_TEL_UUID_RE = re.compile(r'\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b')
_TEL_IPV4_RE = re.compile(r'\b(?:\d{1,3}\.){3}\d{1,3}\b')
_TEL_IPV6_RE = re.compile(r'(?<![0-9a-fA-F:])(?:[0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F]{0,4}(?![0-9a-fA-F:])')
_TEL_SECRET_RE = re.compile(r'(?i)\b(secretkey|publickey|privatekey|password|apikey|api_key|token|auth|pbk|sid|subid|uuid)\s*[:=]\s*[^\s,;}"\']+')
_TEL_QUERY_SECRET_RE = re.compile(r'(?i)([?&](?:token|key|secret|password|auth|pbk|sid|sub|uuid|id)=)[^&\s"\']+')
_TEL_SUB_PATH_RE = re.compile(r'(?i)/sub/[^\s"\'/?#]+')
_TEL_USER_REF_RE = re.compile(r'(?i)\b(?:pin|tg|telegram|user)[_:= ]*\d{5,12}\b')
_TEL_LONG_DIGITS_RE = re.compile(r'\b\d{8,12}\b')


def sanitize_telemetry_text(text: str) -> str:
    s = str(text or "")
    s = _TEL_URI_RE.sub("[URI]", s)
    s = _TEL_URL_RE.sub(lambda m: f"https://{m.group(1).lower()}/[...]" if m.group(1).lower() in _TEL_ALLOWED_HOSTS else "[URL]", s)
    s = _TEL_SUB_PATH_RE.sub("/sub/[REDACTED]", s)
    s = _TEL_QUERY_SECRET_RE.sub(r"\1[REDACTED]", s)
    s = _TEL_SECRET_RE.sub(r"\1=[REDACTED]", s)
    s = _TEL_UUID_RE.sub("[UUID]", s)
    s = _TEL_IPV4_RE.sub("[IP]", s)
    s = _TEL_IPV6_RE.sub(lambda m: m.group(0) if re.fullmatch(r'\d{2}:\d{2}:\d{2}', m.group(0)) else "[IPV6]", s)
    s = _TEL_USER_REF_RE.sub("[USER_REF]", s)
    s = _TEL_LONG_DIGITS_RE.sub("[PIN]", s)
    return s[:237] + "..." if len(s) > 240 else s


def verify_telemetry_signature(cohort_id: str, headers, body: dict) -> bool:
    if not cohort_id or not re.fullmatch(r'[a-fA-F0-9]{8,32}', cohort_id):
        return False
    sig = str((headers.get("X-App-Signature") or headers.get("x-app-signature") or (body or {}).get("sig") or "")).strip()
    ts_str = str((headers.get("X-App-Timestamp") or headers.get("x-app-timestamp") or (body or {}).get("ts") or "")).strip()
    if not sig or not ts_str:
        return False
    try:
        ts = int(ts_str)
        if abs(int(time.time()) - ts) > 900:
            return False
        payload = f"telemetry:{cohort_id}:{ts}"
        expected = hmac.new(CLIENT_HMAC_SECRET.encode("utf-8"), payload.encode("utf-8"), hashlib.sha256).hexdigest()
        return hmac.compare_digest(sig.lower(), expected.lower())
    except Exception:
        return False


def get_telemetry_config() -> dict:
    default_cfg = {"enabled": True, "sample_percent": 25, "min_interval_sec": 1800}
    try:
        raw = db.get("__CONFIG_TELEMETRY__")
        if raw:
            parsed = json.loads(raw)
            if isinstance(parsed, dict):
                return {
                    "enabled": bool(parsed.get("enabled", True)),
                    "sample_percent": max(0, min(100, int(parsed.get("sample_percent", 25)))),
                    "min_interval_sec": max(60, min(86400, int(parsed.get("min_interval_sec", 1800)))),
                }
    except Exception:
        pass
    return default_cfg


def record_panel_sync_anomaly(panel_id: str, is_error: bool, reason: str = "", now_ts: int = None):
    if not panel_id:
        return
    now = int(now_ts if now_ts is not None else time.time())
    with _TELEMETRY_LOCK:
        entry = _PANEL_HEALTH_STATE.setdefault(panel_id, {"sync_anomaly_until": 0, "sync_reason": "", "samples": []})
        if is_error:
            entry["sync_anomaly_until"] = now + _PANEL_OUTAGE_WINDOW_SEC
            entry["sync_reason"] = str(reason or "sync_error")[:120]
        else:
            entry["sync_anomaly_until"] = 0
            entry["sync_reason"] = ""


def _record_panel_telemetry_samples_locked(cohort_id: str, panel_summaries: list, now: int):
    cutoff = now - _PANEL_OUTAGE_WINDOW_SEC
    for ps in panel_summaries or []:
        if not isinstance(ps, dict):
            continue
        pid = str(ps.get("panel_id") or "").strip()
        if not pid or pid == "unknown":
            continue
        ok_cnt = max(0, safe_int(ps.get("ok_count")))
        fail_cnt = max(0, safe_int(ps.get("fail_count")))
        stages = ps.get("stages") if isinstance(ps.get("stages"), dict) else {}
        entry = _PANEL_HEALTH_STATE.setdefault(pid, {"sync_anomaly_until": 0, "sync_reason": "", "samples": []})
        samples = [s for s in entry.get("samples", []) if s[0] >= cutoff]
        samples.append((now, cohort_id, ok_cnt, fail_cnt, {str(k)[:32]: safe_int(v) for k, v in stages.items()}))
        if len(samples) > 100:
            samples = samples[-100:]
        entry["samples"] = samples
        if ok_cnt > 0:
            entry["sync_anomaly_until"] = 0
            entry["sync_reason"] = ""


def is_panel_degraded(panel_id: str, now_ts: int = None) -> bool:
    if not panel_id:
        return False
    now = int(now_ts if now_ts is not None else time.time())
    cutoff = now - _PANEL_OUTAGE_WINDOW_SEC
    with _TELEMETRY_LOCK:
        entry = _PANEL_HEALTH_STATE.get(panel_id)
        if not entry:
            return False
        if int(entry.get("sync_anomaly_until") or 0) > now:
            return True
        samples = [s for s in entry.get("samples", []) if s[0] >= cutoff]
        entry["samples"] = samples
        if not samples:
            return False
        ok_cohorts = {s[1] for s in samples if s[2] > 0}
        fail_cohorts = {s[1] for s in samples if s[3] > 0 and s[2] == 0}
        total_fails = sum(s[3] for s in samples)
        return len(ok_cohorts) == 0 and len(fail_cohorts) >= 2 and total_fails >= 4


# ==========================================
# UNIVERSAL PANEL VERSION, COVERAGE & ALERTS
# ==========================================
PANELS_VERSION_KEY = "__CONFIG_PANELS_VERSION__"
PANEL_COVERAGE_KEY = "__PANEL_COVERAGE_STATUS__"
PANEL_ALERT_STATE_KEY = "__PANEL_ALERT_STATE__"
PANEL_STALE_NODE_TTL_SEC = 1800  # 30 minutes
PANEL_ALERT_MISSING_AGE_SEC = 900  # 15 minutes
PANEL_ALERT_COOLDOWN_SEC = 1800  # 30 minutes
_PANEL_AUDIT_LOCK = threading.Lock()
_TELEGRAM_ENV_PATH = "/root/asanvpn-bot/.env"


def get_panels_version() -> int:
    try:
        raw = db.get(PANELS_VERSION_KEY)
        if raw is not None and str(raw).strip().isdigit():
            return max(1, int(str(raw).strip()))
    except Exception:
        pass
    return 1


def bump_panels_version() -> int:
    next_ver = max(int(time.time()), get_panels_version() + 1)
    try:
        db.put(PANELS_VERSION_KEY, str(next_ver))
    except Exception as e:
        logging.warning(f"[PanelsVersion] Failed to bump version: {e}")
    return next_ver


def _is_user_active_for_audit(user_data: dict, now_ts: int) -> bool:
    if not isinstance(user_data, dict):
        return False
    pin = str(user_data.get("pin") or "").strip()
    if not (pin.isdigit() and len(pin) in (8, 10)):
        return False
    if user_data.get("active", True) is False:
        return False
    exp_ts = pqs.parse_epoch_seconds(user_data.get("expires_at"))
    if exp_ts and exp_ts > 1000000000 and exp_ts <= now_ts:
        return False
    total_b = safe_int(user_data.get("traffic_total_bytes"), 0)
    rem_raw = user_data.get("traffic_remaining_bytes")
    if total_b > 0 and rem_raw is not None and safe_int(rem_raw, 1) <= 0:
        return False
    return True


def _load_telegram_admin_config() -> tuple:
    """Loads BOT_TOKEN and ADMIN_IDS from env or /root/asanvpn-bot/.env (never hardcoded)."""
    bot_token = str(os.environ.get("BOT_TOKEN") or "").strip()
    admin_ids_raw = str(os.environ.get("ADMIN_IDS") or "").strip()
    if (not bot_token or not admin_ids_raw) and os.path.exists(_TELEGRAM_ENV_PATH):
        try:
            with open(_TELEGRAM_ENV_PATH, "r", encoding="utf-8") as ef:
                for line in ef:
                    line = line.strip()
                    if not line or line.startswith("#") or "=" not in line:
                        continue
                    k, v = line.split("=", 1)
                    k = k.strip()
                    v = v.strip().strip('"').strip("'")
                    if k == "BOT_TOKEN" and not bot_token:
                        bot_token = v
                    elif k == "ADMIN_IDS" and not admin_ids_raw:
                        admin_ids_raw = v
        except Exception as e:
            logging.warning(f"[PanelAlert] Failed reading Telegram env file: {e}")
    admin_ids = []
    for part in admin_ids_raw.split(","):
        part = part.strip()
        if part.lstrip("-").isdigit():
            try:
                admin_ids.append(int(part))
            except Exception:
                pass
    return bot_token, admin_ids


def _send_telegram_admin_message(text: str) -> bool:
    bot_token, admin_ids = _load_telegram_admin_config()
    if not bot_token or not admin_ids:
        return False
    sent_any = False
    url = f"https://api.telegram.org/bot{bot_token}/sendMessage"
    for chat_id in admin_ids:
        try:
            payload = json.dumps({
                "chat_id": chat_id,
                "text": text,
                "disable_web_page_preview": True,
            }, ensure_ascii=False).encode("utf-8")
            req = urllib.request.Request(
                url,
                data=payload,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=8, context=INSECURE_SSL_CTX) as res:
                if 200 <= res.status < 300:
                    sent_any = True
        except Exception as e:
            logging.warning(f"[PanelAlert] Telegram send failed for admin {chat_id}: {e}")
    return sent_any


def maybe_send_admin_panel_alert(coverage_report: dict, now_ts: int = None) -> dict:
    """
    Sends rate-limited Persian Telegram alerts to admins when a panel has:
    - > 1 missing eligible user, OR
    - any missing eligible user for >= 15 minutes (900s).
    Enforces 30-minute (1800s) per-panel cooldown and sends recovery notices when back to 100%.
    """
    now = int(now_ts if now_ts is not None else time.time())
    try:
        raw_state = db.get(PANEL_ALERT_STATE_KEY)
        alert_state = json.loads(raw_state) if raw_state else {}
        if not isinstance(alert_state, dict):
            alert_state = {}
    except Exception:
        alert_state = {}

    panels_cov = (coverage_report or {}).get("panels") or {}
    state_changed = False
    sent_events = []

    for pid, p_cov in panels_cov.items():
        if not isinstance(p_cov, dict):
            continue
        p_name = str(p_cov.get("panel_name") or pid)
        eligible = safe_int(p_cov.get("eligible_count"), 0)
        healthy = safe_int(p_cov.get("healthy_count"), 0)
        missing_users = p_cov.get("missing_users") or []
        missing_count = len(missing_users)
        stale_count = safe_int(p_cov.get("stale_count"), 0)
        missing_since = p_cov.get("last_missing_since")
        missing_age = (now - int(missing_since)) if (missing_since and missing_count > 0) else 0

        st = alert_state.get(pid) if isinstance(alert_state.get(pid), dict) else {}
        was_alerting = bool(st.get("alerting", False))
        last_alert_at = safe_int(st.get("last_alert_at"), 0)

        should_alert = (missing_count > 1) or (missing_count >= 1 and missing_age >= PANEL_ALERT_MISSING_AGE_SEC)

        if should_alert:
            if (now - last_alert_at) >= PANEL_ALERT_COOLDOWN_SEC:
                sample_lines = []
                for mu in missing_users[:6]:
                    mu_pin = str(mu.get("pin") or "")
                    mu_name = str(mu.get("name") or mu_pin)
                    mu_reason = str(mu.get("reason") or "missing")
                    sample_lines.append(f"• {mu_name} ({mu_pin}): {mu_reason}")
                if missing_count > 6:
                    sample_lines.append(f"• ... و {missing_count - 6} کاربر دیگر")
                mins = max(0, missing_age // 60)
                msg = (
                    f"⚠️ هشدار پوشش پنل: {p_name}\n"
                    f"وضعیت: {healthy}/{eligible} کاربر سالم"
                    + (f" • {stale_count} با کش موقت" if stale_count > 0 else "")
                    + f"\nکاربران بدون لینک: {missing_count} نفر"
                    + (f" (مدت اختلال: {mins} دقیقه)" if mins > 0 else "")
                    + "\n\n"
                    + "\n".join(sample_lines)
                )
                if _send_telegram_admin_message(msg):
                    sent_events.append({"panel_id": pid, "type": "alert", "missing": missing_count})
                alert_state[pid] = {"alerting": True, "last_alert_at": now}
                state_changed = True
        elif missing_count == 0 and was_alerting:
            msg = f"✅ رفع شد: پنل {p_name} دوباره کامل شد ({healthy}/{eligible} کاربر دارای لینک زنده)."
            if _send_telegram_admin_message(msg):
                sent_events.append({"panel_id": pid, "type": "recovery", "missing": 0})
            alert_state[pid] = {"alerting": False, "last_alert_at": last_alert_at}
            state_changed = True

    if state_changed:
        try:
            db.put(PANEL_ALERT_STATE_KEY, json.dumps(alert_state, ensure_ascii=False))
        except Exception as e:
            logging.warning(f"[PanelAlert] Failed persisting alert state: {e}")

    return {"sent": sent_events, "state": alert_state}


def _apply_stale_node_retention(
    user_data: dict,
    p_id: str,
    p_name: str,
    p_priority: int,
    fresh_nodes: list,
    reason_on_empty: str,
    now_ts: int,
) -> tuple:
    """
    Maintains per-panel `panel_nodes_cache` (30-min TTL) and `panel_fetch_status`.
    Returns (nodes_to_use, is_stale).
    """
    p_cache = user_data.get("panel_nodes_cache")
    if not isinstance(p_cache, dict):
        p_cache = {}
    p_status = user_data.get("panel_fetch_status")
    if not isinstance(p_status, dict):
        p_status = {}

    if fresh_nodes:
        capped = list(fresh_nodes[:150])
        p_cache[p_id] = {"nodes": capped, "updated_at": now_ts}
        p_status[p_id] = {
            "ok": True,
            "stale": False,
            "reason": "",
            "updated_at": now_ts,
            "node_count": len(capped),
        }
        user_data["panel_nodes_cache"] = p_cache
        user_data["panel_fetch_status"] = p_status
        return capped, False

    cached_entry = p_cache.get(p_id) if isinstance(p_cache.get(p_id), dict) else None
    cached_nodes = cached_entry.get("nodes") if cached_entry else None
    cached_ts = safe_int(cached_entry.get("updated_at"), 0) if cached_entry else 0

    if isinstance(cached_nodes, list) and cached_nodes and cached_ts > 0 and (now_ts - cached_ts) <= PANEL_STALE_NODE_TTL_SEC:
        retained = []
        for old_n in cached_nodes:
            if isinstance(old_n, dict):
                kept = dict(old_n)
                kept["panel_id"] = p_id
                kept["panel_name"] = p_name
                kept["panel_priority"] = p_priority
                retained.append(kept)
        if retained:
            p_status[p_id] = {
                "ok": False,
                "stale": True,
                "reason": "stale_fallback",
                "updated_at": now_ts,
                "cache_updated_at": cached_ts,
                "node_count": len(retained),
            }
            user_data["panel_nodes_cache"] = p_cache
            user_data["panel_fetch_status"] = p_status
            return retained, True

    p_status[p_id] = {
        "ok": False,
        "stale": False,
        "reason": reason_on_empty or "empty_sub",
        "updated_at": now_ts,
        "node_count": 0,
    }
    user_data["panel_nodes_cache"] = p_cache
    user_data["panel_fetch_status"] = p_status
    return [], False


def get_panel_coverage_snapshot() -> dict:
    try:
        raw = db.get(PANEL_COVERAGE_KEY)
        if raw:
            data = json.loads(raw)
            if isinstance(data, dict):
                return data
    except Exception:
        pass
    return {"updated_at": 0, "panels": {}}


def audit_and_heal_panel_coverage(
    panels: list = None,
    target_panel_id: str = None,
    attempt_heal: bool = True,
    trigger_alert: bool = True,
    now_ts: int = None,
) -> dict:
    """
    Universal coverage audit & auto-heal across all configured panels.
    Strictly respects tier rules (normal/vip/unlimited) and custom_panel_override=True locks.
    Saves report to __PANEL_COVERAGE_STATUS__ and triggers rate-limited Telegram admin alerts.
    """
    with _PANEL_AUDIT_LOCK:
        now = int(now_ts if now_ts is not None else time.time())
        if panels is None:
            raw_p = db.get("__CONFIG_PANELS__")
            try:
                panels = json.loads(raw_p) if raw_p else list(DEFAULT_INITIAL_PANELS)
            except Exception:
                panels = list(DEFAULT_INITIAL_PANELS)

        prev_cov = get_panel_coverage_snapshot()
        prev_panels_cov = prev_cov.get("panels") if isinstance(prev_cov.get("panels"), dict) else {}

        all_users = db.get_all_full_users()
        active_users = [u for u in all_users if _is_user_active_for_audit(u, now)]

        report_panels = dict(prev_panels_cov)
        target_pids = [target_panel_id] if target_panel_id else [p.get("id") for p in panels if p.get("id")]
        panels_by_id = {p.get("id"): p for p in panels if p.get("id")}

        # Keep existing cache untouched for non-targeted panels; drop deleted panels
        for old_pid in list(report_panels.keys()):
            if old_pid not in panels_by_id:
                del report_panels[old_pid]

        healed_total = 0

        for pid in target_pids:
            panel = panels_by_id.get(pid)
            if not panel:
                continue
            p_name = str(panel.get("name") or pid)
            eligible_count = 0
            healthy_count = 0
            stale_users = []
            missing_users = []

            for idx, u in enumerate(active_users):
                pin = str(u.get("pin") or "").strip()
                if not pin:
                    continue
                eff_pids = get_effective_panel_ids_for_user(u, panels)
                if pid not in eff_pids:
                    continue
                eligible_count += 1

                def _classify_user(u_rec: dict) -> tuple:
                    maps = u_rec.get("remote_panel_mappings") or {}
                    mp = maps.get(pid) if isinstance(maps, dict) else None
                    has_map = bool(isinstance(mp, dict) and (mp.get("subUrl") or mp.get("username")))
                    c_nodes = u_rec.get("cached_nodes") or []
                    live_node_cnt = sum(1 for n in c_nodes if isinstance(n, dict) and n.get("panel_id") == pid)
                    f_status = (u_rec.get("panel_fetch_status") or {}).get(pid) or {}
                    if has_map and live_node_cnt > 0:
                        if f_status.get("stale") is True:
                            return "stale", "stale_fallback"
                        return "healthy", ""
                    if not has_map:
                        return "missing", str(f_status.get("reason") or "missing_mapping")
                    return "missing", str(f_status.get("reason") or "empty_sub")

                state_kind, reason = _classify_user(u)
                if state_kind == "missing" and attempt_heal:
                    pre_ts = u.get("updated_at")
                    try:
                        healed_u = sync_user_to_panels(dict(u), target_panel_ids=[pid], allow_create=True)
                        fresh_raw = db.get(pin)
                        if fresh_raw and json.loads(fresh_raw).get("updated_at") == pre_ts:
                            db.put(pin, json.dumps(healed_u, ensure_ascii=False), sync_3xui=(panel.get("type") == "3xui"))
                            u = healed_u
                            active_users[idx] = healed_u
                        new_kind, new_reason = _classify_user(u)
                        if new_kind != "missing":
                            healed_total += 1
                        state_kind, reason = new_kind, new_reason
                    except Exception as he:
                        reason = f"heal_error:{type(he).__name__}"
                        logging.warning(f"[PanelAudit] Auto-heal failed for {pid}/{pin}: {he}")

                u_entry = {
                    "pin": pin,
                    "name": str(u.get("name") or pin),
                    "reason": reason,
                }
                if state_kind == "healthy":
                    healthy_count += 1
                elif state_kind == "stale":
                    stale_users.append(u_entry)
                else:
                    missing_users.append(u_entry)

            prev_p = prev_panels_cov.get(pid) if isinstance(prev_panels_cov.get(pid), dict) else {}
            if missing_users:
                last_missing_since = safe_int(prev_p.get("last_missing_since"), 0) or now
                status_str = "missing"
            elif stale_users:
                last_missing_since = None
                status_str = "stale"
            else:
                last_missing_since = None
                status_str = "ok"

            report_panels[pid] = {
                "panel_id": pid,
                "panel_name": p_name,
                "eligible_count": eligible_count,
                "healthy_count": healthy_count,
                "stale_count": len(stale_users),
                "missing_count": len(missing_users),
                "stale_users": stale_users[:30],
                "missing_users": missing_users[:30],
                "status": status_str,
                "last_missing_since": last_missing_since,
                "updated_at": now,
            }

        coverage_report = {
            "updated_at": now,
            "healed_count": healed_total,
            "panels": report_panels,
        }
        try:
            db.put(PANEL_COVERAGE_KEY, json.dumps(coverage_report, ensure_ascii=False))
        except Exception as e:
            logging.warning(f"[PanelAudit] Failed persisting coverage report: {e}")

        if trigger_alert:
            try:
                maybe_send_admin_panel_alert(coverage_report, now_ts=now)
            except Exception as ae:
                logging.warning(f"[PanelAudit] Alert hook error: {ae}")

        return coverage_report


def get_panel_health_snapshot(now_ts: int = None) -> dict:
    now = int(now_ts if now_ts is not None else time.time())
    cutoff = now - _PANEL_OUTAGE_WINDOW_SEC
    out = {}
    with _TELEMETRY_LOCK:
        for pid, entry in _PANEL_HEALTH_STATE.items():
            samples = [s for s in entry.get("samples", []) if s[0] >= cutoff]
            entry["samples"] = samples
            ok_total = sum(s[2] for s in samples)
            fail_total = sum(s[3] for s in samples)
            ok_cohorts = {s[1] for s in samples if s[2] > 0}
            fail_cohorts = {s[1] for s in samples if s[3] > 0 and s[2] == 0}
            sync_until = int(entry.get("sync_anomaly_until") or 0)
            degraded = (sync_until > now) or (len(ok_cohorts) == 0 and len(fail_cohorts) >= 2 and fail_total >= 4)
            stage_counts = {}
            for _, _, _, _, st in samples:
                for sk, sv in st.items():
                    stage_counts[sk] = stage_counts.get(sk, 0) + sv
            out[pid] = {
                "degraded": degraded,
                "sync_anomaly": sync_until > now,
                "sync_reason": entry.get("sync_reason") or "",
                "ok_count_15m": ok_total,
                "fail_count_15m": fail_total,
                "ok_cohorts_15m": len(ok_cohorts),
                "fail_cohorts_15m": len(fail_cohorts),
                "stages_15m": stage_counts,
            }
    return out


def sanitize_and_store_telemetry_report(raw_body: dict, now_ts: int = None) -> dict:
    now = int(now_ts if now_ts is not None else time.time())
    cohort_id = re.sub(r'[^a-fA-F0-9]', '', str(raw_body.get("cohort_id") or ""))[:16]
    panel_summaries = []
    for ps in (raw_body.get("panel_summary") or [])[:10]:
        if not isinstance(ps, dict):
            continue
        raw_stages = ps.get("stages") if isinstance(ps.get("stages"), dict) else {}
        panel_summaries.append({
            "panel_id": sanitize_telemetry_text(str(ps.get("panel_id") or "unknown"))[:48],
            "panel_name": sanitize_telemetry_text(str(ps.get("panel_name") or ""))[:48],
            "priority": safe_int(ps.get("priority"), 1),
            "tested_count": max(0, safe_int(ps.get("tested_count"))),
            "ok_count": max(0, safe_int(ps.get("ok_count"))),
            "fail_count": max(0, safe_int(ps.get("fail_count"))),
            "best_latency_ms": safe_int(ps.get("best_latency_ms"), -1),
            "stages": {sanitize_telemetry_text(str(k))[:32]: max(0, safe_int(v)) for k, v in list(raw_stages.items())[:8]},
        })

    failed_nodes = []
    for fn in (raw_body.get("failed_nodes") or [])[:12]:
        if not isinstance(fn, dict):
            continue
        failed_nodes.append({
            "panel_id": sanitize_telemetry_text(str(fn.get("panel_id") or "unknown"))[:48],
            "remark": sanitize_telemetry_text(str(fn.get("remark") or "node"))[:64],
            "transport": sanitize_telemetry_text(str(fn.get("transport") or ""))[:32],
            "port": max(0, min(65535, safe_int(fn.get("port")))),
            "stage": sanitize_telemetry_text(str(fn.get("stage") or "unknown"))[:32],
            "latency_ms": safe_int(fn.get("latency_ms"), -1),
        })

    logs_clean = [sanitize_telemetry_text(str(line)) for line in (raw_body.get("recent_logs") or [])[:30]]

    report = {
        "received_at": now,
        "cohort_id": cohort_id,
        "event_type": sanitize_telemetry_text(str(raw_body.get("event_type") or "sample"))[:40],
        "app_version": sanitize_telemetry_text(str(raw_body.get("app_version") or ""))[:24],
        "version_code": safe_int(raw_body.get("version_code"), 0),
        "edition": "tv" if str(raw_body.get("edition") or "").lower() == "tv" else "mobile",
        "android_sdk": safe_int(raw_body.get("android_sdk"), 0),
        "abi": sanitize_telemetry_text(str(raw_body.get("abi") or ""))[:24],
        "network_type": sanitize_telemetry_text(str(raw_body.get("network_type") or "unknown"))[:20],
        "tier": sanitize_telemetry_text(str(raw_body.get("tier") or "normal"))[:16],
        "auto_server": bool(raw_body.get("auto_server", True)),
        "gemini_opt": bool(raw_body.get("gemini_opt", False)),
        "voice_opt": bool(raw_body.get("voice_opt", False)),
        "psiphon_opt": bool(raw_body.get("psiphon_opt", False)),
        "panel_summary": panel_summaries,
        "failed_nodes": failed_nodes,
        "recent_logs": logs_clean,
    }

    with _TELEMETRY_LOCK:
        _record_panel_telemetry_samples_locked(cohort_id, panel_summaries, now)
        try:
            raw_existing = db.get("__TELEMETRY_LOGS__")
            existing = json.loads(raw_existing) if raw_existing else []
            if not isinstance(existing, list):
                existing = []
        except Exception:
            existing = []
        existing.append(report)
        if len(existing) > _MAX_TELEMETRY_REPORTS:
            existing = existing[-_MAX_TELEMETRY_REPORTS:]
        db.put("__TELEMETRY_LOGS__", json.dumps(existing, ensure_ascii=False))
    return report

BROADCAST_NOTIFICATIONS_KEY = "__CONFIG_BROADCAST_NOTIFICATIONS__"
_MAX_BROADCAST_NOTIFICATIONS = 50
_ALLOWED_NOTIFICATION_TIERS = ("all", "normal", "vip", "unlimited")
_NOTIFICATIONS_LOCK = threading.Lock()


def is_tv_client_request(query_params: dict, headers) -> bool:
    edition_val = str((query_params.get("edition") or [""])[0] or "").strip().lower()
    if edition_val in ("tv", "androidtv", "android-tv", "googletv", "google-tv"):
        return True
    x_ed = str(headers.get("X-Asan-Edition") or "").strip().lower() if headers else ""
    if x_ed in ("tv", "androidtv", "android-tv", "googletv", "google-tv"):
        return True
    ua = str(headers.get("User-Agent") or "") if headers else ""
    if "AsanVPN-TV" in ua or "-TV" in ua:
        return True
    return False


def _load_broadcast_notifications() -> list:
    try:
        raw = db.get(BROADCAST_NOTIFICATIONS_KEY)
        items = json.loads(raw) if raw else []
        if not isinstance(items, list):
            return []
        return [x for x in items if isinstance(x, dict) and x.get("id") and x.get("title") and x.get("body")]
    except Exception:
        return []


def create_broadcast_notification(title: str, body: str, target_tier: str = "all", expires_hours: int = 72) -> dict:
    clean_title = str(title or "").strip()[:120]
    clean_body = str(body or "").strip()[:1000]
    if not clean_title or not clean_body:
        raise ValueError("عنوان و متن پیام الزامی است.")
    tier = str(target_tier or "all").strip().lower()
    if tier not in _ALLOWED_NOTIFICATION_TIERS:
        tier = "all"
    now = int(time.time())
    hrs = max(0, min(24 * 30, safe_int(expires_hours, 72)))
    expires_at = (now + hrs * 3600) if hrs > 0 else 0
    item = {
        "id": f"notif_{now}_{secrets.token_hex(4)}",
        "title": clean_title,
        "body": clean_body,
        "target_tier": tier,
        "target_edition": "mobile",
        "created_at": now,
        "expires_at": expires_at,
    }
    with _NOTIFICATIONS_LOCK:
        items = _load_broadcast_notifications()
        items.insert(0, item)
        if len(items) > _MAX_BROADCAST_NOTIFICATIONS:
            items = items[:_MAX_BROADCAST_NOTIFICATIONS]
        db.put(BROADCAST_NOTIFICATIONS_KEY, json.dumps(items, ensure_ascii=False))
    return item


def delete_broadcast_notification(notif_id: str) -> bool:
    nid = str(notif_id or "").strip()
    if not nid:
        return False
    with _NOTIFICATIONS_LOCK:
        items = _load_broadcast_notifications()
        new_items = [x for x in items if str(x.get("id") or "") != nid]
        if len(new_items) == len(items):
            return False
        db.put(BROADCAST_NOTIFICATIONS_KEY, json.dumps(new_items, ensure_ascii=False))
    return True


def filter_mobile_notifications(items: list, tier: str = "all", is_tv: bool = False, now: int = None, limit: int = 10) -> list:
    if is_tv:
        return []
    ts = int(now if now is not None else time.time())
    req_tier = str(tier or "all").strip().lower()
    if req_tier not in ("normal", "vip", "unlimited"):
        req_tier = "all"
    out = []
    for item in items or []:
        if not isinstance(item, dict):
            continue
        if str(item.get("target_edition") or "mobile").strip().lower() == "tv":
            continue
        exp = safe_int(item.get("expires_at"), 0)
        if exp > 0 and exp <= ts:
            continue
        t_tier = str(item.get("target_tier") or "all").strip().lower()
        if t_tier != "all":
            if req_tier == "all" or t_tier != req_tier:
                continue
        out.append({
            "id": str(item.get("id") or ""),
            "title": str(item.get("title") or ""),
            "body": str(item.get("body") or ""),
            "target_tier": t_tier,
            "created_at": safe_int(item.get("created_at"), 0),
            "expires_at": exp,
        })
        if len(out) >= limit:
            break
    return out


def generate_secure_10digit_pin(existing_checker) -> str:
    for _ in range(500):
        cand = str(1000000000 + secrets.randbelow(9000000000))
        if is_secure_10digit_pin(cand) and not existing_checker(cand):
            return cand
    while True:
        cand = str(1000000000 + secrets.randbelow(9000000000))
        if not existing_checker(cand):
            return cand

_SYNC_PANELS_LOCK = threading.Lock()
_SHADOW_SUFFIX_RE = re.compile(r'(_\d{5,6})+$')
CANONICAL_UNAME_RE = re.compile(r'^(?=.{3,20}$)[a-z][a-z0-9]{0,10}_(\d{8,10})$')
_SHADOW_UNAME_RE = re.compile(
    r'^(?:user_\d{6,10}|user_\d+_\d{5,10}|user_(?:app_update|config|admin)[a-z0-9_]*|[a-z][a-z0-9]{0,10}_\d{8,10}|.+_\d{6})$',
    re.IGNORECASE,
)
_TRUNC_SHADOW_UNAME_RE = re.compile(r'^.{14}_\d{5}$', re.IGNORECASE)
_FOREIGN_USER_PIN_RE = re.compile(r'^user_(\d{6,10})(?:_\d{4,6})?$', re.IGNORECASE)
_SYS_GARBAGE_UNAME_RE = re.compile(r'^user_(?:app_update|config|admin)[a-z0-9_]*$', re.IGNORECASE)


def build_canonical_username(pin: str, raw_name: str = "", source: str = "admin") -> str:
    """
    Build a single immutable, collision-free, cross-panel-safe lowercase username (`{prefix}_{full_pin}`, <=20 chars):
      - GoGuard: ^[a-z0-9_]{3,30}$
      - PasarGuard: ^[a-zA-Z0-9_]{3,20}$
      - 3X-UI & Arvan Dashboard: identical string
    """
    p = str(pin or "").strip()
    if not re.fullmatch(r'\d{8,10}', p):
        raise ValueError(f"Invalid PIN format: {pin!r}")
    max_prefix = 20 - 1 - len(p)  # 9 chars for 10-digit PIN, 11 for 8-digit PIN
    raw_l = str(raw_name or "").strip().lower()
    src = str(source or "admin").strip().lower()

    if src == "telegram" or raw_l.startswith(("telegram", "test tg", "test_tg")):
        prefix = "tg"
    elif CANONICAL_UNAME_RE.fullmatch(raw_l) and raw_l.endswith(f"_{p}"):
        return raw_l
    else:
        cleaned = re.sub(r'(_\d{5,10})+$', '', raw_l)
        slug = re.sub(r'[^a-z0-9]+', '', cleaned)
        if not slug or slug.startswith(("telegram", "user")) or not slug[0].isalpha():
            prefix = "u"
        else:
            prefix = slug[:max_prefix]

    uname = f"{prefix}_{p}"
    return uname


def build_panel_note(user_data: dict) -> str:
    """Build structured metadata note shared across 3X-UI, PasarGuard, and GoGuard."""
    if not isinstance(user_data, dict):
        return ""
    pin = str(user_data.get("pin") or "").strip()
    tg_id = str(user_data.get("telegram_id") or "").strip()
    if not pin:
        return ""
    return f"AsanVPN:{pin};tg:{tg_id}" if tg_id else f"AsanVPN:{pin}"


def resolve_panel_username(user_data: dict, panel_id: str) -> str:
    """
    Resolve the exact username to use on `panel_id`:
      1. Existing verified `remote_panel_mappings[panel_id].username` (protects grandfathered Option A users).
      2. If `user_data['name']` already matches `CANONICAL_UNAME_RE`, use it identically on all panels.
      3. Otherwise mint canonical `{prefix}_{full_pin}` once via `build_canonical_username`.
    """
    if not isinstance(user_data, dict):
        return ""
    pin = str(user_data.get("pin") or "").strip()
    mappings = user_data.get("remote_panel_mappings") or {}
    if isinstance(mappings, dict) and panel_id:
        mp = mappings.get(panel_id)
        if isinstance(mp, dict):
            prev_u = str(mp.get("username") or "").strip()
            if prev_u:
                m_suf = re.search(r'_(\d{6,12})$', prev_u)
                pin6 = pin[-6:] if len(pin) >= 6 else pin
                if not m_suf or m_suf.group(1) in (pin, pin6):
                    return prev_u
    name_s = str(user_data.get("name") or user_data.get("username") or "").strip()
    if CANONICAL_UNAME_RE.fullmatch(name_s):
        return name_s
    src = "telegram" if (user_data.get("telegram_id") or name_s.lower().startswith(("telegram", "test tg", "test_tg"))) else "admin"
    return build_canonical_username(pin, name_s, source=src) if pin else re.sub(r'[^a-z0-9_]', '', name_s.lower())[:20]


def is_foreign_shadow_name(name: str, own_pin: str = "") -> bool:
    """Return True when a user display name is actually another user's panel shadow ID or a system KV leak."""
    u = (name or "").strip()
    if not u:
        return False
    if _SYS_GARBAGE_UNAME_RE.match(u):
        return True
    m = _FOREIGN_USER_PIN_RE.match(u)
    if not m:
        return False
    inner = m.group(1)
    p = str(own_pin or "").strip()
    if not p:
        return True
    p6 = p[-6:] if len(p) >= 6 else p
    return inner != p and inner != p6


def strip_shadow_suffix(name: str) -> str:
    """Strip trailing _xxxxxx / _xxxxx PIN-suffixes added by panel sync."""
    return _SHADOW_SUFFIX_RE.sub('', (name or '').strip())


def normalize_sync_stem(name: str) -> str:
    """Normalize a user/panel name into a canonical lowercase alphanumeric_underscore stem."""
    base = strip_shadow_suffix(name)
    return re.sub(r'[^a-z0-9]+', '_', base.lower()).strip('_')


def is_shadow_panel_username(uname: str, note: str = "") -> bool:
    """Return True if a remote account looks like an AsanVPN-generated shadow account."""
    u = (uname or "").strip()
    n = (note or "").strip()
    if "asanvpn:" in n.lower() or "asan_pin:" in n.lower():
        return True
    if not u:
        return False
    return bool(_SHADOW_UNAME_RE.match(u) or (len(u) == 20 and _TRUNC_SHADOW_UNAME_RE.match(u)))


def extract_sub_id(sub_url: str) -> str:
    """Extract trailing subscription token/subId when sufficiently unique."""
    s = (sub_url or "").strip().rstrip("/")
    if not s:
        return ""
    tail = s.rsplit("/", 1)[-1].split("?", 1)[0].strip()
    return tail if len(tail) >= 12 else ""


def dedupe_remote_users(rem_users: list) -> list:
    """Deduplicate remote panel user entries by lowercase username, merging multi-inbound metrics."""
    merged = {}
    for ru in rem_users or []:
        uname = (ru.get("username") or ru.get("name") or "").strip()
        if not uname:
            continue
        key = uname.lower()
        if key not in merged:
            merged[key] = dict(ru)
            continue
        cur = merged[key]
        cur["used_traffic"] = max(int(cur.get("used_traffic") or 0), int(ru.get("used_traffic") or 0))
        cur["data_limit"] = max(int(cur.get("data_limit") or 0), int(ru.get("data_limit") or 0))
        cur["expire"] = max(int(cur.get("expire") or 0), int(ru.get("expire") or 0))
        if not cur.get("subUrl") and ru.get("subUrl"):
            cur["subUrl"] = ru["subUrl"]
        if not cur.get("subId") and ru.get("subId"):
            cur["subId"] = ru["subId"]
        if not cur.get("note") and ru.get("note"):
            cur["note"] = ru["note"]
        if not cur.get("comment") and ru.get("comment"):
            cur["comment"] = ru["comment"]
        if ru.get("status") == "active":
            cur["status"] = "active"
    return list(merged.values())


def match_remote_user_to_arvan(ru: dict, p_pid: str, user_by_pin: dict):
    """
    Strictly match a remote panel user to an existing Arvan user without substring/cross-user collisions.
    Returns matched Arvan user dict or None.
    """
    r_uname = (ru.get("username") or ru.get("name") or "").strip()
    r_uname_l = r_uname.lower()
    r_note = (ru.get("note") or "").strip()
    r_comment = (ru.get("comment") or "").strip()
    r_sub_url = (ru.get("subUrl") or "").strip().rstrip("/")
    r_sub_id = (ru.get("subId") or extract_sub_id(r_sub_url)).strip()
    meta_text = f"{r_comment} {r_note} {r_uname}"

    # Tier 1: Explicit remote_panel_mappings[p_pid] username or subId/subUrl
    for u in user_by_pin.values():
        maps = u.get("remote_panel_mappings") or {}
        if not isinstance(maps, dict):
            continue
        m_p = maps.get(p_pid)
        if isinstance(m_p, dict):
            m_un = (m_p.get("username") or "").strip().lower()
            if m_un and m_un == r_uname_l:
                return u
        if r_sub_id or r_sub_url:
            for m_any in maps.values():
                if not isinstance(m_any, dict):
                    continue
                m_sub = (m_any.get("subUrl") or "").strip().rstrip("/")
                if r_sub_url and m_sub and m_sub == r_sub_url:
                    return u
                if r_sub_id and extract_sub_id(m_sub) == r_sub_id:
                    return u

    # Tier 2: Explicit structured PIN tag (AsanVPN:<pin> / asan_pin:<pin>)
    for tag_pin in re.findall(r'(?:asanvpn|asan_pin)\s*[:=]\s*(\d{8,10})', meta_text, re.IGNORECASE):
        if tag_pin in user_by_pin:
            return user_by_pin[tag_pin]

    # Tier 2b: Canonical immutable username (`{prefix}_{full_pin}`)
    m_can = CANONICAL_UNAME_RE.fullmatch(r_uname_l)
    if m_can and m_can.group(1) in user_by_pin:
        return user_by_pin[m_can.group(1)]

    # Tier 3: Unstructured 8-10 digit PIN in note/comment/username (only if unique in user_by_pin)
    pin_hits = {p for p in re.findall(r'(?<!\d)(\d{8,10})(?!\d)', meta_text) if p in user_by_pin}
    if len(pin_hits) == 1:
        return user_by_pin[next(iter(pin_hits))]

    # Tier 4: Unique 6-digit suffix (_xxxxxx) + normalized stem compatibility
    m_suf6 = re.search(r'_(\d{6})$', r_uname)
    if m_suf6:
        suf6 = m_suf6.group(1)
        r_stem = normalize_sync_stem(r_uname)
        cands = []
        for u in user_by_pin.values():
            u_pin = str(u.get("pin") or "")
            if not u_pin.endswith(suf6):
                continue
            u_stem = normalize_sync_stem(u.get("name") or "")
            if r_stem in ("user", "") or u_stem == r_stem or (r_stem and u_stem and (u_stem.startswith(r_stem) or r_stem.startswith(u_stem))):
                cands.append(u)
        if len(cands) == 1:
            return cands[0]
        if len(cands) > 1:
            # Disambiguate by oldest canonical user ONLY if all share exact same stem
            stems = {normalize_sync_stem(u.get("name") or "") for u in cands}
            if len(stems) == 1:
                cands.sort(key=lambda u: (int(u.get("created_at") or 0), str(u.get("pin") or "")))
                return cands[0]
            return None

    # Tier 4b: PasarGuard 20-char truncated 5-digit suffix (_xxxxx)
    if len(r_uname) == 20:
        m_suf5 = re.search(r'_(\d{5})$', r_uname)
        if m_suf5:
            suf5 = m_suf5.group(1)
            r_stem = normalize_sync_stem(r_uname)
            cands = []
            for u in user_by_pin.values():
                u_pin = str(u.get("pin") or "")
                if len(u_pin) >= 6 and u_pin[-6:-1] == suf5:
                    u_stem = normalize_sync_stem(u.get("name") or "")
                    if r_stem and u_stem and (u_stem.startswith(r_stem) or r_stem.startswith(u_stem)):
                        cands.append(u)
            if len(cands) == 1:
                return cands[0]

    # Tier 5: Unique exact normalized name match (never substring `in`)
    if not is_shadow_panel_username(r_uname, meta_text):
        r_norm = normalize_sync_stem(r_uname)
        if r_norm and len(r_norm) >= 2:
            exact_cands = [u for u in user_by_pin.values() if normalize_sync_stem(u.get("name") or "") == r_norm]
            if len(exact_cands) == 1:
                return exact_cands[0]

    return None


# ==========================================
# 3X-UI LOCAL SQLITE SYNCHRONIZATION
# ==========================================
XUI_DB_PATH = "/etc/x-ui/x-ui.db"
_XUI_RELOAD_LOCK = threading.Lock()
_XUI_RELOAD_TIMER = None


def _schedule_xui_reload(delay_sec: float = 0.4):
    """Debounced async restart of x-ui only when inbound client entries structurally change."""
    if XUI_DB_PATH != "/etc/x-ui/x-ui.db":
        return

    def _do_reload():
        try:
            res = subprocess.run(["systemctl", "reload", "x-ui"], capture_output=True, timeout=15)
            if res.returncode != 0:
                subprocess.run(["systemctl", "restart", "x-ui"], capture_output=True, timeout=100)
            logging.info("[3X-UI] Reloaded x-ui service after inbound client change")
        except Exception as e:
            logging.warning(f"[3X-UI] Failed to reload x-ui service: {e}")

    global _XUI_RELOAD_TIMER
    with _XUI_RELOAD_LOCK:
        if _XUI_RELOAD_TIMER is not None:
            try:
                _XUI_RELOAD_TIMER.cancel()
            except Exception:
                pass
        _XUI_RELOAD_TIMER = threading.Timer(delay_sec, _do_reload)
        _XUI_RELOAD_TIMER.daemon = True
        _XUI_RELOAD_TIMER.start()


def _load_xui_inbounds(cur):
    """Returns (all_inbounds, valid_inbound_ids, primary_inbound_id) from live x-ui.db."""
    all_inbounds = cur.execute("SELECT id, enable, settings FROM inbounds ORDER BY enable DESC, id ASC").fetchall()
    valid_ids = [int(r[0]) for r in all_inbounds]
    if not valid_ids:
        return [], [], None
    primary_id = next((int(r[0]) for r in all_inbounds if int(r[1] or 0) == 1), valid_ids[0])
    return all_inbounds, valid_ids, primary_id


def _sync_xui_client_membership(
    cur,
    all_inbounds,
    valid_inbound_ids,
    primary_inbound_id,
    client_id,
    email,
    client_uuid,
    sub_id,
    comment,
    total_gb,
    expiry_ms,
    enable_int,
    now_ms,
):
    """
    Ensures a 3X-UI client is attached to live inbounds in `client_inbounds`,
    `client_traffics` (with no orphaned dead inbound_ids), and `inbounds.settings['clients']`.
    Returns (resolved_sub_id, structural_changed).
    """
    structural_changed = False
    if client_id is not None and valid_inbound_ids:
        placeholders = ",".join("?" for _ in valid_inbound_ids)
        cur.execute(
            f"DELETE FROM client_inbounds WHERE client_id = ? AND inbound_id NOT IN ({placeholders})",
            [client_id] + valid_inbound_ids,
        )
        for inb_id in valid_inbound_ids:
            cur.execute(
                "INSERT OR IGNORE INTO client_inbounds (client_id, inbound_id, flow_override, created_at) VALUES (?, ?, '', ?)",
                (client_id, inb_id, now_ms),
            )

    if primary_inbound_id is not None:
        placeholders = ",".join("?" for _ in valid_inbound_ids)
        cur.execute("SELECT id, inbound_id, up, down FROM client_traffics WHERE email = ?", (email,))
        traffic_rows = cur.fetchall()
        orphan_rows = [r for r in traffic_rows if int(r[1] or 0) not in valid_inbound_ids]
        valid_rows = [r for r in traffic_rows if int(r[1] or 0) in valid_inbound_ids]

        if valid_rows:
            cur.execute(
                f"UPDATE client_traffics SET total = ?, expiry_time = ?, enable = ? WHERE email = ? AND inbound_id IN ({placeholders})",
                [total_gb, expiry_ms, enable_int, email] + valid_inbound_ids,
            )
            if orphan_rows:
                orphan_up = sum(int(r[2] or 0) for r in orphan_rows)
                orphan_down = sum(int(r[3] or 0) for r in orphan_rows)
                if orphan_up or orphan_down:
                    cur.execute(
                        "UPDATE client_traffics SET up = up + ?, down = down + ? WHERE id = ?",
                        (orphan_up, orphan_down, valid_rows[0][0]),
                    )
                cur.execute(
                    f"DELETE FROM client_traffics WHERE email = ? AND inbound_id NOT IN ({placeholders})",
                    [email] + valid_inbound_ids,
                )
        elif orphan_rows:
            total_up = sum(int(r[2] or 0) for r in orphan_rows)
            total_down = sum(int(r[3] or 0) for r in orphan_rows)
            keep_id = orphan_rows[0][0]
            cur.execute(
                "UPDATE client_traffics SET inbound_id = ?, enable = ?, up = ?, down = ?, expiry_time = ?, total = ? WHERE id = ?",
                (primary_inbound_id, enable_int, total_up, total_down, expiry_ms, total_gb, keep_id),
            )
            if len(orphan_rows) > 1:
                extra_ids = [r[0] for r in orphan_rows[1:]]
                ex_ph = ",".join("?" for _ in extra_ids)
                cur.execute(f"DELETE FROM client_traffics WHERE id IN ({ex_ph})", extra_ids)
        else:
            cur.execute(
                "INSERT INTO client_traffics (inbound_id, enable, email, up, down, expiry_time, total) VALUES (?, ?, ?, 0, 0, ?, ?)",
                (primary_inbound_id, enable_int, email, expiry_ms, total_gb),
            )

    resolved_sub_id = sub_id
    for inb_id, _inb_enable, inb_settings_raw in all_inbounds:
        if not inb_settings_raw:
            continue
        try:
            inb_settings = json.loads(inb_settings_raw)
            cls_list = inb_settings.setdefault("clients", [])
            found_in_inb = False
            for c in cls_list:
                if c.get("email") == email or c.get("id") == client_uuid:
                    if bool(c.get("enable")) != bool(enable_int):
                        structural_changed = True
                    c["totalGB"] = total_gb
                    c["expiryTime"] = expiry_ms
                    c["enable"] = bool(enable_int)
                    if comment:
                        c["comment"] = merge_xui_comment(c.get("comment") or "", comment)
                    if not resolved_sub_id and c.get("subId"):
                        resolved_sub_id = c.get("subId")
                    elif resolved_sub_id and not c.get("subId"):
                        c["subId"] = resolved_sub_id
                        c["auth"] = resolved_sub_id
                    found_in_inb = True
            if not found_in_inb:
                new_sid = resolved_sub_id or secrets.token_hex(8)
                resolved_sub_id = new_sid
                cls_list.append({
                    "id": client_uuid,
                    "email": email,
                    "totalGB": total_gb,
                    "expiryTime": expiry_ms,
                    "enable": bool(enable_int),
                    "subId": new_sid,
                    "comment": comment or "",
                    "created_at": now_ms,
                    "updated_at": now_ms,
                    "limitIp": 0,
                    "reset": 0,
                    "resetDay": 0,
                    "resetMax": 0,
                    "resetWeekday": 0,
                    "security": "",
                    "tgId": 0,
                    "auth": new_sid,
                    "trafficReset": "never",
                    "trafficResetDay": 1,
                })
                structural_changed = True
            cur.execute(
                "UPDATE inbounds SET settings = ? WHERE id = ?",
                (json.dumps(inb_settings, ensure_ascii=False), inb_id),
            )
        except Exception as json_err:
            logging.warning(f"[3X-UI Sync] Inbound {inb_id} settings update error: {json_err}")

    return resolved_sub_id, structural_changed


def merge_xui_comment(existing_comment: str, panel_note: str) -> str:
    """Preserves any manual admin note while ensuring AsanVPN:<pin> is searchable in 3X-UI."""
    cur = str(existing_comment or "").strip()
    note = str(panel_note or "").strip()
    if not note:
        return cur
    if not cur:
        return note
    pin_tag = note.split(";", 1)[0].strip()  # AsanVPN:<pin>
    if pin_tag in cur:
        if ";tg:" in note and ";tg:" not in cur:
            return re.sub(re.escape(pin_tag) + r"(?!\d)", note, cur, count=1)
        return cur
    return f"{cur} | {note}"


def sync_3xui_sqlite(user_data, allow_create: bool = False, force_disable: bool = False):
    """
    Directly synchronizes user totalGB and expiryTime into local 3X-UI SQLite database (/etc/x-ui/x-ui.db).
    Guarantees:
    1. Zero Cross-User Collisions: Strictly matches client by exact PIN or explicit assigned mapping for this specific PIN.
    2. Zero-Out Immunity: Never zeroes out or resets an existing client's valid expiry_time if incoming expires_at is None/0.
    3. Traffic Cap Floor: Never lowers total below consumed (up+down) traffic to prevent auto-eviction by 3X-UI.
    4. Dynamic Inbound Membership: Attaches/updates clients across ALL live inbounds in x-ui.db (never hardcoded IDs).
    5. Option 1 Assignment Safety: Only creates missing clients when `allow_create=True`.
    """
    xui_db_path = XUI_DB_PATH
    if not os.path.exists(xui_db_path):
        return (None, None)
    try:
        if isinstance(user_data, str):
            user_data = json.loads(user_data)
        if not isinstance(user_data, dict):
            return (None, None)

        pin = str(user_data.get("pin", "")).strip()
        if not pin or not pin.isdigit() or len(pin) not in (8, 10):
            return (None, None)

        assigned_pids = user_data.get("panel_ids")
        if not force_disable and isinstance(assigned_pids, list) and "panel_3xui_default" not in assigned_pids:
            if len(assigned_pids) > 0 or user_data.get("custom_panel_override") is True:
                return (None, None)

        name = str(user_data.get("name", "")).strip()
        is_active = 0 if force_disable else (1 if user_data.get("active", True) else 0)

        total_bytes = int(user_data.get("traffic_total_bytes", 0) or 0)
        expires_at = int(user_data.get("expires_at", 0) or 0)
        expiry_ms = expires_at * 1000 if expires_at > 0 else 0
        pin_suffix = pin[-6:]

        allowed_candidate_emails = set()
        allowed_candidate_emails.add(f"user_{pin}")
        allowed_candidate_emails.add(f"user_{pin_suffix}")
        allowed_candidate_emails.add(f"tg_{pin}")
        clean_tg = re.sub(r'[^a-zA-Z0-9_]', '', name.replace('@', ''))
        if clean_tg:
            allowed_candidate_emails.add(f"telegram{clean_tg}_{pin_suffix}")
            allowed_candidate_emails.add(f"{clean_tg}_{pin_suffix}")
            allowed_candidate_emails.add(f"telegram{clean_tg}_{pin}")
            allowed_candidate_emails.add(f"{clean_tg}_{pin}")

        mapped_sub_ids = set()
        for map_key in ("remote_panel_mappings", "disabled_panel_mappings"):
            m_dict = user_data.get(map_key) or {}
            if isinstance(m_dict, dict):
                p3 = m_dict.get("panel_3xui_default")
                if isinstance(p3, dict):
                    if p3.get("username"):
                        mapped_u = str(p3["username"]).strip()
                        if not pqs.is_conflicting_pin_username(mapped_u, pin):
                            allowed_candidate_emails.add(mapped_u)
                    if p3.get("subUrl") and "/" in str(p3["subUrl"]):
                        sid_cand = str(p3["subUrl"]).rstrip("/").split("/")[-1].strip()
                        if sid_cand:
                            mapped_sub_ids.add(sid_cand)

        structural_changed = False
        with sqlite3.connect(xui_db_path, timeout=5) as conn:
            cur = conn.cursor()
            all_inbounds, valid_inbound_ids, primary_inbound_id = _load_xui_inbounds(cur)
            if not valid_inbound_ids:
                return (None, None)

            matched_emails = set()
            for cand in allowed_candidate_emails:
                cur.execute("SELECT email FROM clients WHERE email = ?", (cand,))
                for row in cur.fetchall():
                    if row and row[0]:
                        matched_emails.add(row[0])
                cur.execute("SELECT email FROM client_traffics WHERE email = ?", (cand,))
                for row in cur.fetchall():
                    if row and row[0]:
                        matched_emails.add(row[0])

            for sid_cand in mapped_sub_ids:
                cur.execute("SELECT email FROM clients WHERE sub_id = ?", (sid_cand,))
                for row in cur.fetchall():
                    if row and row[0]:
                        matched_emails.add(row[0])

            if not matched_emails and len(pin_suffix) == 6:
                cur.execute("SELECT email FROM clients WHERE email LIKE ?", (f"%_{pin_suffix}",))
                for row in cur.fetchall():
                    if row and row[0] and row[0].endswith(f"_{pin_suffix}"):
                        matched_emails.add(row[0])

            matched_emails = {
                e for e in matched_emails
                if not pqs.is_conflicting_pin_username(e, pin)
            }

            now_ms = int(time.time() * 1000)

            if not matched_emails:
                if force_disable or not allow_create:
                    logging.info(f"[3X-UI Sync] No existing client for PIN {pin}; skipping create (allow_create={allow_create}, force_disable={force_disable})")
                    return (None, None)
                new_uuid = str(uuid.uuid4())
                new_sub_id = secrets.token_hex(8)
                new_email = resolve_panel_username(user_data, "panel_3xui_default")
                xui_comment = build_panel_note(user_data) or f"AsanVPN:{pin}"

                safe_expiry_ms = expiry_ms if expiry_ms > 0 else 0
                rem_override = user_data.get("traffic_remaining_bytes")
                if total_bytes > 0 and rem_override is not None and int(rem_override) >= 0:
                    create_total = pqs.compute_panel_target_limit(0, int(rem_override), False)
                else:
                    create_total = total_bytes
                eff_create_active = 0 if (total_bytes > 0 and rem_override is not None and int(rem_override) == 0) else is_active

                created_cid = None
                try:
                    cur.execute('''
                        INSERT INTO clients (
                            email, sub_id, uuid, password, auth, flow, security, reverse,
                            wg_private_key, wg_public_key, wg_allowed_ips, wg_pre_shared_key,
                            wg_keep_alive, wg_forwarded_ports, secret, ad_tag, limit_ip, limit_hwid,
                            total_gb, expiry_time, enable, tg_id, group_name, comment,
                            reset, reset_day, reset_weekday, reset_max, traffic_reset, traffic_reset_day,
                            created_at, updated_at, sync_orphaned_at
                        ) VALUES (
                            ?, ?, ?, '', ?, '', '', '',
                            '', '', '', '',
                            0, '', '', '', 0, 0,
                            ?, ?, ?, 0, '', ?,
                            0, 0, 0, 0, 'never', 1,
                            ?, ?, 0
                        )
                    ''', (new_email, new_sub_id, new_uuid, new_sub_id, create_total, safe_expiry_ms, eff_create_active, xui_comment, now_ms, now_ms))
                    created_cid = cur.lastrowid
                except Exception as c_err:
                    logging.warning(f"[3X-UI Create] Error inserting into clients table: {c_err}")

                new_sub_id, struct_ch = _sync_xui_client_membership(
                    cur=cur,
                    all_inbounds=all_inbounds,
                    valid_inbound_ids=valid_inbound_ids,
                    primary_inbound_id=primary_inbound_id,
                    client_id=created_cid,
                    email=new_email,
                    client_uuid=new_uuid,
                    sub_id=new_sub_id,
                    comment=xui_comment,
                    total_gb=create_total,
                    expiry_ms=safe_expiry_ms,
                    enable_int=eff_create_active,
                    now_ms=now_ms,
                )
                structural_changed = structural_changed or struct_ch
                conn.commit()
                logging.info(f"[3X-UI Sync] Created new 3X-UI client {new_email} with subId {new_sub_id} across inbounds {valid_inbound_ids}")
                if structural_changed:
                    _schedule_xui_reload()
                return (new_sub_id, new_email)

            matched_sub_id = None
            primary_email = None
            target_total = 0
            target_expiry = 0

            for email in matched_emails:
                cur.execute("SELECT id, sub_id, uuid, expiry_time, total_gb, enable, comment FROM clients WHERE email = ?", (email,))
                c_row = cur.fetchone()
                existing_cid = c_row[0] if c_row else None
                existing_sub_id = c_row[1] if c_row else None
                existing_uuid = c_row[2] if c_row else str(uuid.uuid4())
                existing_c_exp = c_row[3] if c_row else 0
                existing_c_tot = c_row[4] if c_row else 0
                existing_c_en = c_row[5] if c_row else None
                existing_c_comment = c_row[6] if c_row else ""
                xui_comment = merge_xui_comment(existing_c_comment, build_panel_note(user_data) or f"AsanVPN:{pin}")

                cur.execute("SELECT expiry_time, total, up, down FROM client_traffics WHERE email = ?", (email,))
                t_row = cur.fetchone()
                existing_t_exp = t_row[0] if t_row else 0
                existing_t_tot = t_row[1] if t_row else 0
                used_bytes = (t_row[2] or 0) + (t_row[3] or 0) if t_row else 0

                if expiry_ms > 0:
                    target_expiry = expiry_ms
                elif existing_c_exp and existing_c_exp > 0:
                    target_expiry = existing_c_exp
                elif existing_t_exp and existing_t_exp > 0:
                    target_expiry = existing_t_exp
                else:
                    target_expiry = 0

                rem_override = user_data.get("traffic_remaining_bytes")
                is_explicit_unlimited = (
                    str(user_data.get("subscription_tier") or "").strip().lower() == "unlimited"
                    or (total_bytes <= 0 and rem_override is not None and int(rem_override) < 0)
                )
                if is_explicit_unlimited:
                    target_total = 0
                elif total_bytes > 0 and rem_override is not None and int(rem_override) >= 0:
                    target_total = pqs.compute_panel_target_limit(used_bytes, int(rem_override), is_unlimited=False)
                elif total_bytes > 0:
                    target_total = total_bytes
                elif existing_c_tot and existing_c_tot > 0:
                    target_total = existing_c_tot
                elif existing_t_tot and existing_t_tot > 0:
                    target_total = existing_t_tot
                else:
                    target_total = 0

                eff_active = is_active
                if not is_explicit_unlimited and total_bytes > 0 and rem_override is not None and int(rem_override) == 0:
                    eff_active = 0
                elif target_total > 0 and used_bytes >= target_total:
                    eff_active = 0
                    target_total = max(target_total, used_bytes, pqs.MIN_DISABLED_FINITE_LIMIT_BYTES)

                if (existing_c_en is not None and int(existing_c_en) != int(eff_active)) or (
                    int(existing_c_tot or 0) != int(target_total)
                ) or (int(existing_t_tot or 0) != int(target_total)):
                    structural_changed = True

                try:
                    cur.execute(
                        "UPDATE clients SET total_gb = ?, expiry_time = ?, enable = ?, comment = ?, updated_at = ? WHERE email = ?",
                        (target_total, target_expiry, eff_active, xui_comment, now_ms, email),
                    )
                except Exception as c_up_err:
                    logging.warning(f"[3X-UI Sync] Warning updating clients table: {c_up_err}")

                existing_sub_id, struct_ch = _sync_xui_client_membership(
                    cur=cur,
                    all_inbounds=all_inbounds,
                    valid_inbound_ids=valid_inbound_ids,
                    primary_inbound_id=primary_inbound_id,
                    client_id=existing_cid,
                    email=email,
                    client_uuid=existing_uuid,
                    sub_id=existing_sub_id,
                    comment=xui_comment,
                    total_gb=target_total,
                    expiry_ms=target_expiry,
                    enable_int=eff_active,
                    now_ms=now_ms,
                )
                structural_changed = structural_changed or struct_ch

                if not matched_sub_id and existing_sub_id:
                    matched_sub_id = existing_sub_id
                    primary_email = email

            conn.commit()
            logging.info(f"[3X-UI Sync] Synced {matched_emails} across inbounds {valid_inbound_ids} (Total: {target_total}, Expiry: {target_expiry})")
            if structural_changed:
                _schedule_xui_reload()
            return (matched_sub_id, primary_email or next(iter(matched_emails), None))
    except Exception as e:
        logging.warning(f"[3X-UI Sync] Error synchronizing with {XUI_DB_PATH}: {e}")
        return (None, None)

# ==========================================
# PARSE PROTOCOL NODES INTO JSON DICTS
# ==========================================
def sanitize_node_remark(remark: str) -> str:
    """Sanitizes proxy remarks: strips |📊...|⏳... suffixes and cleans 3X-UI client prefixes."""
    if not remark:
        return ""
    clean_r = remark.split("|")[0].strip()
    if clean_r.startswith("index-") or clean_r == "index":
        return "index"
    if clean_r.startswith("Tunnel-8443-") or clean_r == "Tunnel-8443":
        return "Tunnel-8443"
    if clean_r.startswith("Hysteria-Tunnel-") or clean_r == "Hysteria-Tunnel":
        return "Hysteria-Tunnel"
    return clean_r


_INFO_BANNER_PREFIXES = ("👤", "🔋", "⏳", "📊", "⚠️", "❌", "📅", "🔄", "💎", "📥", "📤")
_INFO_BANNER_RE = re.compile(
    r"^\s*(?:👤|🔋|⏳|📊|⚠|❌|📅|🔄|💎|📥|📤)|^\s*\d+(?:\.\d+)?\s*(?:gb|mb|tb|kb|days?|روز)\s*$",
    re.IGNORECASE,
)


def _is_info_banner_remark(remark_text: str) -> bool:
    """Returns True for status/info banner dummy links (username, remaining traffic, days left)."""
    s = str(remark_text or "").strip()
    if not s:
        return False
    return s.startswith(_INFO_BANNER_PREFIXES) or bool(_INFO_BANNER_RE.search(s))


def parse_raw_proxy_link(link: str, panel_id: str = "", panel_name: str = "", priority: int = 1) -> dict:
    """Parses vless://, vmess://, trojan://, ss:// URIs into structured node objects."""
    link = link.strip()
    if not link:
        return None
    try:
        if link.startswith("vless://") or link.startswith("trojan://"):
            proto = "vless" if link.startswith("vless://") else "trojan"
            rest = link[len(proto) + 3:]
            user_part, host_part = rest.split("@", 1) if "@" in rest else ("", rest)
            host_port, query_part = host_part.split("?", 1) if "?" in host_part else (host_part, "")
            host, port = host_port.split(":", 1) if ":" in host_port else (host_port, "443")
            query, fragment = query_part.split("#", 1) if "#" in query_part else (query_part, "")
            params = urllib.parse.parse_qs(query)
            raw_remark = urllib.parse.unquote(fragment) if fragment else f"{proto.upper()} Node"
            if _is_info_banner_remark(raw_remark):
                return None
            remark = sanitize_node_remark(raw_remark)
            if _is_info_banner_remark(remark):
                return None

            node_type = params.get("type", ["tcp"])[0]
            return {
                "protocol": proto,
                "remark": remark,
                "server": host,
                "port": int(port),
                "uuid": user_part,
                "type": node_type,
                "net": node_type,
                "extra": params.get("extra", [""])[0],
                "security": params.get("security", ["none"])[0],
                "sni": params.get("sni", [""])[0],
                "path": params.get("path", [""])[0],
                "hostHeader": params.get("host", [""])[0] or params.get("sni", [""])[0],
                "flow": params.get("flow", [""])[0],
                "pbk": params.get("pbk", [""])[0],
                "sid": params.get("sid", [""])[0],
                "spx": params.get("spx", [""])[0],
                "fingerprint": params.get("fp", ["chrome"])[0],
                "serviceName": params.get("serviceName", [""])[0],
                "encryption": params.get("encryption", ["none"])[0],
                "mode": params.get("mode", ["auto"])[0],
                "headerType": params.get("headerType", ["none"])[0],
                "raw_link": link,
                "panel_id": panel_id,
                "panel_name": panel_name,
                "panel_priority": priority
            }
        elif link.startswith("vmess://"):
            b64_str = link[8:]
            decoded = base64.b64decode(b64_str + "==").decode("utf-8", errors="ignore")
            cfg = json.loads(decoded)
            raw_vmess_remark = cfg.get("ps", "VMess Node")
            if _is_info_banner_remark(raw_vmess_remark):
                return None
            return {
                "protocol": "vmess",
                "remark": sanitize_node_remark(raw_vmess_remark),
                "server": cfg.get("add", ""),
                "port": int(cfg.get("port", 443)),
                "uuid": cfg.get("id", ""),
                "alterId": int(cfg.get("aid", 0)),
                "type": cfg.get("net", "tcp"),
                "security": cfg.get("tls", "none"),
                "sni": cfg.get("sni", "") or cfg.get("host", ""),
                "path": cfg.get("path", ""),
                "hostHeader": cfg.get("host", ""),
                "cipher": "auto",
                "raw_link": link,
                "panel_id": panel_id,
                "panel_name": panel_name,
                "panel_priority": priority
            }
        elif link.startswith("hysteria2://") or link.startswith("hy2://") or link.startswith("hysteria://"):
            proto = "hysteria"
            if link.startswith("hysteria2://"):
                prefix_len = len("hysteria2://")
            elif link.startswith("hy2://"):
                prefix_len = len("hy2://")
            else:
                prefix_len = len("hysteria://")
            rest = link[prefix_len:]
            user_part, host_part = rest.split("@", 1) if "@" in rest else ("", rest)
            host_port, query_part = host_part.split("?", 1) if "?" in host_part else (host_part, "")
            host, port = host_port.split(":", 1) if ":" in host_port else (host_port, "443")
            query, fragment = query_part.split("#", 1) if "#" in query_part else (query_part, "")
            params = urllib.parse.parse_qs(query)
            raw_remark = urllib.parse.unquote(fragment) if fragment else "Hysteria Node"
            if _is_info_banner_remark(raw_remark):
                return None
            remark = sanitize_node_remark(raw_remark)

            sni_val = params.get("sni", [""])[0]
            sec_val = params.get("security", ["tls"])[0]
            return {
                "protocol": "hysteria",
                "remark": remark,
                "server": host,
                "port": int(port),
                "uuid": user_part,
                "password": user_part,
                "type": "udp",
                "security": sec_val,
                "sni": sni_val,
                "hostHeader": sni_val or host,
                "raw_link": link,
                "panel_id": panel_id,
                "panel_name": panel_name,
                "panel_priority": priority
            }
        elif link.startswith("wireguard://") or link.startswith("wg://"):
            proto = "wireguard"
            prefix_len = len("wireguard://") if link.startswith("wireguard://") else len("wg://")
            rest = link[prefix_len:]
            user_part, host_part = rest.split("@", 1) if "@" in rest else ("", rest)
            host_port, query_part = host_part.split("?", 1) if "?" in host_part else (host_part, "")
            host, port = host_port.split(":", 1) if ":" in host_port else (host_port, "51820")
            query, fragment = query_part.split("#", 1) if "#" in query_part else (query_part, "")
            params = urllib.parse.parse_qs(query)
            remark = urllib.parse.unquote(fragment).strip() if fragment else "WireGuard Node"
            if _is_info_banner_remark(remark):
                return None
            secret_key = urllib.parse.unquote(user_part)
            public_key = params.get("publickey", [""])[0] or params.get("public_key", [""])[0]
            address = params.get("address", ["10.0.11.101/32"])[0]
            allowed_ips = params.get("allowedips", ["0.0.0.0/0,::/0"])[0]

            return {
                "protocol": "wireguard",
                "remark": remark,
                "server": host,
                "port": int(port) if str(port).isdigit() else 51820,
                "uuid": secret_key,
                "password": secret_key,
                "pbk": public_key,
                "path": address,
                "hostHeader": address,
                "type": "udp",
                "security": "wireguard",
                "sni": host,
                "fingerprint": "chrome",
                "raw_link": link,
                "panel_id": panel_id,
                "panel_name": panel_name,
                "panel_priority": priority
            }
        elif link.startswith("ss://"):
            proto = "shadowsocks"
            rest = link[5:]
            query, fragment = rest.split("#", 1) if "#" in rest else (rest, "")
            remark = urllib.parse.unquote(fragment).strip() if fragment else "Shadowsocks Node"
            if _is_info_banner_remark(remark):
                return None
            if "@" in query:
                user_part, server_part = query.split("@", 1)
                try:
                    user_decoded = base64.b64decode(user_part + "==").decode("utf-8", errors="ignore")
                    cipher, password = user_decoded.split(":", 1) if ":" in user_decoded else ("chacha20-ietf-poly1305", user_decoded)
                except Exception:
                    cipher, password = "chacha20-ietf-poly1305", user_part
                host, port = server_part.split(":", 1) if ":" in server_part else (server_part, "8388")
            else:
                try:
                    decoded = base64.b64decode(query + "==").decode("utf-8", errors="ignore")
                    user_part, server_part = decoded.split("@", 1) if "@" in decoded else ("", decoded)
                    cipher, password = user_part.split(":", 1) if ":" in user_part else ("chacha20-ietf-poly1305", user_part)
                    host, port = server_part.split(":", 1) if ":" in server_part else (server_part, "8388")
                except Exception:
                    host, port, cipher, password = "127.0.0.1", "8388", "chacha20-ietf-poly1305", ""
            return {
                "protocol": "shadowsocks",
                "remark": remark,
                "server": host,
                "port": int(port) if str(port).isdigit() else 8388,
                "password": password,
                "cipher": cipher,
                "type": "tcp",
                "security": "none",
                "raw_link": link,
                "panel_id": panel_id,
                "panel_name": panel_name,
                "panel_priority": priority
            }
        elif "://" in link:
            # Generic fallback parser to ensure NO upstream panel link is EVER silently dropped
            proto = link.split("://", 1)[0].lower()
            rest = link.split("://", 1)[1]
            user_part, host_part = rest.split("@", 1) if "@" in rest else ("", rest)
            host_port, query_part = host_part.split("?", 1) if "?" in host_part else (host_part, "")
            host, port = host_port.split(":", 1) if ":" in host_port else (host_port, "443")
            query, fragment = query_part.split("#", 1) if "#" in query_part else (query_part, "")
            params = urllib.parse.parse_qs(query)
            remark = urllib.parse.unquote(fragment).strip() if fragment else f"{proto.upper()} Node"
            if _is_info_banner_remark(remark):
                return None
            return {
                "protocol": proto,
                "remark": remark,
                "server": host,
                "port": int(port) if str(port).isdigit() else 443,
                "uuid": urllib.parse.unquote(user_part),
                "password": urllib.parse.unquote(user_part),
                "pbk": params.get("pbk", [""])[0] or params.get("publickey", [""])[0],
                "sid": params.get("sid", [""])[0],
                "spx": params.get("spx", [""])[0],
                "sni": params.get("sni", [""])[0],
                "path": params.get("path", [""])[0] or params.get("address", [""])[0],
                "hostHeader": params.get("host", [""])[0] or params.get("sni", [""])[0],
                "type": params.get("type", ["tcp"])[0],
                "security": params.get("security", ["none"])[0],
                "fingerprint": params.get("fp", ["chrome"])[0],
                "raw_link": link,
                "panel_id": panel_id,
                "panel_name": panel_name,
                "panel_priority": priority
            }
    except Exception as e:
        logging.debug(f"Failed to parse proxy link: {e}")
    return None

def fetch_subscription_data(url: str, timeout: int = 8) -> dict:
    """Fetches a subscription URL and extracts userinfo header + decoded node lines."""
    req = urllib.request.Request(url, headers={"User-Agent": "v2rayN/6.23 AsanVPN-Core/1.0"})
    res_data = {"user_info": None, "nodes_raw": [], "http_status": None, "error": None}
    try:
        with urllib.request.urlopen(req, timeout=timeout, context=INSECURE_SSL_CTX) as res:
            res_data["http_status"] = getattr(res, "status", 200)
            sub_info = res.headers.get("Subscription-Userinfo") or res.headers.get("subscription-userinfo")
            if sub_info:
                info_dict = {}
                for part in sub_info.split(";"):
                    if "=" in part:
                        k, v = part.strip().split("=", 1)
                        try:
                            info_dict[k.strip().lower()] = int(v.strip())
                        except ValueError:
                            pass
                res_data["user_info"] = info_dict

            body = res.read().decode("utf-8", errors="ignore").strip()
            # If plain-text links are returned (e.g. GoGuard or unencoded subscriptions)
            if body.startswith("vless://") or body.startswith("vmess://") or body.startswith("trojan://") or body.startswith("ss://") or body.startswith("hysteria2://") or body.startswith("hy2://") or body.startswith("hysteria://") or body.startswith("wireguard://") or body.startswith("wg://"):
                lines = [l.strip() for l in body.splitlines() if l.strip()]
            else:
                # Try base64 decoding
                try:
                    decoded = base64.b64decode(body + "==").decode("utf-8", errors="ignore")
                    lines = [l.strip() for l in decoded.splitlines() if l.strip()]
                except Exception:
                    lines = [l.strip() for l in body.splitlines() if l.strip()]
            res_data["nodes_raw"] = lines
    except urllib.error.HTTPError as he:
        res_data["http_status"] = he.code
        res_data["error"] = f"HTTP {he.code}"
        logging.warning(f"Error fetching sub url {url}: HTTP {he.code}")
    except Exception as e:
        res_data["error"] = str(e)
        logging.warning(f"Error fetching sub url {url}: {e}")
    return res_data

# ==========================================
# REMOTE PANEL API CLIENT & TOKEN CACHE
# ==========================================
PANEL_JWT_CACHE = {}

def normalize_panel_url(panel_url: str) -> str:
    url = (panel_url or "").strip().rstrip("/")
    if url.endswith("/dashboard"):
        url = url[:-10].rstrip("/")
    return url

def get_panel_jwt_token(panel_url: str, username: str, password: str, force_refresh: bool = False) -> str:
    """
    Retrieves or refreshes an OAuth2 JWT Bearer token for PasarGuard / Marzban / FastAPI panels.
    Caches token in memory for efficiency.
    """
    if not panel_url or not username or not password:
        return ""
    base_url = normalize_panel_url(panel_url)
    cache_key = f"{base_url}:{username}"
    now = time.time()
    if not force_refresh and cache_key in PANEL_JWT_CACHE:
        entry = PANEL_JWT_CACHE[cache_key]
        if now < entry.get("expires_at", 0):
            return entry.get("token", "")

    endpoints = [
        f"{base_url}/api/admin/token",
        f"{base_url}/dashboard/api/admin/token",
        f"{base_url}/api/token"
    ]
    data = urllib.parse.urlencode({"username": username, "password": password}).encode("utf-8")
    headers = {
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AsanVPN/1.0",
        "Content-Type": "application/x-www-form-urlencoded",
        "Accept": "application/json"
    }
    for ep in endpoints:
        try:
            req = urllib.request.Request(ep, data=data, headers=headers, method="POST")
            with urllib.request.urlopen(req, timeout=7, context=INSECURE_SSL_CTX) as res:
                if res.status == 200:
                    resp = json.loads(res.read().decode("utf-8"))
                    tok = resp.get("access_token")
                    if tok:
                        PANEL_JWT_CACHE[cache_key] = {
                            "token": tok,
                            "expires_at": now + 1800 # 30 min cache
                        }
                        return tok
        except Exception as e:
            logging.debug(f"[PanelJWT] Failed on {ep}: {e}")
    return ""

def parse_expire_to_epoch(exp_val) -> int:
    """Safely converts ISO-8601 strings ('2027-09-18T13:32:22Z'), ms/s numbers, or None to Unix epoch seconds."""
    if not exp_val:
        return 0
    if isinstance(exp_val, (int, float)):
        v = int(exp_val)
        return v // 1000 if v > 10**12 else v
    if isinstance(exp_val, str):
        exp_str = exp_val.strip()
        if not exp_str or exp_str.lower() in ["none", "null", "0"]:
            return 0
        if exp_str.isdigit():
            v = int(exp_str)
            return v // 1000 if v > 10**12 else v
        try:
            from datetime import datetime, timezone
            dt = datetime.fromisoformat(exp_str.replace("Z", "+00:00"))
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=timezone.utc)
            return int(dt.timestamp())
        except Exception:
            try:
                import email.utils
                return int(email.utils.parsedate_to_datetime(exp_str).timestamp())
            except Exception:
                return 0
    return 0

def safe_int(val, default=0) -> int:
    """Safely parses integer values without throwing ValueError."""
    try:
        if val is None or str(val).strip() == "":
            return default
        return int(float(val))
    except Exception:
        return default

def get_pasarguard_auth_headers(panel: dict, force_refresh: bool = False) -> dict:
    """
    Returns authenticated HTTP headers for a PasarGuard / Marzban panel.
    Supports both API Key (`authType == 'apiKey'` or apiKey present without user/pass)
    and OAuth2 JWT Bearer login (`username` + `password`).
    """
    p_url = (panel.get("url") or "").rstrip("/")
    p_auth = (panel.get("authType") or "apiKey").lower()
    p_key = (panel.get("apiKey") or "").strip()
    p_user = (panel.get("username") or "").strip()
    p_pass = (panel.get("password") or "").strip()

    base_headers = {
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AsanVPN/1.0",
        "Accept": "application/json",
    }

    use_api_key = bool(p_key) and (p_auth == "apikey" or not (p_user and p_pass))
    if use_api_key:
        return {
            **base_headers,
            "Authorization": f"ApiKey {p_key}",
            "X-API-KEY": p_key,
        }

    if p_user and p_pass:
        tok = get_panel_jwt_token(p_url, p_user, p_pass, force_refresh=force_refresh)
        if tok:
            return {
                **base_headers,
                "Authorization": f"Bearer {tok}",
            }

    if p_key:
        return {
            **base_headers,
            "Authorization": f"ApiKey {p_key}",
            "X-API-KEY": p_key,
        }
    return {}


PASARGUARD_GROUP_CACHE = {}


def fetch_pasarguard_allowed_group_ids(p_url: str, headers: dict) -> list:
    """Reads live group IDs permitted for this PasarGuard admin via /api/groups/simple or /api/admin."""
    p_url = (p_url or "").rstrip("/")
    if not p_url:
        return []
    try:
        req = urllib.request.Request(f"{p_url}/api/groups/simple", headers=headers)
        with urllib.request.urlopen(req, timeout=8, context=INSECURE_SSL_CTX) as res:
            if res.status == 200:
                body = json.loads(res.read().decode("utf-8"))
                groups = body.get("groups", []) if isinstance(body, dict) else (body if isinstance(body, list) else [])
                gids = [int(g["id"]) for g in groups if isinstance(g, dict) and safe_int(g.get("id")) > 0]
                if gids:
                    return list(dict.fromkeys(gids))
    except Exception:
        pass
    try:
        req = urllib.request.Request(f"{p_url}/api/admin", headers=headers)
        with urllib.request.urlopen(req, timeout=8, context=INSECURE_SSL_CTX) as res:
            if res.status == 200:
                body = json.loads(res.read().decode("utf-8"))
                allowed = (((body.get("role") or {}).get("access") or {}).get("allowed_group_ids")) if isinstance(body, dict) else None
                if isinstance(allowed, list) and allowed:
                    return [int(g) for g in allowed if safe_int(g) > 0]
    except Exception:
        pass
    return []


def get_pasarguard_group_ids(panel: dict, headers: dict, force_refresh: bool = False) -> list:
    """Discovers valid, role-permitted group_ids for a PasarGuard panel (never returns disallowed legacy group IDs)."""
    p_id = panel.get("id") or panel.get("url") or ""
    if not force_refresh and p_id in PASARGUARD_GROUP_CACHE and PASARGUARD_GROUP_CACHE[p_id]:
        return PASARGUARD_GROUP_CACHE[p_id]
    p_url = (panel.get("url") or "").rstrip("/")
    allowed_gids = fetch_pasarguard_allowed_group_ids(p_url, headers)
    explicit = panel.get("groupIds") or panel.get("group_ids")
    if isinstance(explicit, list) and explicit and not allowed_gids:
        return [int(g) for g in explicit]
    sampled_users = []
    try:
        req = urllib.request.Request(f"{p_url}/api/users?offset=0&limit=50", headers=headers)
        with urllib.request.urlopen(req, timeout=8, context=INSECURE_SSL_CTX) as res:
            if res.status == 200:
                body = json.loads(res.read().decode("utf-8"))
                sampled_users = body.get("users", []) if isinstance(body, dict) else (body if isinstance(body, list) else [])
    except Exception:
        sampled_users = []
    chosen = pqs.choose_pasarguard_default_group_ids(panel, sampled_users, allowed_group_ids=allowed_gids)
    if chosen and (sampled_users or allowed_gids):
        PASARGUARD_GROUP_CACHE[p_id] = chosen
    return chosen


def fetch_pasarguard_remote_users(panel_or_url, username: str = "", password: str = "", sub_base_url: str = "", raise_on_error: bool = False) -> list:
    """
    Fetches all users and their subscription URLs from a PasarGuard / Marzban panel
    supporting both apiKey and user/pass authentication.
    """
    if isinstance(panel_or_url, dict):
        panel = panel_or_url
        base_url = (panel.get("url") or "").rstrip("/")
        sub_base_url = (panel.get("subBaseUrl") or "").rstrip("/")
    else:
        base_url = str(panel_or_url or "").rstrip("/")
        panel = {
            "url": base_url,
            "authType": "userPass" if (username and password) else "apiKey",
            "username": username,
            "password": password,
            "subBaseUrl": sub_base_url,
        }

    headers = get_pasarguard_auth_headers(panel, force_refresh=False)
    if not headers:
        headers = get_pasarguard_auth_headers(panel, force_refresh=True)
    if not headers:
        if raise_on_error:
            raise RuntimeError("احراز هویت پنل پاسارگاد با کلید/رمز فعلی انجام نشد")
        return []

    users_list = []
    try:
        offset = 0
        limit = 100
        while True:
            req = urllib.request.Request(f"{base_url}/api/users?offset={offset}&limit={limit}", headers=headers)
            with urllib.request.urlopen(req, timeout=8, context=INSECURE_SSL_CTX) as res:
                if res.status != 200:
                    break
                body = json.loads(res.read().decode("utf-8"))
                batch = body.get("users", []) if isinstance(body, dict) else (body if isinstance(body, list) else [])
                if not batch:
                    break
                users_list.extend(batch)
                if len(batch) < limit or len(users_list) >= 500:
                    break
                offset += limit
    except Exception as e:
        logging.warning(f"[fetch_pasarguard_remote_users] Error fetching user list from {base_url}: {e}")
        if raise_on_error:
            raise
        return []

    results = []
    for u in users_list:
        uname = u.get("username") if isinstance(u, dict) else str(u)
        if not uname:
            continue
        sub_url = u.get("subscription_url") or ""
        data_limit = safe_int(u.get("data_limit")) if isinstance(u, dict) else 0
        used_traffic = safe_int(u.get("used_traffic")) if isinstance(u, dict) else 0
        expire = parse_expire_to_epoch(u.get("expire")) if isinstance(u, dict) else 0

        if not sub_url or not data_limit or not expire:
            try:
                r_detail = urllib.request.Request(f"{base_url}/api/user/{urllib.parse.quote(uname)}", headers=headers)
                with urllib.request.urlopen(r_detail, timeout=6, context=INSECURE_SSL_CTX) as res_d:
                    if res_d.status == 200:
                        u_data = json.loads(res_d.read().decode("utf-8"))
                        sub_url = u_data.get("subscription_url") or sub_url
                        if not data_limit:
                            data_limit = safe_int(u_data.get("data_limit"))
                        if not used_traffic:
                            used_traffic = safe_int(u_data.get("used_traffic"))
                        if not expire:
                            expire = parse_expire_to_epoch(u_data.get("expire"))
            except Exception as e:
                logging.debug(f"[fetch_pasarguard_remote_users] Detail fetch error for {uname}: {e}")

        if sub_url and sub_url.startswith("/"):
            if sub_base_url:
                sub_url = sub_base_url.rstrip("/") + sub_url
            else:
                sub_url = base_url + sub_url

        results.append({
            "name": uname,
            "username": uname,
            "subUrl": sub_url,
            "data_limit": data_limit,
            "used_traffic": used_traffic,
            "expire": expire,
            "note": (u.get("note") or "") if isinstance(u, dict) else "",
            "status": u.get("status", "active") if isinstance(u, dict) else "active",
            "panelType": "pasarguard"
        })

    return results

GUARD_PROTOCOL_TYPES = ("goguard", "guard", "solidlayer")


def is_guard_protocol_type(p_type: str) -> bool:
    return str(p_type or "").strip().lower() in GUARD_PROTOCOL_TYPES


def _chunk_list(items: list, size: int = 10):
    seq = list(items or [])
    for i in range(0, len(seq), max(1, int(size))):
        yield seq[i:i + max(1, int(size))]


def get_guard_jwt_token(panel_url: str, username: str, password: str, force_refresh: bool = False) -> str:
    """Retrieves or refreshes a Bearer JWT token for GuardCore/SolidLayer panels via POST /api/admins/token."""
    if not panel_url or not username or not password:
        return ""
    base_url = normalize_panel_url(panel_url)
    cache_key = f"guard:{base_url}:{username}"
    now = time.time()
    if not force_refresh and cache_key in PANEL_JWT_CACHE:
        entry = PANEL_JWT_CACHE[cache_key]
        if now < entry.get("expires_at", 0):
            return entry.get("token", "")

    payload = json.dumps({"username": username, "password": password}).encode("utf-8")
    headers = {
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AsanVPN/1.0",
        "Content-Type": "application/json",
        "Accept": "application/json",
    }
    try:
        req = urllib.request.Request(f"{base_url}/api/admins/token", data=payload, headers=headers, method="POST")
        with urllib.request.urlopen(req, timeout=8, context=INSECURE_SSL_CTX) as res:
            if res.status == 200:
                resp = json.loads(res.read().decode("utf-8"))
                tok = str(resp.get("token") or resp.get("access_token") or "").strip()
                if tok:
                    PANEL_JWT_CACHE[cache_key] = {"token": tok, "expires_at": now + 1800}
                    return tok
    except Exception as ge:
        logging.warning(f"[GuardJWT] Login failed for {base_url}: {ge}")
    return ""


def get_guard_panel_connection(
    panel: dict = None,
    panel_url: str = "",
    api_key: str = "",
    sub_base_url: str = "",
    panel_type: str = "",
    username: str = "",
    password: str = "",
    auth_type: str = "",
) -> tuple:
    """Resolves (base_url, auth_headers, sub_base, p_type) cleanly for GoGuard and SolidLayer panels."""
    p = panel if isinstance(panel, dict) else {}
    p_type = str(panel_type or p.get("type") or "goguard").strip().lower()
    raw_url = (panel_url or p.get("url") or "").strip()
    if not raw_url and p_type in ("goguard", "guard"):
        raw_url = "https://core.erfjab.com"
    base_url = normalize_panel_url(raw_url)

    raw_sub = (sub_base_url or p.get("subBaseUrl") or "").strip()
    if not raw_sub and p_type in ("goguard", "guard"):
        raw_sub = "https://versub.bertly.top"
    sub_base = raw_sub.rstrip("/")

    key = (api_key or p.get("apiKey") or "").strip()
    uname = (username or p.get("username") or "").strip()
    passwd = (password or p.get("password") or "").strip()
    a_type = (auth_type or p.get("authType") or "apiKey").strip()

    headers = {
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AsanVPN/1.0",
        "Accept": "application/json",
        "Content-Type": "application/json",
    }
    if a_type != "userPass" and key:
        headers["X-API-Key"] = key
    elif uname and passwd and base_url:
        tok = get_guard_jwt_token(base_url, uname, passwd)
        if tok:
            headers["Authorization"] = f"Bearer {tok}"
        elif key:
            headers["X-API-Key"] = key
    elif key:
        headers["X-API-Key"] = key
    elif p_type in ("goguard", "guard"):
        headers["X-API-Key"] = "7c704f070ae553721bfa91b4bcfeb84e2eaa8109d09e56d00b471e9001ed5206"

    return base_url, headers, sub_base, p_type


def fetch_goguard_raw_items(g_url: str, g_key: str = "", max_pages: int = 25, raise_on_error: bool = False, auth_headers: dict = None) -> list:
    """Paginates GoGuard/SolidLayer `/api/subscriptions?page={page}&limit=100` cleanly across all pages."""
    base_url = (g_url or "https://core.erfjab.com").strip().rstrip("/")
    if base_url.endswith("/dashboard"):
        base_url = base_url[:-10].rstrip("/")
    if isinstance(auth_headers, dict) and auth_headers:
        headers = {**auth_headers}
    else:
        headers = {
            "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AsanVPN/1.0",
            "X-API-Key": g_key,
            "Accept": "application/json",
        }
    collected = []
    seen_unames = set()
    for page in range(1, max_pages + 1):
        try:
            req = urllib.request.Request(f"{base_url}/api/subscriptions?page={page}&limit=100", headers=headers)
            with urllib.request.urlopen(req, timeout=8, context=INSECURE_SSL_CTX) as res:
                if res.status != 200:
                    raise RuntimeError(f"HTTP {res.status}")
                body = json.loads(res.read().decode("utf-8"))
        except Exception as ge:
            if raise_on_error:
                raise
            logging.warning(f"[fetch_goguard_raw_items] Page {page} error: {ge}")
            break

        items = body.get("items", []) if isinstance(body, dict) else []
        if not items:
            break
        for it in items:
            uname = str(it.get("username") or "").strip().lower()
            if uname and uname in seen_unames:
                continue
            if uname:
                seen_unames.add(uname)
            collected.append(it)

        total = safe_int(body.get("total")) if isinstance(body, dict) else 0
        if total > 0 and len(collected) >= total:
            break
        if total == 0 and len(items) < 100:
            break
    return collected


def fetch_goguard_remote_users(panel_url: str, api_key: str = "", sub_base_url: str = "", panel_type: str = "goguard", auth_headers: dict = None) -> list:
    """
    Fetches all subscriptions from GoGuard/SolidLayer panel across all pages.
    Returns list of dicts with: name, username, subUrl, data_limit, used_traffic, expire, note, panelType.
    """
    results = []
    for it in fetch_goguard_raw_items(panel_url, api_key, auth_headers=auth_headers):
        uname = it.get("username") or ""
        sub_link = it.get("subscription_link") or ""
        if sub_link and sub_link.startswith("/") and sub_base_url:
            sub_link = sub_base_url.rstrip("/") + sub_link
        elif not sub_link and it.get("access_key") and sub_base_url:
            sub_link = f"{sub_base_url.rstrip('/')}/access/{it['access_key']}"
        is_enabled = pqs.parse_goguard_enabled(it)
        results.append({
            "name": uname,
            "username": uname,
            "subUrl": sub_link,
            "data_limit": int(it.get("limit_usage") or 0),
            "used_traffic": int(it.get("total_usage") or 0),
            "expire": int(it.get("limit_expire") or 0),
            "note": it.get("note") or "",
            "enabled": is_enabled,
            "status": "active" if is_enabled else "disabled",
            "panelType": panel_type or "goguard"
        })
    return results

def sync_pasarguard_user(panel, user_data, safe_name, pin, traffic_total_bytes, expire_ts, allow_create: bool = False, force_disable: bool = False):
    """
    Syncs user to PasarGuard / Marzban panel (supports both apiKey and userPass).
    If user exists, PUT /api/user/{username} to update data_limit & expire (or disable in-place on `force_disable`).
    If not, creates ONLY when `allow_create=True`.
    Returns (sub_url, matched_uname, used_traffic).
    """
    p_id = panel.get("id") or ""
    p_url = (panel.get("url") or "https://pl.applemarket13.ir").rstrip("/")
    sub_base = (panel.get("subBaseUrl") or "").rstrip("/")
    auth_headers = get_pasarguard_auth_headers(panel)
    if not auth_headers:
        return ("", safe_name, 0)

    headers = {
        **auth_headers,
        "Content-Type": "application/json"
    }

    target_uname = resolve_panel_username(user_data, p_id) or safe_name
    raw_name = str(user_data.get("name") or user_data.get("username") or "").strip()
    panel_note = build_panel_note(user_data) or (f"AsanVPN:{pin}" if pin else "")
    candidate_names = []
    for map_key in ("remote_panel_mappings", "disabled_panel_mappings"):
        m_dict = user_data.get(map_key) or {}
        if isinstance(m_dict, dict) and p_id in m_dict and isinstance(m_dict[p_id], dict):
            prev_u = str(m_dict[p_id].get("username") or "").strip()
            if prev_u and prev_u not in candidate_names:
                candidate_names.append(prev_u)
    for cand in [target_uname, safe_name, f"user_{pin}"]:
        if cand and cand not in candidate_names:
            candidate_names.append(cand)
    pin_suffix = pin[-6:] if len(pin) >= 6 else pin

    matched_uname = None
    sub_url = ""
    used_traffic = 0
    matched_group_ids = None

    for c_name in candidate_names:
        if pqs.is_conflicting_pin_username(c_name, pin):
            continue
        try:
            req_chk = urllib.request.Request(f"{p_url}/api/user/{urllib.parse.quote(c_name)}", headers=headers)
            with urllib.request.urlopen(req_chk, timeout=6, context=INSECURE_SSL_CTX) as res_chk:
                if res_chk.status == 200:
                    chk_data = json.loads(res_chk.read().decode("utf-8"))
                    chk_note = str(chk_data.get("note") or "")
                    # Guard against hijacking a different user's account with identical safe_name
                    if pin and "AsanVPN:" in chk_note and f"AsanVPN:{pin}" not in chk_note:
                        continue
                    chk_uname = str(chk_data.get("username") or "")
                    if pqs.is_conflicting_pin_username(chk_uname, pin):
                        continue
                    matched_uname = chk_data.get("username")
                    sub_url = chk_data.get("subscription_url") or ""
                    used_traffic = safe_int(chk_data.get("used_traffic"))
                    matched_group_ids = chk_data.get("group_ids") if isinstance(chk_data.get("group_ids"), list) else []
                    break
        except Exception:
            pass

    if not matched_uname and pin_suffix:
        try:
            offset = 0
            while offset < 2000:
                req_list = urllib.request.Request(f"{p_url}/api/users?offset={offset}&limit=100", headers=headers)
                with urllib.request.urlopen(req_list, timeout=8, context=INSECURE_SSL_CTX) as res_l:
                    if res_l.status != 200:
                        break
                    users_l = json.loads(res_l.read().decode("utf-8")).get("users", [])
                    if not users_l:
                        break
                    for it in users_l:
                        u_it = str(it.get("username") or "")
                        n_it = str(it.get("note") or "")
                        if pin and (f"AsanVPN:{pin}" in n_it or re.search(rf"(?<!\d){re.escape(pin)}(?!\d)", u_it) or re.search(rf"(?<!\d){re.escape(pin)}(?!\d)", n_it)):
                            matched_uname = u_it
                            sub_url = it.get("subscription_url") or ""
                            used_traffic = safe_int(it.get("used_traffic"))
                            matched_group_ids = it.get("group_ids") if isinstance(it.get("group_ids"), list) else []
                            break
                        if u_it.lower().endswith(f"_{pin_suffix}"):
                            matched_uname = u_it
                            sub_url = it.get("subscription_url") or ""
                            used_traffic = safe_int(it.get("used_traffic"))
                            matched_group_ids = it.get("group_ids") if isinstance(it.get("group_ids"), list) else []
                            break
                    if matched_uname or len(users_l) < 100:
                        break
                    offset += 100
        except Exception:
            pass

    db_total = int(user_data.get("traffic_total_bytes") or 0)
    db_rem = user_data.get("traffic_remaining_bytes")
    is_unlimited = db_total <= 0 or (db_rem is not None and int(db_rem) < 0)
    rem_target = max(0, int(db_rem)) if (not is_unlimited and db_rem is not None) else traffic_total_bytes

    if matched_uname:
        if force_disable:
            update_dict = {
                "status": "disabled",
                "note": panel_note,
            }
            update_payload = json.dumps(update_dict).encode("utf-8")
            try:
                req_up = urllib.request.Request(f"{p_url}/api/user/{urllib.parse.quote(matched_uname)}", data=update_payload, headers=headers, method="PUT")
                with urllib.request.urlopen(req_up, timeout=8, context=INSECURE_SSL_CTX) as res_up:
                    if res_up.status == 200:
                        up_data = json.loads(res_up.read().decode("utf-8"))
                        sub_url = up_data.get("subscription_url") or sub_url
                        used_traffic = safe_int(up_data.get("used_traffic"), used_traffic)
                        logging.info(f"[PasarGuard] Disabled unassigned user {matched_uname} on {panel.get('name')}")
            except Exception as up_err:
                logging.warning(f"[PasarGuard] Disable error for {matched_uname}: {up_err}")
        else:
            eff_limit = pqs.compute_panel_target_limit(used_traffic, rem_target, is_unlimited) if not is_unlimited else traffic_total_bytes
            eff_active = bool(user_data.get("active", True)) and (is_unlimited or rem_target > 0)
            update_dict = {
                "data_limit": eff_limit,
                "expire": expire_ts if expire_ts and expire_ts > 1000000000 else 0,
                "status": "active" if eff_active else "disabled",
                "note": panel_note
            }
            if not matched_group_ids:
                repaired_gids = get_pasarguard_group_ids(panel, headers)
                if repaired_gids:
                    update_dict["group_ids"] = repaired_gids
                    logging.info(f"[PasarGuard] Healing empty group_ids for {matched_uname} -> {repaired_gids}")
            update_payload = json.dumps(update_dict).encode("utf-8")
            try:
                req_up = urllib.request.Request(f"{p_url}/api/user/{urllib.parse.quote(matched_uname)}", data=update_payload, headers=headers, method="PUT")
                with urllib.request.urlopen(req_up, timeout=8, context=INSECURE_SSL_CTX) as res_up:
                    if res_up.status == 200:
                        up_data = json.loads(res_up.read().decode("utf-8"))
                        sub_url = up_data.get("subscription_url") or sub_url
                        used_traffic = safe_int(up_data.get("used_traffic"), used_traffic)
                        record_panel_sync_anomaly(p_id, False)
                        logging.info(f"[PasarGuard] Updated credits for {matched_uname}: limit={eff_limit}, expire={expire_ts}, active={eff_active}")
            except urllib.error.HTTPError as up_http_err:
                err_body = ""
                try:
                    err_body = up_http_err.read().decode("utf-8", errors="ignore")[:240]
                except Exception:
                    pass
                logging.warning(f"[PasarGuard] Update HTTP {up_http_err.code} for {matched_uname}: {err_body}")
                if up_http_err.code in (402, 403, 429) or any(k in err_body.lower() for k in ("traffic", "quota", "limit", "credit", "balance", "insufficient", "suspend")):
                    record_panel_sync_anomaly(p_id, True, f"HTTP {up_http_err.code}: {err_body[:80]}")
            except Exception as up_err:
                logging.warning(f"[PasarGuard] Update error for {matched_uname}: {up_err}")
        if not sub_url:
            try:
                req_d = urllib.request.Request(f"{p_url}/api/user/{urllib.parse.quote(matched_uname)}", headers=headers)
                with urllib.request.urlopen(req_d, timeout=6, context=INSECURE_SSL_CTX) as res_d:
                    if res_d.status == 200:
                        d_data = json.loads(res_d.read().decode("utf-8"))
                        sub_url = d_data.get("subscription_url") or sub_url
            except Exception:
                pass
    else:
        if force_disable or not allow_create:
            logging.info(f"[PasarGuard] No existing user on {panel.get('name')} for PIN {pin}; skipping create (allow_create={allow_create}, force_disable={force_disable})")
            return ("", "", 0)
        eff_limit = pqs.compute_panel_target_limit(0, rem_target, is_unlimited) if not is_unlimited else traffic_total_bytes
        eff_active = bool(user_data.get("active", True)) and (is_unlimited or rem_target > 0)
        gids = get_pasarguard_group_ids(panel, headers)
        create_uname = target_uname if (target_uname and not pqs.is_conflicting_pin_username(target_uname, pin)) else (f"u_{pin}" if pin else safe_name)
        create_body = {
            "username": create_uname,
            "expire": expire_ts if expire_ts and expire_ts > 1000000000 else 0,
            "data_limit": eff_limit,
            "data_limit_reset_strategy": "no_reset",
            "status": "active" if eff_active else "disabled",
            "note": panel_note,
            "proxy_settings": {
                "vless": {"id": str(uuid.uuid4())},
                "vmess": {"id": str(uuid.uuid4())},
                "trojan": {"password": secrets.token_hex(16)},
                "shadowsocks": {"password": secrets.token_hex(16), "method": "chacha20-ietf-poly1305"}
            }
        }
        if gids:
            create_body["group_ids"] = gids
        def _post_create(body_dict):
            req_cr = urllib.request.Request(
                f"{p_url}/api/user",
                data=json.dumps(body_dict).encode("utf-8"),
                headers=headers,
                method="POST",
            )
            with urllib.request.urlopen(req_cr, timeout=8, context=INSECURE_SSL_CTX) as res_cr:
                if res_cr.status in [200, 201]:
                    cr_data = json.loads(res_cr.read().decode("utf-8"))
                    return (cr_data.get("username"), cr_data.get("subscription_url") or "")
            return (None, "")

        try:
            matched_uname, sub_url = _post_create(create_body)
            if matched_uname:
                logging.info(f"[PasarGuard] Created user {matched_uname} on {panel.get('name')} with limit={eff_limit}, active={eff_active}, group_ids={create_body.get('group_ids')}")
        except urllib.error.HTTPError as cr_http_err:
            err_body = ""
            try:
                err_body = cr_http_err.read().decode("utf-8", errors="replace")[:400]
            except Exception:
                pass
            logging.warning(f"[PasarGuard] Create error for {create_uname} on {panel.get('name')}: HTTP {cr_http_err.code} {err_body}")
            if cr_http_err.code == 404 and "group" in err_body.lower():
                PASARGUARD_GROUP_CACHE.pop(p_id, None)
                refreshed_gids = get_pasarguard_group_ids(panel, headers, force_refresh=True)
                if refreshed_gids and refreshed_gids != gids:
                    create_body["group_ids"] = refreshed_gids
                    try:
                        matched_uname, sub_url = _post_create(create_body)
                        if matched_uname:
                            logging.info(f"[PasarGuard] Retry created user {matched_uname} on {panel.get('name')} with refreshed group_ids={refreshed_gids}")
                    except Exception as retry_err:
                        logging.warning(f"[PasarGuard] Retry create failed for {create_uname}: {retry_err}")
            if not matched_uname:
                # Idempotent recovery on 409 / already-exists: verify owner, search list if needed, and PUT sync
                try:
                    req_rec = urllib.request.Request(f"{p_url}/api/user/{urllib.parse.quote(create_uname)}", headers=headers)
                    with urllib.request.urlopen(req_rec, timeout=6, context=INSECURE_SSL_CTX) as res_rec:
                        if res_rec.status == 200:
                            rec_data = json.loads(res_rec.read().decode("utf-8"))
                            rec_note = str(rec_data.get("note") or "")
                            if not pin or f"AsanVPN:{pin}" in rec_note or not pqs.is_conflicting_pin_username(rec_data.get("username") or "", pin):
                                matched_uname = rec_data.get("username") or create_uname
                                sub_url = rec_data.get("subscription_url") or ""
                                used_traffic = safe_int(rec_data.get("used_traffic"))
                                matched_group_ids = rec_data.get("group_ids") if isinstance(rec_data.get("group_ids"), list) else []
                except Exception:
                    pass
            if not matched_uname and pin:
                try:
                    offset = 0
                    while offset < 2000:
                        req_rl = urllib.request.Request(f"{p_url}/api/users?offset={offset}&limit=100", headers=headers)
                        with urllib.request.urlopen(req_rl, timeout=8, context=INSECURE_SSL_CTX) as res_rl:
                            if res_rl.status != 200:
                                break
                            users_rl = json.loads(res_rl.read().decode("utf-8")).get("users", [])
                            if not users_rl:
                                break
                            for it in users_rl:
                                u_it = str(it.get("username") or "")
                                n_it = str(it.get("note") or "")
                                if (f"AsanVPN:{pin}" in n_it or re.search(rf"(?<!\d){re.escape(pin)}(?!\d)", u_it) or re.search(rf"(?<!\d){re.escape(pin)}(?!\d)", n_it)):
                                    if not pqs.is_conflicting_pin_username(u_it, pin):
                                        matched_uname = u_it
                                        sub_url = it.get("subscription_url") or ""
                                        used_traffic = safe_int(it.get("used_traffic"))
                                        matched_group_ids = it.get("group_ids") if isinstance(it.get("group_ids"), list) else []
                                        break
                            if matched_uname or len(users_rl) < 100:
                                break
                            offset += 100
                except Exception:
                    pass
            if matched_uname:
                # Ensure recovered PasarGuard record has live quota, expire, status, and groups
                rec_put = {
                    "data_limit": pqs.compute_panel_target_limit(used_traffic, rem_target, is_unlimited) if not is_unlimited else traffic_total_bytes,
                    "expire": expire_ts if expire_ts and expire_ts > 1000000000 else 0,
                    "status": "active" if eff_active else "disabled",
                    "note": panel_note,
                }
                if not matched_group_ids and gids:
                    rec_put["group_ids"] = gids
                try:
                    req_rp = urllib.request.Request(f"{p_url}/api/user/{urllib.parse.quote(matched_uname)}", data=json.dumps(rec_put).encode("utf-8"), headers=headers, method="PUT")
                    with urllib.request.urlopen(req_rp, timeout=8, context=INSECURE_SSL_CTX) as res_rp:
                        if res_rp.status == 200:
                            rp_data = json.loads(res_rp.read().decode("utf-8"))
                            sub_url = rp_data.get("subscription_url") or sub_url
                            used_traffic = safe_int(rp_data.get("used_traffic"), used_traffic)
                except Exception as rp_err:
                    logging.warning(f"[PasarGuard] Recovered PUT sync failed for {matched_uname}: {rp_err}")
        except Exception as cr_err:
            logging.warning(f"[PasarGuard] Create error for {create_uname} on {panel.get('name')}: {cr_err}")
            try:
                req_rec = urllib.request.Request(f"{p_url}/api/user/{urllib.parse.quote(create_uname)}", headers=headers)
                with urllib.request.urlopen(req_rec, timeout=6, context=INSECURE_SSL_CTX) as res_rec:
                    if res_rec.status == 200:
                        rec_data = json.loads(res_rec.read().decode("utf-8"))
                        rec_note = str(rec_data.get("note") or "")
                        if not pin or f"AsanVPN:{pin}" in rec_note or not pqs.is_conflicting_pin_username(rec_data.get("username") or "", pin):
                            matched_uname = rec_data.get("username") or create_uname
                            sub_url = rec_data.get("subscription_url") or ""
                            used_traffic = safe_int(rec_data.get("used_traffic"))
            except Exception:
                pass

    if sub_url and sub_url.startswith("/"):
        sub_url = (sub_base or p_url) + sub_url

    return (sub_url, matched_uname or safe_name, used_traffic)

def normalize_goguard_service_ids(raw_services, default_ids: list = None) -> list:
    """Normalizes GoGuard/SolidLayer service IDs into a non-empty list of positive integers."""
    fallback = list(default_ids) if isinstance(default_ids, list) and default_ids else [1]
    if not isinstance(raw_services, list):
        return fallback
    cleaned = []
    for item in raw_services:
        try:
            sid = int(item)
            if sid > 0 and sid not in cleaned:
                cleaned.append(sid)
        except Exception:
            pass
    return cleaned if cleaned else fallback


def fetch_goguard_services(panel_url: str, api_key: str = "", auth_headers: dict = None, panel_type: str = "goguard") -> list:
    """Fetches available service definitions (id, name) from a GoGuard or SolidLayer panel."""
    if isinstance(auth_headers, dict) and auth_headers:
        g_url = normalize_panel_url(panel_url)
        headers = {**auth_headers}
    else:
        g_url, headers, _, _ = get_guard_panel_connection(
            panel_url=panel_url,
            api_key=api_key,
            panel_type=panel_type,
        )
    req = urllib.request.Request(f"{g_url}/api/services?limit=100", headers=headers)
    with urllib.request.urlopen(req, timeout=8, context=INSECURE_SSL_CTX) as res:
        body = json.loads(res.read().decode("utf-8"))
    items = body.get("items", []) if isinstance(body, dict) else []
    services = []
    for it in items:
        try:
            sid = int(it.get("id"))
            sname = str(it.get("name") or f"Service #{sid}").strip()
            services.append({"id": sid, "name": sname})
        except Exception:
            pass
    return services


def resolve_guard_panel_service_ids(panel: dict, user_data: dict = None) -> list:
    """Resolves service IDs per panel type (SolidLayer defaults to [4] Full, GoGuard defaults to [1])."""
    p_type = str((panel or {}).get("type") or "goguard").strip().lower()
    raw_override = None
    if isinstance(user_data, dict):
        if p_type == "solidlayer":
            raw_override = user_data.get("solidlayer_services")
        else:
            raw_override = user_data.get("goguard_services")
    if isinstance(raw_override, list) and raw_override:
        return normalize_goguard_service_ids(raw_override, default_ids=([4] if p_type == "solidlayer" else [1]))
    panel_svcs = (panel or {}).get("goguardServices")
    if isinstance(panel_svcs, list) and panel_svcs:
        return normalize_goguard_service_ids(panel_svcs, default_ids=([4] if p_type == "solidlayer" else [1]))
    if p_type == "solidlayer":
        try:
            g_url, g_headers, _, _ = get_guard_panel_connection(panel=panel)
            live_svcs = fetch_goguard_services(g_url, auth_headers=g_headers, panel_type="solidlayer")
            if live_svcs:
                return [int(live_svcs[0]["id"])]
        except Exception:
            pass
        return [4]
    return [1]


def sync_goguard_user(panel, user_data, safe_name, pin, traffic_total_bytes, expire_ts, allow_create: bool = False, force_disable: bool = False):
    """
    Syncs user to GoGuard or SolidLayer panel.
    Checks subscriptions for matching pin in note or username.
    Enforces regex (lowercase letters, numbers, underscore only; length 3-30).
    Applies configured `services` (from user override or panel.goguardServices).
    If exists: updates (or disables in-place when `force_disable=True`).
    If not: POST /api/subscriptions ONLY when `allow_create=True`.
    Returns (sub_url, matched_uname, used_traffic).
    """
    g_url, headers, sub_base, p_type = get_guard_panel_connection(panel=panel)
    if not g_url:
        return ("", "", 0)
    target_services = resolve_guard_panel_service_ids(panel, user_data)
    log_tag = "SolidLayer" if p_type == "solidlayer" else "GoGuard"

    g_pid = panel.get("id") or ("panel_solidlayer_default" if p_type == "solidlayer" else "panel_goguard_default")
    clean_g_name = resolve_panel_username(user_data, g_pid) or f"u_{pin}"
    clean_g_name = re.sub(r'[^a-z0-9_]', '', clean_g_name.lower()).strip('_')
    if len(clean_g_name) > 30:
        if pin and clean_g_name.endswith(f"_{pin}"):
            max_pref = max(1, 30 - len(pin) - 1)
            pref = clean_g_name[:-len(pin) - 1][:max_pref].strip('_') or "u"
            clean_g_name = f"{pref}_{pin}"
        else:
            clean_g_name = clean_g_name[:30]
    if len(clean_g_name) < 3:
        clean_g_name = f"u_{pin}" if pin else f"u_{clean_g_name}"
    gg_note = build_panel_note(user_data) or (f"AsanVPN:{pin}" if pin else "")
    tg_id_str = str(user_data.get("telegram_id") or "").strip()

    matched_item = None
    mapped_g_unames = set()
    for map_key in ("remote_panel_mappings", "disabled_panel_mappings"):
        m_dict = user_data.get(map_key) or {}
        if isinstance(m_dict, dict) and isinstance(m_dict.get(g_pid), dict):
            mu = str(m_dict[g_pid].get("username") or "").strip().lower()
            if mu:
                mapped_g_unames.add(mu)

    try:
        for it in fetch_goguard_raw_items(g_url, raise_on_error=True, auth_headers=headers):
            u_it = (it.get("username") or "").lower()
            n_it = str(it.get("note") or "").lower()
            if pin and "asanvpn:" in n_it and f"asanvpn:{pin.lower()}" not in n_it:
                continue
            if (
                (u_it and u_it in mapped_g_unames)
                or (pin and (pin in n_it or re.search(rf"(?<!\d){re.escape(pin)}(?!\d)", u_it) or (len(pin) >= 6 and u_it.endswith(f"_{pin[-6:]}"))))
                or (clean_g_name and clean_g_name == u_it)
            ):
                matched_item = it
                break
    except Exception as ge:
        logging.warning(f"[{log_tag}] List error: {ge}")

    sub_url = ""
    used_traffic = 0
    matched_uname = matched_item.get("username") if matched_item else clean_g_name

    db_total = int(user_data.get("traffic_total_bytes") or 0)
    db_rem = user_data.get("traffic_remaining_bytes")
    is_unlimited = db_total <= 0 or (db_rem is not None and int(db_rem) < 0)
    rem_target = max(0, int(db_rem)) if (not is_unlimited and db_rem is not None) else traffic_total_bytes
    now_ts = int(time.time())
    exp_int = int(expire_ts or 0)
    is_expired_ts = bool(exp_int > 1000000000 and exp_int <= now_ts)
    safe_limit_expire = exp_int if (exp_int > 1000000000 and not is_expired_ts) else 0

    if matched_item:
        sub_url = matched_item.get("subscription_link") or ""
        if not sub_url and matched_item.get("access_key") and sub_base:
            sub_url = f"{sub_base}/access/{matched_item['access_key']}"
        used_traffic = safe_int(matched_item.get("total_usage"))
        if force_disable:
            try:
                prev_enabled = pqs.parse_goguard_enabled(matched_item)
                if prev_enabled:
                    toggle_payload = json.dumps({"usernames": [matched_item["username"]]}).encode("utf-8")
                    req_tog = urllib.request.Request(f"{g_url}/api/subscriptions/disable", data=toggle_payload, headers=headers, method="POST")
                    with urllib.request.urlopen(req_tog, timeout=6, context=INSECURE_SSL_CTX):
                        pass
                cur_lim = safe_int(matched_item.get("limit_usage"))
                cur_exp = safe_int(matched_item.get("limit_expire"))
                put_payload = json.dumps({
                    "usernames": [matched_item["username"]],
                    "limit_usage": cur_lim,
                    "limit_expire": cur_exp if cur_exp > now_ts else 0,
                    "enabled": False,
                    "services": matched_item.get("services") or target_services,
                }).encode("utf-8")
                req_put = urllib.request.Request(f"{g_url}/api/subscriptions", data=put_payload, headers=headers, method="PUT")
                with urllib.request.urlopen(req_put, timeout=8, context=INSECURE_SSL_CTX):
                    pass
                logging.info(f"[{log_tag}] Disabled unassigned subscription for {matched_item['username']}")
            except urllib.error.HTTPError as pe:
                err_b = ""
                try:
                    err_b = pe.read().decode("utf-8", errors="ignore")[:200]
                except Exception:
                    pass
                logging.warning(f"[{log_tag}] Disable error for {matched_item.get('username')}: {pe} {err_b}")
            except Exception as pe:
                logging.warning(f"[{log_tag}] Disable error for {matched_item.get('username')}: {pe}")
        else:
            eff_limit = pqs.compute_panel_target_limit(used_traffic, rem_target, is_unlimited) if not is_unlimited else traffic_total_bytes
            eff_active = bool(user_data.get("active", True)) and (not is_expired_ts) and (is_unlimited or rem_target > 0)
            put_body = {
                "usernames": [matched_item["username"]],
                "limit_usage": eff_limit,
                "limit_expire": safe_limit_expire,
                "enabled": eff_active,
                "services": target_services,
                "note": gg_note,
            }
            if tg_id_str:
                put_body["telegram_id"] = tg_id_str
            put_payload = json.dumps(put_body).encode("utf-8")
            try:
                req_put = urllib.request.Request(f"{g_url}/api/subscriptions", data=put_payload, headers=headers, method="PUT")
                with urllib.request.urlopen(req_put, timeout=8, context=INSECURE_SSL_CTX) as res_put:
                    if res_put.status == 200:
                        logging.info(f"[{log_tag}] Updated subscription for {matched_item['username']}: limit={eff_limit}, expire={safe_limit_expire}, enabled={eff_active}, services={target_services}")
                prev_enabled = pqs.parse_goguard_enabled(matched_item)
                if prev_enabled != eff_active:
                    toggle_ep = "enable" if eff_active else "disable"
                    toggle_payload = json.dumps({"usernames": [matched_item["username"]]}).encode("utf-8")
                    req_tog = urllib.request.Request(f"{g_url}/api/subscriptions/{toggle_ep}", data=toggle_payload, headers=headers, method="POST")
                    with urllib.request.urlopen(req_tog, timeout=6, context=INSECURE_SSL_CTX):
                        pass
            except urllib.error.HTTPError as pe:
                err_b = ""
                try:
                    err_b = pe.read().decode("utf-8", errors="ignore")[:200]
                except Exception:
                    pass
                logging.warning(f"[{log_tag}] Put error: {pe} {err_b}")
            except Exception as pe:
                logging.warning(f"[{log_tag}] Put error: {pe}")
    else:
        if force_disable or not allow_create:
            logging.info(f"[{log_tag}] No existing subscription on {panel.get('name')} for PIN {pin}; skipping create (allow_create={allow_create}, force_disable={force_disable})")
            return ("", "", 0)
        eff_limit = pqs.compute_panel_target_limit(0, rem_target, is_unlimited) if not is_unlimited else traffic_total_bytes
        eff_active = bool(user_data.get("active", True)) and (not is_expired_ts) and (is_unlimited or rem_target > 0)
        g_cand = clean_g_name
        post_body = {
            "username": g_cand,
            "limit_usage": eff_limit,
            "limit_expire": safe_limit_expire,
            "services": target_services,
            "note": gg_note
        }
        if tg_id_str:
            post_body["telegram_id"] = tg_id_str
        post_payload = json.dumps(post_body).encode("utf-8")
        try:
            req_post = urllib.request.Request(f"{g_url}/api/subscriptions", data=post_payload, headers=headers, method="POST")
            with urllib.request.urlopen(req_post, timeout=8, context=INSECURE_SSL_CTX) as res_post:
                if res_post.status in [200, 201]:
                    cr_data = json.loads(res_post.read().decode("utf-8"))
                    item_cr = cr_data[0] if (isinstance(cr_data, list) and cr_data) else (cr_data if isinstance(cr_data, dict) else {})
                    sub_url = item_cr.get("subscription_link") or ""
                    if not sub_url and item_cr.get("access_key") and sub_base:
                        sub_url = f"{sub_base}/access/{item_cr['access_key']}"
                    matched_uname = item_cr.get("username") or g_cand
                    logging.info(f"[{log_tag}] Created subscription for {matched_uname}: limit={eff_limit}, expire={safe_limit_expire}, enabled={eff_active}, services={target_services}")
                    if not eff_active and matched_uname:
                        try:
                            dis_payload = json.dumps({"usernames": [matched_uname]}).encode("utf-8")
                            req_dis = urllib.request.Request(f"{g_url}/api/subscriptions/disable", data=dis_payload, headers=headers, method="POST")
                            with urllib.request.urlopen(req_dis, timeout=6, context=INSECURE_SSL_CTX):
                                pass
                        except Exception:
                            pass
        except urllib.error.HTTPError as pe:
            err_b = ""
            try:
                err_b = pe.read().decode("utf-8", errors="ignore")[:200]
            except Exception:
                pass
            logging.warning(f"[{log_tag}] Post error for {g_cand}: {pe} {err_b}")
            # Idempotent recovery on 409 / already-exists: match by PIN in note/username OR exact username, then PUT sync
            try:
                rec_item = None
                for it_rec in fetch_goguard_raw_items(g_url, auth_headers=headers):
                    ur_l = str(it_rec.get("username") or "").lower()
                    nr_l = str(it_rec.get("note") or "").lower()
                    if pin and "asanvpn:" in nr_l and f"asanvpn:{pin.lower()}" not in nr_l:
                        continue
                    pin_match = bool(pin) and (
                        f"asanvpn:{pin.lower()}" in nr_l
                        or pin.lower() in nr_l
                        or bool(re.search(rf"(?<!\d){re.escape(pin)}(?!\d)", ur_l))
                    )
                    if pin_match or (ur_l == g_cand.lower() and (not pin or not pqs.is_conflicting_pin_username(ur_l, pin))):
                        rec_item = it_rec
                        break
                if rec_item:
                    matched_uname = rec_item.get("username") or g_cand
                    sub_url = rec_item.get("subscription_link") or ""
                    if not sub_url and rec_item.get("access_key") and sub_base:
                        sub_url = f"{sub_base}/access/{rec_item['access_key']}"
                    used_traffic = safe_int(rec_item.get("total_usage"))
                    rec_eff_limit = pqs.compute_panel_target_limit(used_traffic, rem_target, is_unlimited) if not is_unlimited else traffic_total_bytes
                    rec_put_body = {
                        "usernames": [matched_uname],
                        "limit_usage": rec_eff_limit,
                        "limit_expire": safe_limit_expire,
                        "enabled": eff_active,
                        "services": target_services,
                        "note": gg_note,
                    }
                    if tg_id_str:
                        rec_put_body["telegram_id"] = tg_id_str
                    req_rp = urllib.request.Request(f"{g_url}/api/subscriptions", data=json.dumps(rec_put_body).encode("utf-8"), headers=headers, method="PUT")
                    with urllib.request.urlopen(req_rp, timeout=8, context=INSECURE_SSL_CTX):
                        logging.info(f"[{log_tag}] Recovered & synced conflict subscription for {matched_uname}")
                    prev_enabled_rec = pqs.parse_goguard_enabled(rec_item)
                    if prev_enabled_rec != eff_active:
                        tog_ep = "enable" if eff_active else "disable"
                        req_tog = urllib.request.Request(f"{g_url}/api/subscriptions/{tog_ep}", data=json.dumps({"usernames": [matched_uname]}).encode("utf-8"), headers=headers, method="POST")
                        with urllib.request.urlopen(req_tog, timeout=6, context=INSECURE_SSL_CTX):
                            pass
            except Exception as rec_err:
                logging.warning(f"[{log_tag}] Conflict recovery warning for {g_cand}: {rec_err}")

    if sub_url and sub_url.startswith("/") and sub_base:
        sub_url = sub_base + sub_url

    return (sub_url, matched_uname, used_traffic)


def get_rebecca_auth_headers(panel: dict) -> dict:
    """Build Authorization Bearer headers for Rebecca panel API keys (rk_...) or JWT tokens."""
    token = str(panel.get("apiKey") or "").strip()
    if not token:
        p_url = normalize_panel_url(panel.get("url") or "")
        p_user = str(panel.get("username") or "").strip()
        p_pass = str(panel.get("password") or "").strip()
        if p_url and p_user and p_pass:
            token = get_panel_jwt_token(p_url, p_user, p_pass)
    if not token:
        return {}
    return {
        "Authorization": f"Bearer {token}",
        "Content-Type": "application/json",
        "Accept": "application/json",
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AsanVPN/1.0",
    }


def fetch_rebecca_services(panel: dict, raise_on_error: bool = False) -> list:
    """Fetch services from Rebecca via GET /api/v2/services?limit=none (no /api/services route exists)."""
    base_url = normalize_panel_url(panel.get("url") or "")
    headers = get_rebecca_auth_headers(panel)
    if not base_url or not headers:
        if raise_on_error:
            raise RuntimeError("Missing Rebecca URL or API key")
        return []
    try:
        req = urllib.request.Request(f"{base_url}/api/v2/services?limit=none", headers=headers)
        with urllib.request.urlopen(req, timeout=10, context=INSECURE_SSL_CTX) as res:
            data = json.loads(res.read().decode("utf-8"))
            svcs = data.get("services") if isinstance(data, dict) else (data if isinstance(data, list) else [])
            return [s for s in (svcs or []) if isinstance(s, dict) and safe_int(s.get("id")) > 0]
    except Exception as e:
        if raise_on_error:
            raise
        logging.warning(f"[Rebecca] Error fetching services from {base_url}: {e}")
        return []


def resolve_rebecca_service_id(panel: dict) -> int:
    explicit = safe_int(panel.get("serviceId"), 0)
    if explicit > 0:
        return explicit
    svcs = fetch_rebecca_services(panel)
    if svcs:
        return safe_int(svcs[0].get("id"), 1)
    return 1


def fetch_rebecca_remote_users(panel: dict, raise_on_error: bool = False) -> list:
    """Paginates Rebecca GET /api/users?offset={offset}&limit=100."""
    base_url = normalize_panel_url(panel.get("url") or "")
    sub_base = normalize_panel_url(panel.get("subBaseUrl") or base_url)
    headers = get_rebecca_auth_headers(panel)
    if not base_url or not headers:
        if raise_on_error:
            raise RuntimeError("Missing Rebecca URL or API key")
        return []
    out = []
    offset = 0
    while offset < 5000:
        url = f"{base_url}/api/users?offset={offset}&limit=100"
        try:
            req = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(req, timeout=10, context=INSECURE_SSL_CTX) as res:
                if res.status != 200:
                    raise RuntimeError(f"Rebecca HTTP {res.status}")
                payload = json.loads(res.read().decode("utf-8"))
                users_l = payload.get("users") if isinstance(payload, dict) else []
                if not isinstance(users_l, list) or not users_l:
                    break
                for it in users_l:
                    if not isinstance(it, dict):
                        continue
                    uname = str(it.get("username") or "").strip()
                    if not uname:
                        continue
                    s_url = str(it.get("subscription_url") or "").strip()
                    if s_url and s_url.startswith("/") and sub_base:
                        s_url = sub_base.rstrip("/") + s_url
                    st = str(it.get("status") or "active").strip().lower()
                    out.append({
                        "id": it.get("id"),
                        "name": uname,
                        "username": uname,
                        "subUrl": s_url,
                        "subscription_url": s_url,
                        "data_limit": max(0, safe_int(it.get("data_limit"), 0)),
                        "used_traffic": max(0, safe_int(it.get("used_traffic"), 0)),
                        "expire": pqs.parse_epoch_seconds(it.get("expire")),
                        "note": str(it.get("note") or ""),
                        "status": st,
                        "enabled": st == "active",
                        "service_id": it.get("service_id"),
                        "panelType": "rebecca",
                    })
                if len(users_l) < 100:
                    break
                offset += 100
        except Exception as e:
            if raise_on_error:
                raise
            logging.warning(f"[Rebecca] Error fetching users from {base_url}: {e}")
            break
    return out


def sync_rebecca_user(panel, user_data, safe_name, pin, traffic_total_bytes, expire_ts, allow_create: bool = False, force_disable: bool = False):
    """
    Syncs a user to Rebecca panel using Bearer API key (rk_...) or admin JWT.
    - Existing user: PUT /api/user/{username} (partial update)
    - New user (only if allow_create=True): POST /api/user with required service_id
    - force_disable=True disables status in-place without deleting.
    """
    base_url = normalize_panel_url(panel.get("url") or "")
    sub_base = normalize_panel_url(panel.get("subBaseUrl") or base_url)
    headers = get_rebecca_auth_headers(panel)
    if not base_url or not headers:
        return ("", safe_name, 0)

    r_pid = panel.get("id") or "panel_rebecca_default"
    mappings = user_data.get("remote_panel_mappings") if isinstance(user_data.get("remote_panel_mappings"), dict) else {}
    disabled_maps = user_data.get("disabled_panel_mappings") if isinstance(user_data.get("disabled_panel_mappings"), dict) else {}

    cand_names = []
    for src_map in (mappings, disabled_maps):
        ent = src_map.get(r_pid) if isinstance(src_map.get(r_pid), dict) else None
        if ent and ent.get("username"):
            mu = str(ent["username"]).strip()
            if mu and mu not in cand_names and not pqs.is_conflicting_pin_username(mu, pin):
                cand_names.append(mu)
    for c in (safe_name, f"u_{pin}" if pin else "", f"user_{pin}" if pin else ""):
        if c and c not in cand_names and not pqs.is_conflicting_pin_username(c, pin):
            cand_names.append(c)

    def _search_user_by_username(target_uname: str):
        if not target_uname:
            return None
        try:
            s_url = f"{base_url}/api/users?search={urllib.parse.quote(target_uname)}"
            req_s = urllib.request.Request(s_url, headers=headers)
            with urllib.request.urlopen(req_s, timeout=8, context=INSECURE_SSL_CTX) as res_s:
                if res_s.status == 200:
                    payload = json.loads(res_s.read().decode("utf-8"))
                    rows = payload.get("users") if isinstance(payload, dict) else []
                    for row in (rows or []):
                        if isinstance(row, dict) and str(row.get("username") or "").strip().lower() == target_uname.strip().lower():
                            return row
        except Exception as se:
            logging.warning(f"[Rebecca] search fallback for {target_uname} error: {se}")
        return None

    existing_item = None
    for cand in cand_names:
        try:
            req_get = urllib.request.Request(f"{base_url}/api/user/{urllib.parse.quote(cand)}", headers=headers)
            with urllib.request.urlopen(req_get, timeout=8, context=INSECURE_SSL_CTX) as res_get:
                if res_get.status == 200:
                    existing_item = json.loads(res_get.read().decode("utf-8"))
                    break
        except urllib.error.HTTPError as he:
            if he.code == 404:
                continue
            if he.code == 409:
                # Rebecca returns HTTP 409 ("Username has been reassigned. Use the user ID.")
                # Resolve the active record via /api/users?search={cand} and operate via /api/users/by-id/{id}.
                found = _search_user_by_username(cand)
                if found:
                    existing_item = found
                    break
                continue
            logging.warning(f"[Rebecca] GET user {cand} error: {he}")
        except Exception as e:
            logging.warning(f"[Rebecca] GET user {cand} error: {e}")

    def _extract_sub(obj: dict) -> str:
        s = str(obj.get("subscription_url") or "").strip()
        if s and s.startswith("/") and sub_base:
            s = sub_base.rstrip("/") + s
        return s

    db_total = safe_int(user_data.get("traffic_total_bytes"), 0)
    db_rem = user_data.get("traffic_remaining_bytes")
    is_unlimited = (
        _normalize_subscription_tier(user_data) == "unlimited"
        or db_total <= 0
        or (db_rem is not None and int(db_rem) < 0)
    )
    rem_target = max(0, int(db_rem)) if (not is_unlimited and db_rem is not None) else max(0, safe_int(traffic_total_bytes, 0))
    now_ts = int(time.time())
    is_expired_ts = bool(expire_ts and int(expire_ts) > 0 and int(expire_ts) <= now_ts)
    eff_expire = int(expire_ts) if (expire_ts and int(expire_ts) > 0) else None
    note_val = f"AsanVPN:{pin}" if pin else "AsanVPN"

    if existing_item and isinstance(existing_item, dict):
        matched_uname = str(existing_item.get("username") or cand_names[0]).strip()
        matched_id = existing_item.get("id")
        used_traffic = max(0, safe_int(existing_item.get("used_traffic"), 0))
        sub_url = _extract_sub(existing_item)
        if force_disable:
            put_body = {"status": "disabled"}
        else:
            eff_limit = 0 if is_unlimited else pqs.compute_panel_target_limit(used_traffic, rem_target, False)
            eff_active = bool(user_data.get("active", True)) and (not is_expired_ts) and (is_unlimited or rem_target > 0)
            put_body = {
                "status": "active" if eff_active else "disabled",
                "data_limit": eff_limit,
                "expire": eff_expire,
                "note": note_val,
            }
        put_urls = []
        if matched_id is not None and str(matched_id).strip().isdigit():
            put_urls.append(f"{base_url}/api/users/by-id/{int(matched_id)}")
        put_urls.append(f"{base_url}/api/user/{urllib.parse.quote(matched_uname)}")

        for put_url in put_urls:
            try:
                req_put = urllib.request.Request(
                    put_url,
                    data=json.dumps(put_body).encode("utf-8"),
                    headers=headers,
                    method="PUT",
                )
                with urllib.request.urlopen(req_put, timeout=8, context=INSECURE_SSL_CTX) as res_put:
                    if res_put.status == 200:
                        updated_obj = json.loads(res_put.read().decode("utf-8"))
                        sub_url = _extract_sub(updated_obj) or sub_url
                        used_traffic = max(used_traffic, safe_int(updated_obj.get("used_traffic"), 0))
                        break
            except urllib.error.HTTPError as pe:
                if pe.code in (404, 405, 409) and put_url != put_urls[-1]:
                    continue
                err_body = ""
                try:
                    err_body = pe.read().decode("utf-8", errors="replace")[:400]
                except Exception:
                    pass
                logging.warning(f"[Rebecca] PUT user {matched_uname} error: HTTP {pe.code} {err_body}")
                break
            except Exception as pe:
                logging.warning(f"[Rebecca] PUT user {matched_uname} error: {pe}")
                break
        return (sub_url, matched_uname, used_traffic)

    if not allow_create:
        return ("", "", 0)

    service_id = resolve_rebecca_service_id(panel)
    if force_disable:
        eff_limit = 1024
        eff_active = False
    else:
        eff_limit = 0 if is_unlimited else pqs.compute_panel_target_limit(0, rem_target, False)
        eff_active = bool(user_data.get("active", True)) and (not is_expired_ts) and (is_unlimited or rem_target > 0)
    post_expire = None if (eff_expire and eff_expire <= now_ts) else eff_expire
    # Rebecca POST /api/user rejects status="disabled" with HTTP 400 ("invalid user status").
    # Always create as "active" with a safe 1 KB cap when disabled, then immediately PUT status="disabled".
    post_body = {
        "username": safe_name,
        "service_id": service_id,
        "data_limit": eff_limit if eff_active else 1024,
        "data_limit_reset_strategy": "no_reset",
        "expire": post_expire,
        "status": "active",
        "note": note_val,
    }
    try:
        req_post = urllib.request.Request(
            f"{base_url}/api/user",
            data=json.dumps(post_body).encode("utf-8"),
            headers=headers,
            method="POST",
        )
        with urllib.request.urlopen(req_post, timeout=10, context=INSECURE_SSL_CTX) as res_post:
            if res_post.status in (200, 201):
                cr_obj = json.loads(res_post.read().decode("utf-8"))
                matched_uname = str(cr_obj.get("username") or safe_name).strip()
                sub_url = _extract_sub(cr_obj)
                if not eff_active:
                    dis_payload = {"status": "disabled"}
                    if eff_limit and eff_limit != 1024:
                        dis_payload["data_limit"] = eff_limit
                    try:
                        req_dis = urllib.request.Request(
                            f"{base_url}/api/user/{urllib.parse.quote(matched_uname)}",
                            data=json.dumps(dis_payload).encode("utf-8"),
                            headers=headers,
                            method="PUT",
                        )
                        with urllib.request.urlopen(req_dis, timeout=8, context=INSECURE_SSL_CTX) as res_dis:
                            if res_dis.status == 200:
                                dis_obj = json.loads(res_dis.read().decode("utf-8"))
                                sub_url = _extract_sub(dis_obj) or sub_url
                    except urllib.error.HTTPError as de:
                        err_b = ""
                        try:
                            err_b = de.read().decode("utf-8", errors="replace")[:400]
                        except Exception:
                            pass
                        logging.warning(f"[Rebecca] PUT disable newly-created user {matched_uname} error: HTTP {de.code} {err_b}")
                    except Exception as de:
                        logging.warning(f"[Rebecca] PUT disable newly-created user {matched_uname} error: {de}")
                logging.info(f"[Rebecca] Created user {matched_uname} (service_id={service_id}, limit={eff_limit}, status={'active' if eff_active else 'disabled'})")
                return (sub_url, matched_uname, 0)
    except urllib.error.HTTPError as ce:
        err_body = ""
        try:
            err_body = ce.read().decode("utf-8", errors="replace")[:400]
        except Exception:
            pass
        if ce.code == 409:
            found = _search_user_by_username(safe_name)
            if found:
                f_id = found.get("id")
                f_uname = str(found.get("username") or safe_name).strip()
                f_used = max(0, safe_int(found.get("used_traffic"), 0))
                f_sub = _extract_sub(found)
                if f_id is not None and str(f_id).strip().isdigit():
                    upd_body = {"status": "disabled"} if force_disable else {
                        "status": "active" if eff_active else "disabled",
                        "data_limit": 0 if is_unlimited else pqs.compute_panel_target_limit(f_used, rem_target, False),
                        "expire": eff_expire,
                        "note": note_val,
                    }
                    try:
                        req_upd = urllib.request.Request(
                            f"{base_url}/api/users/by-id/{int(f_id)}",
                            data=json.dumps(upd_body).encode("utf-8"),
                            headers=headers,
                            method="PUT",
                        )
                        with urllib.request.urlopen(req_upd, timeout=8, context=INSECURE_SSL_CTX) as res_upd:
                            if res_upd.status == 200:
                                u_obj = json.loads(res_upd.read().decode("utf-8"))
                                f_sub = _extract_sub(u_obj) or f_sub
                                f_used = max(f_used, safe_int(u_obj.get("used_traffic"), 0))
                    except Exception as ue:
                        logging.warning(f"[Rebecca] PUT by-id recovery for {f_uname} ({f_id}) error: {ue}")
                logging.info(f"[Rebecca] Recovered existing user {f_uname} (id={f_id}) after POST 409")
                return (f_sub, f_uname, f_used)
        logging.warning(f"[Rebecca] POST create user {safe_name} error: HTTP {ce.code} {err_body}")
    except Exception as ce:
        logging.warning(f"[Rebecca] POST create user {safe_name} error: {ce}")
    return ("", "", 0)

def get_vip_panel_ids(panels: list) -> list:
    """Returns panel IDs explicitly enabled for VIP subscriptions in the dashboard."""
    if not isinstance(panels, list):
        return []
    return [p["id"] for p in panels if p.get("id") and p.get("vipEnabled") is True]


def get_unlimited_panel_ids(panels: list) -> list:
    """Returns panel IDs explicitly enabled for Unlimited subscriptions in the dashboard."""
    if not isinstance(panels, list):
        return []
    return [p["id"] for p in panels if p.get("id") and p.get("unlimitedEnabled") is True]


def get_normal_panel_ids(panels: list) -> list:
    """Returns panel IDs enabled for Normal subscriptions in the dashboard (defaults to True if unset)."""
    if not isinstance(panels, list):
        return []
    return [
        p["id"] for p in panels
        if p.get("id") and p.get("normalEnabled", True) is not False and p.get("autoSync") is not False
    ]


def _normalize_subscription_tier(user_data: dict) -> str:
    if not isinstance(user_data, dict):
        return "normal"
    raw = str(user_data.get("subscription_tier") or user_data.get("tier") or "").strip().lower()
    if raw in ("normal", "vip", "unlimited"):
        return raw
    # Never infer 'unlimited' tier solely from traffic_total_bytes == 0;
    # users explicitly in 'normal' with unlimited traffic MUST stay in 'normal'.
    return "normal"


def get_effective_panel_ids_for_user(user_data: dict, panels: list) -> list:
    """
    Resolves the effective upstream panel IDs for a user:
    - If `custom_panel_override` is True, strictly preserves the admin's explicitly chosen `panel_ids`
      (filtered only to panels that still exist in `panels`), even across syncs and logins.
    - Otherwise resolves by subscription_tier:
      - 'vip': panels marked `vipEnabled` in dashboard (fallback to autoSync panels if none marked yet).
      - 'unlimited': panels marked `unlimitedEnabled` in dashboard (never includes `panel_goguard_default`).
      - 'normal': panels marked `normalEnabled` (default True) and active in dashboard.
    """
    if not isinstance(panels, list):
        panels = []
    valid_ids = {p["id"] for p in panels if p.get("id")}
    tier = _normalize_subscription_tier(user_data)
    if user_data.get("custom_panel_override") is True and isinstance(user_data.get("panel_ids"), list):
        resolved = [pid for pid in dict.fromkeys(user_data["panel_ids"]) if pid in valid_ids]
        return [pid for pid in resolved if pid != "panel_goguard_default"] if tier == "unlimited" else resolved

    if tier == "vip":
        vip_ids = get_vip_panel_ids(panels)
        if vip_ids:
            return vip_ids
        return [p["id"] for p in panels if p.get("id") and p.get("autoSync") is not False]
    if tier == "unlimited":
        unl_ids = [pid for pid in get_unlimited_panel_ids(panels) if pid != "panel_goguard_default"]
        if unl_ids:
            return unl_ids
        normal_ids = [pid for pid in get_normal_panel_ids(panels) if pid != "panel_goguard_default"]
        if normal_ids:
            return normal_ids
        return [p["id"] for p in panels if p.get("id") and p.get("autoSync") is not False and p["id"] != "panel_goguard_default"]

    normal_ids = get_normal_panel_ids(panels)
    if normal_ids:
        return normal_ids
    existing_ids = user_data.get("panel_ids")
    if isinstance(existing_ids, list) and len(existing_ids) > 0:
        return [pid for pid in dict.fromkeys(existing_ids) if pid in valid_ids]
    return [p["id"] for p in panels if p.get("id") and p.get("autoSync") is not False]


def get_3xui_used_bytes_for_user(user_data: dict, primary_email: str = None) -> int:
    """Reads actual cumulative up+down bytes from /etc/x-ui/x-ui.db for a single user."""
    xui_db_path = XUI_DB_PATH
    if not os.path.exists(xui_db_path):
        return 0
    pin = str(user_data.get("pin") or "").strip()
    candidates = []
    if primary_email:
        candidates.append(primary_email.strip().lower())
    mp = (user_data.get("remote_panel_mappings") or {}).get("panel_3xui_default") or {}
    if isinstance(mp, dict) and mp.get("username"):
        mp_u = str(mp["username"]).strip().lower()
        if not pqs.is_conflicting_pin_username(mp_u, pin):
            candidates.append(mp_u)
    try:
        with sqlite3.connect(xui_db_path, timeout=5) as conn:
            cur = conn.cursor()
            cur.execute("SELECT email, up, down FROM client_traffics")
            best = 0
            for em, up, down in cur.fetchall():
                em_l = str(em or "").strip().lower()
                if not em_l:
                    continue
                if em_l in candidates or (pin and re.search(rf"(?<!\d){re.escape(pin)}(?!\d)", em_l)):
                    best = max(best, safe_int(up) + safe_int(down))
            return best
    except Exception:
        return 0


def sync_user_to_panels(user_data, target_panel_ids=None, allow_create: bool = False):
    """
    Synchronizes user across assigned panels:
    - AppleMarket / PasarGuard
    - GoGuard Core
    - 3X-UI
    Enforces identical remaining traffic and expires_at on all assigned panels,
    disables exhausted accounts (never sets 0/unlimited), creates missing accounts ONLY when `allow_create=True`
    (brand-new user creation), disables unassigned panels in-place without deleting them,
    and updates panel_usage_snapshots + cached_nodes.
    """
    if isinstance(user_data, str):
        try:
            user_data = json.loads(user_data)
        except Exception:
            return user_data
    if not isinstance(user_data, dict):
        return user_data

    pin = str(user_data.get("pin", "")).strip()
    safe_name = resolve_panel_username(user_data, "") or (f"u_{pin}" if pin else "user")

    mappings = user_data.get("remote_panel_mappings")
    if not isinstance(mappings, dict):
        mappings = {}
    disabled_maps = user_data.get("disabled_panel_mappings")
    if not isinstance(disabled_maps, dict):
        disabled_maps = {}

    panels_json = db.get("__CONFIG_PANELS__")
    panels = json.loads(panels_json) if panels_json else list(DEFAULT_INITIAL_PANELS)

    user_panel_ids = get_effective_panel_ids_for_user(user_data, panels)
    user_data["panel_ids"] = user_panel_ids

    total_bytes = int(user_data.get("traffic_total_bytes") or 0)
    rem_raw = user_data.get("traffic_remaining_bytes")
    has_explicit_rem = total_bytes > 0 and rem_raw is not None and int(rem_raw) >= 0
    explicit_rem = int(rem_raw) if has_explicit_rem else None
    if has_explicit_rem and explicit_rem == 0:
        user_data["active"] = False
        user_data["disabled_reason"] = user_data.get("disabled_reason") or "quota_exhausted"

    expire_ts = pqs.parse_epoch_seconds(user_data.get("expires_at"))
    if expire_ts and expire_ts < 1000000000:
        expire_ts = 0

    snapshots = user_data.get("panel_usage_snapshots")
    if not isinstance(snapshots, dict):
        snapshots = {}

    prev_nodes_by_pid = {}
    for old_n in (user_data.get("cached_nodes") or []):
        opid = old_n.get("panel_id")
        if opid:
            prev_nodes_by_pid.setdefault(opid, []).append(old_n)

    assigned_sub_urls = []
    max_used_traffic = 0
    all_cached_nodes = []

    panel_prio_map = {p["id"]: int(p.get("priority", 1)) for p in panels if p.get("id")}
    panel_name_map = {p["id"]: p.get("name", "") for p in panels if p.get("id")}

    user_tier = _normalize_subscription_tier(user_data)
    for p in panels:
        p_id = p.get("id")
        p_type = p.get("type")
        p_name = p.get("name")
        p_priority = panel_prio_map.get(p_id, 1)
        force_sync_goguard = (
            user_tier != "unlimited"
            and p_id == "panel_goguard_default"
            and p.get("autoSync") is not False
        )

        if p_id in user_panel_ids or force_sync_goguard:
            if target_panel_ids is not None and p_id not in target_panel_ids and p_id in mappings:
                sub_url = str(mappings[p_id].get("subUrl") or "")
                matched_u = str(mappings[p_id].get("username") or safe_name)
                used_tr = safe_int((snapshots.get(p_id) or {}).get("used"))
            else:
                sub_url = ""
                matched_u = safe_name
                used_tr = 0

                if p_type == "pasarguard":
                    sub_url, matched_u, used_tr = sync_pasarguard_user(p, user_data, safe_name, pin, total_bytes, expire_ts or None, allow_create=allow_create, force_disable=False)
                elif p_type in ("goguard", "guard", "solidlayer"):
                    sub_url, matched_u, used_tr = sync_goguard_user(p, user_data, safe_name, pin, total_bytes, expire_ts or None, allow_create=allow_create, force_disable=False)
                elif p_type == "rebecca":
                    sub_url, matched_u, used_tr = sync_rebecca_user(p, user_data, safe_name, pin, total_bytes, expire_ts or None, allow_create=allow_create, force_disable=False)
                elif p_type == "3xui":
                    xui_sub_id, xui_email = sync_3xui_sqlite(user_data, allow_create=allow_create, force_disable=False)
                    used_tr = get_3xui_used_bytes_for_user(user_data, primary_email=xui_email)
                    if xui_sub_id:
                        sub_tpl = str(p.get("subBaseUrl") or "https://85.202.207.115:2016/xx11fs28c0ea3gr5/{subId}")
                        sub_url = sub_tpl.replace("{subId}", xui_sub_id) if "{subId}" in sub_tpl else f"{sub_tpl.rstrip('/')}/{xui_sub_id}"
                        matched_u = xui_email or safe_name

                if p_id in disabled_maps:
                    del disabled_maps[p_id]

                eff_lim = (
                    pqs.compute_panel_target_limit(used_tr, explicit_rem, False)
                    if has_explicit_rem
                    else (total_bytes if total_bytes > 0 else 0)
                )
                snapshots[p_id] = {
                    "used": max(0, int(used_tr or 0)),
                    "limit": eff_lim,
                    "expire": expire_ts,
                }

            if used_tr > max_used_traffic:
                max_used_traffic = used_tr

            p_now = int(time.time())
            p_fresh_nodes = []
            fetch_err_reason = "empty_sub" if sub_url else "missing_mapping"
            if sub_url:
                assigned_sub_urls.append(sub_url)
                mappings[p_id] = {
                    "username": matched_u,
                    "subUrl": sub_url,
                    "panelType": p_type
                }
                try:
                    s_data = fetch_subscription_data(sub_url, timeout=6)
                    for r_line in s_data.get("nodes_raw", []):
                        node_obj = parse_raw_proxy_link(r_line, panel_id=p_id, panel_name=p_name, priority=p_priority)
                        if node_obj:
                            p_fresh_nodes.append(node_obj)
                    if not p_fresh_nodes:
                        fetch_err_reason = "empty_sub"
                except Exception as fe:
                    fetch_err_reason = "fetch_error"
                    logging.warning(f"Error fetching subscription nodes for {p_id}: {fe}")
            if p_type == "3xui" and not p_fresh_nodes:
                live_3xui = get_live_3xui_nodes_for_user(user_data)
                for n in live_3xui:
                    n["panel_id"] = p_id
                    n["panel_name"] = p_name
                    n["panel_priority"] = p_priority
                    p_fresh_nodes.append(n)
            kept_nodes, _is_stale = _apply_stale_node_retention(
                user_data,
                p_id,
                p_name,
                p_priority,
                p_fresh_nodes,
                fetch_err_reason,
                p_now,
            )
            if not kept_nodes and target_panel_ids is not None and p_id not in target_panel_ids and prev_nodes_by_pid.get(p_id):
                for prev_n in prev_nodes_by_pid[p_id]:
                    kept = dict(prev_n)
                    kept["panel_id"] = p_id
                    kept["panel_name"] = p_name
                    kept["panel_priority"] = p_priority
                    kept_nodes.append(kept)
            all_cached_nodes.extend(kept_nodes)
        else:
            has_disabled_acct = bool((disabled_maps.get(p_id) or {}).get("username"))
            should_disable = (p_id in mappings) or (
                not has_disabled_acct and (
                    (target_panel_ids is None and p_id not in disabled_maps)
                    or (allow_create and p_type == "rebecca" and (target_panel_ids is None or p_id in target_panel_ids))
                )
            )
            if should_disable:
                d_sub = ""
                d_uname = ""
                try:
                    if p_type == "pasarguard":
                        d_sub, d_uname, _ = sync_pasarguard_user(p, user_data, safe_name, pin, total_bytes, expire_ts or None, allow_create=False, force_disable=True)
                    elif p_type in ("goguard", "guard", "solidlayer"):
                        d_sub, d_uname, _ = sync_goguard_user(p, user_data, safe_name, pin, total_bytes, expire_ts or None, allow_create=False, force_disable=True)
                    elif p_type == "rebecca":
                        d_sub, d_uname, _ = sync_rebecca_user(p, user_data, safe_name, pin, total_bytes, expire_ts or None, allow_create=(allow_create and not has_disabled_acct), force_disable=True)
                    elif p_type == "3xui":
                        d_sub_id, d_uname = sync_3xui_sqlite(user_data, allow_create=False, force_disable=True)
                        if d_sub_id:
                            d_sub = f"https://85.202.207.115:2016/xx11fs28c0ea3gr5/{d_sub_id}"
                except Exception as dis_e:
                    logging.warning(f"[UnassignDisable] Error disabling {p_id} for {pin}: {dis_e}")
                prev_mp = mappings.get(p_id) if isinstance(mappings.get(p_id), dict) else {}
                rec_u = str(d_uname or prev_mp.get("username") or "").strip()
                rec_sub = str(d_sub or prev_mp.get("subUrl") or "").strip()
                if rec_u:
                    disabled_maps[p_id] = {
                        "username": rec_u,
                        "subUrl": rec_sub,
                        "panelType": p_type,
                        "disabled_at": int(time.time()),
                    }
                else:
                    disabled_maps[p_id] = {
                        "username": "",
                        "none_found": True,
                        "disabled_at": int(time.time()),
                    }
            if p_id in mappings:
                del mappings[p_id]
            if p_id in snapshots:
                del snapshots[p_id]

    if total_bytes > 0:
        calc_rem = explicit_rem if has_explicit_rem else max(0, total_bytes - max_used_traffic)
        user_data["traffic_remaining_bytes"] = calc_rem
        if calc_rem == 0:
            user_data["active"] = False
            user_data["disabled_reason"] = user_data.get("disabled_reason") or "quota_exhausted"
    else:
        user_data["traffic_remaining_bytes"] = -1

    user_data["panel_usage_snapshots"] = snapshots
    user_data["upstream_sub_urls"] = assigned_sub_urls
    user_data["upstream_sub_url"] = "\n".join(assigned_sub_urls)
    user_data["remote_panel_mappings"] = mappings
    user_data["disabled_panel_mappings"] = disabled_maps
    all_cached_nodes.sort(key=lambda n: int(n.get("panel_priority", 99)))
    user_data["cached_nodes"] = all_cached_nodes

    return user_data

def delete_user_from_panels(pin: str, user_data: dict = None):
    """Deletes ALL matching shadow/mapped accounts for `pin` from PasarGuard, GoGuard (all pages), and 3X-UI."""
    panels_json = db.get("__CONFIG_PANELS__")
    panels = json.loads(panels_json) if panels_json else list(DEFAULT_INITIAL_PANELS)
    mappings = user_data.get("remote_panel_mappings", {}) if user_data else {}
    disabled_mappings = user_data.get("disabled_panel_mappings", {}) if user_data else {}
    pin_suffix = pin[-6:] if len(pin) >= 6 else pin
    pin_re = re.compile(rf"(?<!\d){re.escape(pin)}(?!\d)")

    def _matches_pin_account(uname_s: str, note_s: str, mapped_u: str = "") -> bool:
        u = str(uname_s or "").strip()
        ul = u.lower()
        nl = str(note_s or "").strip().lower()
        if mapped_u and ul == mapped_u.lower() and not pqs.is_conflicting_pin_username(u, pin):
            return True
        if pin and (f"asanvpn:{pin.lower()}" in nl or pin_re.search(nl) or pin_re.search(ul)):
            return not pqs.is_conflicting_pin_username(u, pin)
        if pin_suffix and len(pin_suffix) == 6 and ul.endswith(f"_{pin_suffix}"):
            return not pqs.is_conflicting_pin_username(u, pin)
        return ul == f"user_{pin}".lower()

    for p in panels:
        p_id = p.get("id")
        p_type = p.get("type")
        mapped_u = ""
        for m_src in (mappings, disabled_mappings):
            if isinstance(m_src, dict) and isinstance(m_src.get(p_id), dict):
                cand_mu = str(m_src[p_id].get("username") or "").strip()
                if cand_mu:
                    mapped_u = cand_mu
                    break

        if p_type == "pasarguard":
            try:
                p_url = (p.get("url") or "").rstrip("/")
                pg_headers = get_pasarguard_auth_headers(p)
                if pg_headers:
                    del_targets = set()
                    if mapped_u and not pqs.is_conflicting_pin_username(mapped_u, pin):
                        del_targets.add(mapped_u)
                    del_targets.add(f"user_{pin}")
                    for ru in fetch_pasarguard_remote_users(p):
                        ru_name = str(ru.get("username") or "").strip()
                        if ru_name and _matches_pin_account(ru_name, ru.get("note") or "", mapped_u):
                            del_targets.add(ru_name)
                    for uname in del_targets:
                        try:
                            del_req = urllib.request.Request(f"{p_url}/api/user/{urllib.parse.quote(uname)}", headers=pg_headers, method="DELETE")
                            with urllib.request.urlopen(del_req, timeout=6, context=INSECURE_SSL_CTX) as _:
                                logging.info(f"[{p.get('name')}] Deleted remote user {uname}")
                        except Exception:
                            pass
            except Exception as e:
                logging.warning(f"Error deleting user from PasarGuard {p.get('name')}: {e}")
        elif is_guard_protocol_type(p_type):
            try:
                g_url, g_headers, _, _ = get_guard_panel_connection(panel=p)
                raw_items = fetch_goguard_raw_items(g_url, auth_headers=g_headers)
                existing_gg_names = {
                    str(it.get("username") or "").strip().lower(): str(it.get("username") or "").strip()
                    for it in raw_items if it.get("username")
                }
                del_targets = set()
                if mapped_u and mapped_u.lower() in existing_gg_names and not pqs.is_conflicting_pin_username(mapped_u, pin):
                    del_targets.add(existing_gg_names[mapped_u.lower()])
                if f"user_{pin}".lower() in existing_gg_names:
                    del_targets.add(existing_gg_names[f"user_{pin}".lower()])
                for it in raw_items:
                    it_u = str(it.get("username") or "").strip()
                    if it_u and _matches_pin_account(it_u, it.get("note") or "", mapped_u):
                        del_targets.add(it_u)
                if del_targets:
                    for del_chunk in _chunk_list(sorted(del_targets), 10):
                        del_payload = json.dumps({"usernames": del_chunk}).encode("utf-8")
                        req_del = urllib.request.Request(
                            f"{g_url}/api/subscriptions",
                            data=del_payload,
                            headers=g_headers,
                            method="DELETE",
                        )
                        with urllib.request.urlopen(req_del, timeout=8, context=INSECURE_SSL_CTX) as _:
                            logging.info(f"[{p.get('name')}] Deleted subscriptions for PIN {pin}: {del_chunk}")
            except Exception as ge:
                logging.warning(f"Error deleting user from {p.get('name')}: {ge}")
        elif p_type == "rebecca":
            try:
                rb_url = normalize_panel_url(p.get("url") or "")
                rb_headers = get_rebecca_auth_headers(p)
                if rb_url and rb_headers:
                    del_targets = set()
                    if mapped_u and not pqs.is_conflicting_pin_username(mapped_u, pin):
                        del_targets.add(mapped_u)
                    del_targets.add(f"user_{pin}")
                    for ru in fetch_rebecca_remote_users(p):
                        ru_name = str(ru.get("username") or "").strip()
                        if ru_name and _matches_pin_account(ru_name, ru.get("note") or "", mapped_u):
                            del_targets.add(ru_name)
                    for uname in del_targets:
                        try:
                            req_del = urllib.request.Request(
                                f"{rb_url}/api/user/{urllib.parse.quote(uname)}",
                                headers=rb_headers,
                                method="DELETE",
                            )
                            with urllib.request.urlopen(req_del, timeout=8, context=INSECURE_SSL_CTX):
                                logging.info(f"[{p.get('name')}] Deleted Rebecca user {uname}")
                        except urllib.error.HTTPError as he:
                            if he.code != 404:
                                logging.warning(f"[Rebecca] Delete {uname} HTTP {he.code}")
                        except Exception:
                            pass
            except Exception as re_e:
                logging.warning(f"Error deleting user from Rebecca {p.get('name')}: {re_e}")

    try:
        xui_db_path = XUI_DB_PATH
        if os.path.exists(xui_db_path):
            xui_deleted = False
            with sqlite3.connect(xui_db_path, timeout=5) as conn:
                cur = conn.cursor()
                pin_suffix = pin[-6:] if len(pin) >= 6 else pin
                # Strict identification: only match emails that unambiguously belong to THIS PIN
                candidate_del_emails = [f"user_{pin}", f"tg_{pin}"]
                for m_src in (mappings, disabled_mappings):
                    if isinstance(m_src, dict) and "panel_3xui_default" in m_src and isinstance(m_src["panel_3xui_default"], dict):
                        m_uname = str(m_src["panel_3xui_default"].get("username", "")).strip()
                        if m_uname and (not re.search(r'_(\d{6})$', m_uname) or m_uname.endswith(f"_{pin_suffix}")):
                            candidate_del_emails.append(m_uname)

                del_ids = set()
                del_emails = set()
                for c_email in candidate_del_emails:
                    cur.execute("SELECT id, email FROM clients WHERE email = ?", (c_email,))
                    for d_id, em in cur.fetchall():
                        del_ids.add(d_id)
                        del_emails.add(em)

                # Also search by pin suffix if unique and matches _pin_suffix
                if len(pin_suffix) == 6:
                    cur.execute("SELECT id, email FROM clients WHERE email LIKE ?", (f"%_{pin_suffix}",))
                    for d_id, em in cur.fetchall():
                        if em.endswith(f"_{pin_suffix}"):
                            del_ids.add(d_id)
                            del_emails.add(em)

                for d_id in del_ids:
                    cur.execute("DELETE FROM client_inbounds WHERE client_id = ?", (d_id,))
                    cur.execute("DELETE FROM clients WHERE id = ?", (d_id,))
                for em in del_emails:
                    cur.execute("DELETE FROM client_traffics WHERE email = ?", (em,))

                cur.execute("SELECT id, settings FROM inbounds")
                for inb_id, raw_s in cur.fetchall():
                    if not raw_s: continue
                    s = json.loads(raw_s)
                    clients = s.get("clients", [])
                    new_clients = [c for c in clients if c.get("email") not in del_emails and not (len(pin_suffix) == 6 and c.get("email", "").endswith(f"_{pin_suffix}"))]
                    if len(new_clients) != len(clients):
                        s["clients"] = new_clients
                        cur.execute("UPDATE inbounds SET settings = ? WHERE id = ?", (json.dumps(s, ensure_ascii=False), inb_id))
                        xui_deleted = True
                conn.commit()
                logging.info(f"[3X-UI] Deleted user clients for PIN {pin}: {del_emails}")
            if xui_deleted:
                _schedule_xui_reload()
    except Exception as e:
        logging.warning(f"Error deleting user from 3X-UI: {e}")

# ==========================================
# DATABASE (SQLite with WAL Mode)
# ==========================================
class Database:
    def __init__(self, db_path=DB_PATH):
        os.makedirs(os.path.dirname(db_path), exist_ok=True)
        self.db_path = db_path
        self._lock = threading.Lock()
        self.conn = sqlite3.connect(db_path, timeout=15.0, check_same_thread=False)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA journal_mode=WAL;")
        self.conn.execute("PRAGMA synchronous=NORMAL;")
        self.conn.execute("PRAGMA busy_timeout=15000;")
        self.create_tables()

    def create_tables(self):
        with self._lock, self.conn:
            self.conn.execute("""
                CREATE TABLE IF NOT EXISTS kv_store (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL,
                    updated_at INTEGER
                )
            """)

    def get(self, key):
        with self._lock:
            cur = self.conn.cursor()
            cur.execute("SELECT value FROM kv_store WHERE key = ?", (key,))
            row = cur.fetchone()
            return row[0] if row else None

    def put(self, key, value, sync_3xui: bool = False):
        with self._lock, self.conn:
            self.conn.execute("""
                INSERT INTO kv_store (key, value, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at
            """, (key, value, int(time.time())))
        # Only run synchronous local 3X-UI sync when explicitly requested (quota/expiry/active/panel edits),
        # never on hot-path connect/session/device_last_seen updates.
        if sync_3xui and isinstance(key, str) and (len(key) == 8 or len(key) == 10) and key.isdigit():
            try:
                sync_3xui_sqlite(value)
            except Exception as e:
                logging.warning(f"[3X-UI] Explicit sync failed for {key}: {e}")

    def delete(self, key):
        with self._lock, self.conn:
            self.conn.execute("DELETE FROM kv_store WHERE key = ?", (key,))

    def get_all_users(self):
        with self._lock:
            cur = self.conn.cursor()
            cur.execute("SELECT key, value FROM kv_store")
            rows = cur.fetchall()
        users = []
        for key, val in rows:
            if key.startswith("__") or key == "apk_meta":
                continue
            try:
                data = json.loads(val)
                if isinstance(data, str):
                    data = json.loads(data)
                if isinstance(data, dict):
                    # Explicit ultra-compact user summary without node cache arrays or multiline upstream URLs
                    users.append({
                        "pin": str(data.get("pin") or key),
                        "name": str(data.get("name") or ""),
                        "active": bool(data.get("active", True)),
                        "created_at": data.get("created_at"),
                        "expires_at": data.get("expires_at"),
                        "traffic_total_bytes": data.get("traffic_total_bytes", 0) or 0,
                        "traffic_remaining_bytes": data.get("traffic_remaining_bytes") if data.get("traffic_remaining_bytes") is not None else (-1 if not data.get("traffic_total_bytes") else data.get("traffic_total_bytes")),
                        "panel_ids": data.get("panel_ids") or ([] if not data.get("panel_id") else [data.get("panel_id")]),
                        "panel_type": data.get("panel_type") or "multi",
                        "max_devices": data.get("max_devices", 1),
                        "devices": data.get("devices") or ([] if not data.get("device_id") else [data.get("device_id")]),
                        "device_id": data.get("device_id"),
                        "bound_at": data.get("bound_at"),
                        "comment": data.get("comment") or "",
                        "telegram_id": data.get("telegram_id"),
                        "subscription_tier": str(data.get("subscription_tier") or "normal").lower(),
                        "custom_panel_override": bool(data.get("custom_panel_override", False))
                    })
            except Exception:
                pass
        return users

    def get_all_full_users(self):
        """Returns complete raw user records with all upstream URLs and settings for background sync."""
        with self._lock:
            cur = self.conn.cursor()
            cur.execute("SELECT key, value FROM kv_store")
            rows = cur.fetchall()
        users = []
        for key, val in rows:
            if key.startswith("__") or key == "apk_meta":
                continue
            try:
                data = json.loads(val)
                if isinstance(data, str):
                    data = json.loads(data)
                if isinstance(data, dict):
                    data["pin"] = str(data.get("pin") or key)
                    users.append(data)
            except Exception:
                pass
        return users

    def get_all_kv(self):
        with self._lock:
            cur = self.conn.cursor()
            cur.execute("SELECT key, value FROM kv_store")
            rows = cur.fetchall()
        res = {}
        for key, val in rows:
            try:
                res[key] = json.loads(val)
            except Exception:
                res[key] = val
        return res

    def dump_to_backup_file(self):
        """Atomically dumps the entire database key-value store to BACKUP_PATH (data.json), omitting ephemeral cached_nodes."""
        try:
            all_kv = self.get_all_kv()
            compact_kv = {}
            for k, v in all_kv.items():
                if isinstance(k, str) and k.isdigit() and len(k) in (8, 10):
                    try:
                        parsed_u = json.loads(v) if isinstance(v, str) else v
                        if isinstance(parsed_u, dict) and ("cached_nodes" in parsed_u or "panel_nodes_cache" in parsed_u):
                            parsed_u = {uk: uv for uk, uv in parsed_u.items() if uk not in ("cached_nodes", "panel_nodes_cache")}
                            compact_kv[k] = json.dumps(parsed_u, ensure_ascii=False)
                            continue
                    except Exception:
                        pass
                compact_kv[k] = v
            tmp_path = BACKUP_PATH + ".tmp"
            with open(tmp_path, "w", encoding="utf-8") as f:
                json.dump(compact_kv, f, ensure_ascii=False, indent=2)
            os.replace(tmp_path, BACKUP_PATH)
        except Exception as e:
            logging.error(f"[Database] Failed to dump backup to {BACKUP_PATH}: {e}")

    def import_from_dict(self, data_dict):
        with self._lock, self.conn:
            for k, v in data_dict.items():
                val_str = json.dumps(v, ensure_ascii=False) if isinstance(v, (dict, list)) else str(v)
                self.conn.execute("""
                    INSERT INTO kv_store (key, value, updated_at)
                    VALUES (?, ?, ?)
                    ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at
                """, (k, val_str, int(time.time())))
        self.dump_to_backup_file()

db = Database()

# Seed database from backup if empty
if not db.get("__ADMIN_CUSTOM_PASSWORD__") and os.path.exists(BACKUP_PATH):
    try:
        with open(BACKUP_PATH, "r", encoding="utf-8") as f:
            backup_data = json.load(f)
            db.import_from_dict(backup_data)
            logging.info(f"Successfully seeded database from {BACKUP_PATH} ({len(backup_data)} keys)")
    except Exception as e:
        logging.error(f"Error seeding database: {e}")

if not db.get("__ADMIN_CUSTOM_PASSWORD__"):
    db.put("__ADMIN_CUSTOM_PASSWORD__", ADMIN_PASSWORD)

# Ensure panels configuration is seeded
if not db.get("__CONFIG_PANELS__"):
    db.put("__CONFIG_PANELS__", json.dumps(DEFAULT_INITIAL_PANELS, ensure_ascii=False))

# ==========================================
# BACKGROUND TRAFFIC & NODE SYNC ENGINE
# ==========================================
SYNC_CYCLE_LOCK = threading.RLock()


def fetch_all_panel_user_maps(panels: list) -> tuple:
    """
    Fetches normalized `{lower_username: stat_dict}` per configured panel once per sync cycle.
    Returns `(panel_maps, panel_fetch_ok, goguard_remote_services, goguard_sub_map)`.
    """
    panel_maps = {}
    panel_fetch_ok = {}
    goguard_remote_services = {}
    goguard_sub_map = {}

    for p in panels:
        pid = p.get("id")
        ptype = str(p.get("type") or "").lower()
        if not pid:
            continue

        if ptype == "3xui":
            x_map = {}
            xui_db_path = "/etc/x-ui/x-ui.db"
            if not os.path.exists(xui_db_path):
                panel_maps[pid] = {}
                panel_fetch_ok[pid] = False
                continue
            try:
                with sqlite3.connect(xui_db_path, timeout=5) as conn:
                    cur = conn.cursor()
                    cur.execute("SELECT email, up, down, total, expiry_time, enable FROM client_traffics")
                    for email, up, down, total, expiry_time, enable in cur.fetchall():
                        em = str(email or "").strip()
                        if not em:
                            continue
                        em_l = em.lower()
                        x_map[em_l] = {
                            "exists": True,
                            "username": em,
                            "used": safe_int(up) + safe_int(down),
                            "limit": max(0, safe_int(total)),
                            "expire": pqs.parse_epoch_seconds(expiry_time),
                            "enabled": bool(enable),
                            "note": "",
                            "sub_url": "",
                        }
                    cur.execute("SELECT email, sub_id FROM clients")
                    for email, sub_id in cur.fetchall():
                        em_l = str(email or "").strip().lower()
                        if em_l in x_map and sub_id:
                            x_map[em_l]["sub_url"] = f"https://85.202.207.115:2016/xx11fs28c0ea3gr5/{sub_id}"
                panel_maps[pid] = x_map
                panel_fetch_ok[pid] = True
            except Exception as xe:
                logging.warning(f"[BackgroundSync] Failed reading 3X-UI panel map: {xe}")
                panel_maps[pid] = {}
                panel_fetch_ok[pid] = False

        elif ptype == "pasarguard":
            try:
                pg_map = {}
                p_url = (p.get("url") or "").rstrip("/")
                sub_base = (p.get("subBaseUrl") or p_url).rstrip("/")
                auth_headers = get_pasarguard_auth_headers(p)
                if not auth_headers or not p_url:
                    panel_maps[pid] = {}
                    panel_fetch_ok[pid] = False
                    continue
                offset = 0
                while offset < 1000:
                    req_pg = urllib.request.Request(f"{p_url}/api/users?offset={offset}&limit=100", headers=auth_headers)
                    with urllib.request.urlopen(req_pg, timeout=8, context=INSECURE_SSL_CTX) as res_pg:
                        if res_pg.status != 200:
                            raise RuntimeError(f"HTTP {res_pg.status}")
                        users_l = json.loads(res_pg.read().decode("utf-8")).get("users", [])
                        if not users_l:
                            break
                        for it in users_l:
                            uname = str(it.get("username") or "").strip()
                            if not uname:
                                continue
                            s_url = str(it.get("subscription_url") or "")
                            if s_url and s_url.startswith("/"):
                                s_url = sub_base + s_url
                            st_str = str(it.get("status") or "active").lower()
                            pg_map[uname.lower()] = {
                                "exists": True,
                                "username": uname,
                                "used": safe_int(it.get("used_traffic")),
                                "limit": max(0, safe_int(it.get("data_limit"))),
                                "expire": pqs.parse_epoch_seconds(it.get("expire")),
                                "enabled": st_str == "active",
                                "note": str(it.get("note") or ""),
                                "sub_url": s_url,
                                "group_ids": list(it.get("group_ids") or []),
                            }
                        if len(users_l) < 100:
                            break
                        offset += 100
                panel_maps[pid] = pg_map
                panel_fetch_ok[pid] = True
            except Exception as pge:
                logging.warning(f"[BackgroundSync] Failed reading PasarGuard panel {pid}: {pge}")
                panel_maps[pid] = {}
                panel_fetch_ok[pid] = False

        elif is_guard_protocol_type(ptype):
            try:
                gg_map = {}
                g_url, g_headers, g_sub_base, _ = get_guard_panel_connection(panel=p)
                for it in fetch_goguard_raw_items(g_url, raise_on_error=True, auth_headers=g_headers):
                    uname = str(it.get("username") or "").strip()
                    if not uname:
                        continue
                    uname_l = uname.lower()
                    s_link = str(it.get("subscription_link") or "")
                    if s_link and s_link.startswith("/") and g_sub_base:
                        s_link = g_sub_base + s_link
                    elif not s_link and it.get("access_key") and g_sub_base:
                        s_link = f"{g_sub_base}/access/{it['access_key']}"
                    if s_link:
                        goguard_sub_map[uname_l] = s_link
                    svc_list = normalize_goguard_service_ids(
                        it.get("services"),
                        default_ids=([4] if ptype == "solidlayer" else [1]),
                    )
                    goguard_remote_services[(pid, uname_l)] = svc_list
                    if pid == "panel_goguard_default":
                        goguard_remote_services[uname_l] = svc_list
                    gg_map[uname_l] = {
                        "exists": True,
                        "username": uname,
                        "used": safe_int(it.get("total_usage")),
                        "limit": max(0, safe_int(it.get("limit_usage"))),
                        "expire": pqs.parse_epoch_seconds(it.get("limit_expire")),
                        "enabled": pqs.parse_goguard_enabled(it),
                        "note": str(it.get("note") or ""),
                        "sub_url": s_link,
                    }
                panel_maps[pid] = gg_map
                panel_fetch_ok[pid] = True
            except Exception as gge:
                logging.warning(f"[BackgroundSync] Failed reading Guard/SolidLayer panel {pid}: {gge}")
                panel_maps[pid] = {}
                panel_fetch_ok[pid] = False

        elif ptype == "rebecca":
            try:
                rb_map = {}
                for it in fetch_rebecca_remote_users(p, raise_on_error=True):
                    uname = str(it.get("username") or "").strip()
                    if not uname:
                        continue
                    rb_map[uname.lower()] = {
                        "exists": True,
                        "username": uname,
                        "used": safe_int(it.get("used_traffic")),
                        "limit": max(0, safe_int(it.get("data_limit"))),
                        "expire": pqs.parse_epoch_seconds(it.get("expire")),
                        "enabled": bool(it.get("enabled", True)),
                        "note": str(it.get("note") or ""),
                        "sub_url": str(it.get("subUrl") or ""),
                    }
                panel_maps[pid] = rb_map
                panel_fetch_ok[pid] = True
            except Exception as rbe:
                logging.warning(f"[BackgroundSync] Failed reading Rebecca panel {pid}: {rbe}")
                panel_maps[pid] = {}
                panel_fetch_ok[pid] = False

    return panel_maps, panel_fetch_ok, goguard_remote_services, goguard_sub_map


def run_traffic_sync_cycle(force_min_baseline: bool = False):
    """
    Reconciles traffic consumption, remaining quota, expiration date, account active status,
    missing panel accounts, and cached nodes across all assigned panels every 10 minutes.
    """
    with SYNC_CYCLE_LOCK:
        try:
            users = db.get_all_full_users()
            valid_users = [
                u for u in users
                if str(u.get("pin", "")).strip().isdigit() and len(str(u.get("pin", "")).strip()) in (8, 10)
            ]
            if not valid_users:
                return

            panels_raw = db.get("__CONFIG_PANELS__")
            try:
                current_panels = json.loads(panels_raw) if panels_raw else DEFAULT_INITIAL_PANELS
            except Exception:
                current_panels = DEFAULT_INITIAL_PANELS

            panel_maps, panel_fetch_ok, goguard_remote_services, _ = fetch_all_panel_user_maps(current_panels)

            goguard_target_by_pid = {
                p["id"]: (
                    resolve_guard_panel_service_ids(p),
                    str(p.get("type") or "goguard").strip().lower(),
                )
                for p in current_panels
                if p.get("id") and is_guard_protocol_type(p.get("type"))
            }

            for u in valid_users:
                pin = str(u.get("pin") or "").strip()
                pre_edit_ts = u.get("updated_at")
                target_tier_pids = get_effective_panel_ids_for_user(u, current_panels)
                u_maps = u.get("remote_panel_mappings")
                if not isinstance(u_maps, dict):
                    u_maps = {}

                # Check if Guard/SolidLayer services drifted on any assigned panel
                goguard_service_drift = False
                for gg_pid, (gg_target, gg_type) in goguard_target_by_pid.items():
                    if gg_pid in target_tier_pids and gg_pid in u_maps:
                        remote_uname = str(u_maps[gg_pid].get("username") or "").lower()
                        rem_svc = goguard_remote_services.get((gg_pid, remote_uname)) or (
                            goguard_remote_services.get(remote_uname) if gg_pid == "panel_goguard_default" else None
                        )
                        if remote_uname and rem_svc is not None:
                            u_override = u.get("solidlayer_services") if gg_type == "solidlayer" else u.get("goguard_services")
                            desired_svc = normalize_goguard_service_ids(
                                u_override or gg_target,
                                default_ids=([4] if gg_type == "solidlayer" else [1]),
                            )
                            if rem_svc != desired_svc:
                                goguard_service_drift = True
                                break

                # Only reconcile panels whose upstream snapshot fetched cleanly in this cycle
                safe_eval_pids = [pid for pid in target_tier_pids if panel_fetch_ok.get(pid, False)]
                live_stats = {}
                for pid in safe_eval_pids:
                    st = pqs.match_user_in_panel_map(u, pid, panel_maps.get(pid, {}))
                    if st:
                        live_stats[pid] = st
                        if st.get("sub_url") and pid not in u_maps:
                            u_maps[pid] = {
                                "username": st.get("username") or "",
                                "subUrl": st["sub_url"],
                                "panelType": next((p.get("type") for p in current_panels if p.get("id") == pid), ""),
                            }

                changed = False
                if set(u.get("panel_ids") or []) != set(target_tier_pids):
                    u["panel_ids"] = target_tier_pids
                    changed = True

                extra_panel_mapping = any(pid not in target_tier_pids for pid in list(u_maps.keys()))

                if safe_eval_pids:
                    plan = pqs.reconcile_user_quota_state(
                        u,
                        safe_eval_pids,
                        live_stats,
                        force_min_baseline=force_min_baseline,
                    )
                    if plan["db_changed"] or not u.get("panel_usage_snapshots") or force_min_baseline:
                        u["traffic_total_bytes"] = plan["target_total"]
                        u["traffic_remaining_bytes"] = plan["target_remaining"]
                        u["expires_at"] = plan["target_expire"]
                        u["active"] = plan["target_active"]
                        changed = True

                    pg_missing_groups_pids = {
                        pid for pid in safe_eval_pids
                        if next((p.get("type") for p in current_panels if p.get("id") == pid), "") == "pasarguard"
                        and pid in live_stats
                        and not live_stats[pid].get("group_ids")
                    }
                    dirty_pids = [
                        pid for pid, act in plan["panel_actions"].items()
                        if act["needs_update"]
                        or (pid in goguard_target_by_pid and goguard_service_drift)
                        or (pid in pg_missing_groups_pids)
                    ]
                    cur_snaps = dict(u.get("panel_usage_snapshots") or {})
                    cur_snaps.update(plan["new_snapshots"])
                    u["panel_usage_snapshots"] = cur_snaps
                    if dirty_pids or extra_panel_mapping or force_min_baseline:
                        try:
                            push_pids = list(dict.fromkeys(dirty_pids)) if (not extra_panel_mapping and not force_min_baseline) else None
                            u = sync_user_to_panels(u, target_panel_ids=push_pids)
                            changed = True
                        except Exception as sync_err:
                            logging.warning(f"[BackgroundSync] Failed panel reconciliation for {pin}: {sync_err}")
                    elif plan["new_snapshots"] and plan["new_snapshots"] != u.get("panel_usage_snapshots"):
                        # Update baseline snapshots only when they actually changed
                        changed = True

                # Refresh cached_nodes from assigned subscription URLs for active users
                if u.get("active", True):
                    sub_urls = list(u.get("upstream_sub_urls") or [])
                    if not sub_urls and u.get("upstream_sub_url"):
                        sub_urls = [s.strip() for s in u["upstream_sub_url"].splitlines() if s.strip()]

                    sub_by_priority = {}
                    seen_urls = set()
                    filtered_sub_urls = []
                    urls_pruned = False
                    for s_url in sub_urls:
                        if not s_url or not s_url.startswith("http") or s_url in seen_urls:
                            continue
                        seen_urls.add(s_url)
                        p_id, p_name, p_priority = resolve_panel_for_sub_url(s_url, current_panels)
                        if p_id != "custom_panel" and target_tier_pids and p_id not in target_tier_pids:
                            urls_pruned = True
                            continue
                        filtered_sub_urls.append(s_url)
                        sub_by_priority.setdefault(p_priority, []).append((s_url, p_id, p_name))

                    if urls_pruned:
                        u["upstream_sub_urls"] = filtered_sub_urls
                        u["upstream_sub_url"] = "\n".join(filtered_sub_urls)
                        changed = True

                    tier_nodes_map = {}
                    zero_node_pids = set()
                    fresh_by_pid = {}
                    panel_meta_by_pid = {}
                    fetch_err_by_pid = {}
                    cycle_now = int(time.time())
                    for p_priority in sorted(sub_by_priority.keys()):
                        tier_nodes_map[p_priority] = []
                        for s_url, p_id, p_name in sub_by_priority[p_priority]:
                            panel_meta_by_pid[p_id] = (p_name, p_priority)
                            try:
                                sub_data = fetch_subscription_data(s_url, timeout=7)
                                raw_lines = sub_data.get("nodes_raw") or []
                            except Exception as sub_fe:
                                raw_lines = []
                                fetch_err_by_pid[p_id] = "fetch_error"
                                logging.warning(f"[BackgroundSync] Sub fetch error for {pin}/{p_id}: {sub_fe}")
                            panel_node_cnt = 0
                            for r_line in raw_lines:
                                node_obj = parse_raw_proxy_link(r_line, panel_id=p_id, panel_name=p_name, priority=p_priority)
                                if not node_obj:
                                    continue
                                if panel_node_cnt < 150:
                                    fresh_by_pid.setdefault(p_id, []).append(node_obj)
                                    panel_node_cnt += 1
                            if panel_node_cnt == 0 and p_id != "custom_panel":
                                zero_node_pids.add(p_id)
                                fetch_err_by_pid.setdefault(p_id, "empty_sub")

                    if zero_node_pids:
                        try:
                            logging.warning(f"[BackgroundSync] User {pin} active but got 0 nodes from {sorted(zero_node_pids)}; triggering self-heal sync.")
                            u = sync_user_to_panels(u, target_panel_ids=list(zero_node_pids))
                            changed = True
                            sub_urls_healed = list(u.get("upstream_sub_urls") or [])
                            for p_priority in list(sub_by_priority.keys()):
                                for idx_s, (s_url, p_id, p_name) in enumerate(sub_by_priority[p_priority]):
                                    if p_id in zero_node_pids:
                                        healed_sub = ((u.get("remote_panel_mappings") or {}).get(p_id) or {}).get("subUrl") or s_url
                                        if healed_sub in sub_urls_healed or healed_sub == s_url:
                                            try:
                                                sub_data2 = fetch_subscription_data(healed_sub, timeout=7)
                                                for r_line in (sub_data2.get("nodes_raw") or [])[:150]:
                                                    node_obj = parse_raw_proxy_link(r_line, panel_id=p_id, panel_name=p_name, priority=p_priority)
                                                    if node_obj:
                                                        fresh_by_pid.setdefault(p_id, []).append(node_obj)
                                            except Exception:
                                                fetch_err_by_pid[p_id] = "fetch_error"
                        except Exception as heal_err:
                            logging.warning(f"[BackgroundSync] Self-heal for empty sub nodes failed ({pin}): {heal_err}")

                    for p_id, (p_name, p_priority) in panel_meta_by_pid.items():
                        kept_nodes, _is_stale = _apply_stale_node_retention(
                            u,
                            p_id,
                            p_name,
                            p_priority,
                            fresh_by_pid.get(p_id, []),
                            fetch_err_by_pid.get(p_id, "empty_sub"),
                            cycle_now,
                        )
                        tier_nodes_map.setdefault(p_priority, []).extend(kept_nodes)
                        changed = True

                    combined_nodes = []
                    for p_priority in sorted(tier_nodes_map.keys()):
                        combined_nodes.extend(tier_nodes_map[p_priority])

                    if combined_nodes and u.get("cached_nodes") != combined_nodes:
                        u["cached_nodes"] = combined_nodes
                        changed = True

                if changed:
                    fresh_raw = db.get(pin)
                    # Never resurrect a user deleted while this background cycle was running
                    if not fresh_raw:
                        logging.info(f"[BackgroundSync] Skipping write for deleted user {pin}")
                        continue
                    fresh_u = json.loads(fresh_raw)
                    if fresh_u.get("updated_at") == pre_edit_ts:
                        db.put(pin, json.dumps(u, ensure_ascii=False), sync_3xui=bool(dirty_pids or extra_panel_mapping or force_min_baseline))

            db.dump_to_backup_file()
            try:
                audit_and_heal_panel_coverage(panels=current_panels, attempt_heal=True, trigger_alert=True)
            except Exception as audit_e:
                logging.warning(f"[PanelAudit] Cycle audit error: {audit_e}")
            try:
                probe_goguard_gemini_ports(force=False)
            except Exception as gg_probe_e:
                logging.warning(f"[GuardGeminiProbe] Cycle probe error: {gg_probe_e}")
            logging.info(f"[BackgroundSync] Completed 10m reconciliation for {len(valid_users)} users.")
        except Exception as e:
            logging.error(f"[BackgroundSync] Error in sync cycle: {e}")


# ==========================================
# GOGUARD GEMINI CAPABILITY & SPEED PROBER
# ==========================================
GUARD_GEMINI_CACHE_KEY = "__CONFIG_GUARD_GEMINI_PORTS__"
GUARD_GEMINI_PROBE_INTERVAL_SEC = 1800
XRAY_BIN_PATH = "/usr/local/x-ui/bin/xray-linux-amd64"
_GUARD_GEMINI_PROBE_LOCK = threading.Lock()


def _is_guard_node_gemini_restricted(node: dict) -> bool:
    rem = str(node.get("remark") or "").lower()
    restricted_tokens = (
        "albania", "🇦🇱", " al ", "al •", "iran", "🇮🇷", "russia", "🇷🇺",
        "china", "🇨🇳", "hong kong", "🇭🇰", "belarus", "🇧🇾", "turkey", "🇹🇷",
        "armenia", "🇦🇲", "azerbaijan", "🇦🇿", "kazakhstan", "🇰🇿", "uzbekistan", "🇺🇿",
    )
    return any(tok in rem for tok in restricted_tokens)


def _guard_country_preference_score(node: dict) -> int:
    rem = str(node.get("remark") or "").lower()
    prefs = [
        ("🇩🇪", " de "), ("🇨🇭", " ch "), ("🇬🇧", " gb "), ("🇳🇱", " nl "),
        ("🇫🇷", " fr "), ("🇺🇸", " us "), ("🇨🇦", " ca "), ("🇫🇮", " fi "),
        ("🇸🇪", " se "), ("🇯🇵", " jp "),
    ]
    for idx, tokens in enumerate(prefs):
        if any(t in rem or rem.startswith(t.strip()) for t in tokens):
            return idx
    return 50


def _find_goguard_probe_nodes() -> list:
    candidates_by_key = {}
    users = db.get_all_full_users()
    users.sort(key=lambda u: (0 if str(u.get("pin")) in ("22858950", "Arman4237340") else 1))
    for u in users:
        if u.get("active") is False:
            continue
        for n in (u.get("cached_nodes") or []):
            if n.get("panel_id") != "panel_goguard_default":
                continue
            srv = str(n.get("server") or "").strip()
            port = safe_int(n.get("port"))
            uid = str(n.get("uuid") or "").strip()
            if not srv or port <= 0 or not uid:
                continue
            k = (srv, port)
            if k not in candidates_by_key:
                candidates_by_key[k] = dict(n)
        if candidates_by_key:
            break
    return list(candidates_by_key.values())


def _probe_single_guard_node_for_gemini(node: dict, xray_bin: str = XRAY_BIN_PATH) -> dict:
    import socket as _sock
    import tempfile as _tf

    port = safe_int(node.get("port"))
    srv = str(node.get("server") or "").strip()
    uid = str(node.get("uuid") or "").strip()
    enc = str(node.get("encryption") or "none").strip()
    path = str(node.get("path") or "/assets").strip()
    host_h = str(node.get("hostHeader") or srv).strip()
    mode = str(node.get("mode") or "auto").strip()
    rem = str(node.get("remark") or f"{srv}:{port}")

    with _sock.socket() as s:
        s.bind(("127.0.0.1", 0))
        lp = s.getsockname()[1]

    cfg = {
        "log": {"loglevel": "error"},
        "inbounds": [{"tag": "socks-in", "port": lp, "listen": "127.0.0.1", "protocol": "socks", "settings": {"auth": "noauth", "udp": False}}],
        "outbounds": [{
            "tag": "proxy",
            "protocol": "vless",
            "settings": {"vnext": [{"address": srv, "port": port, "users": [{"id": uid, "encryption": enc}]}]},
            "streamSettings": {
                "network": "xhttp",
                "security": "none",
                "xhttpSettings": {"host": host_h, "path": path, "mode": mode},
            },
        }],
    }
    tf = _tf.NamedTemporaryFile("w", suffix=".json", delete=False)
    try:
        json.dump(cfg, tf)
        tf.close()
        proc = subprocess.Popen([xray_bin, "-c", tf.name], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        # Wait until Xray actually binds its local SOCKS5 port instead of blind fixed sleep
        deadline = time.time() + 2.5
        port_ready = False
        while time.time() < deadline:
            if proc.poll() is not None:
                break
            try:
                with _sock.create_connection(("127.0.0.1", lp), timeout=0.15):
                    port_ready = True
                    break
            except OSError:
                time.sleep(0.05)
        if not port_ready:
            return {"server": srv, "port": port, "remark": rem, "ok": False, "http_code": "000", "latency_ms": 2500}
        try:
            code, redir, ms = "000", "", 0
            for attempt in range(2):
                t0 = time.time()
                res_gem = subprocess.run([
                    "curl", "-sS", "-m", "15", "-x", f"socks5h://127.0.0.1:{lp}",
                    "-A", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/124.0.0.0 Safari/537.36",
                    "-o", "/dev/null", "-w", "%{http_code}|%{redirect_url}",
                    "https://gemini.google.com/app",
                ], capture_output=True, text=True, timeout=18)
                ms = int((time.time() - t0) * 1000)
                parts = res_gem.stdout.strip().split("|", 1)
                code = parts[0] if parts else "000"
                redir = parts[1].lower() if len(parts) > 1 else ""
                if code != "000" or attempt == 1:
                    break
                time.sleep(0.35)
            ok = (code == "200") and ("unsupported" not in redir) and (not _is_guard_node_gemini_restricted(node))
            return {"server": srv, "port": port, "remark": rem, "ok": ok, "http_code": code, "latency_ms": ms}
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=2)
            except Exception:
                proc.kill()
    except Exception as e:
        return {"server": srv, "port": port, "remark": rem, "ok": False, "http_code": "ERR", "latency_ms": 99999, "error": str(e)}
    finally:
        try:
            os.unlink(tf.name)
        except Exception:
            pass


def probe_goguard_gemini_ports(force: bool = False) -> dict:
    """Probes live GoGuard ports for Gemini HTTP 200 reachability & latency and caches sorted working ports."""
    if not os.path.exists(XRAY_BIN_PATH):
        return {}
    if not _GUARD_GEMINI_PROBE_LOCK.acquire(blocking=False):
        return {}
    try:
        now = int(time.time())
        if not force:
            raw_existing = db.get(GUARD_GEMINI_CACHE_KEY)
            if raw_existing:
                try:
                    ex = json.loads(raw_existing)
                    if now - int(ex.get("tested_at") or 0) < GUARD_GEMINI_PROBE_INTERVAL_SEC and ex.get("working"):
                        return ex
                except Exception:
                    pass

        probe_nodes = _find_goguard_probe_nodes()
        if not probe_nodes:
            return {}

        results = []
        with ThreadPoolExecutor(max_workers=1) as pool:
            for res in pool.map(_probe_single_guard_node_for_gemini, probe_nodes):
                if res:
                    results.append(res)

        working = sorted(
            [r for r in results if r.get("ok")],
            key=lambda x: (int(x.get("latency_ms") or 99999), int(x.get("port") or 0)),
        )
        blocked_ports = sorted({int(r["port"]) for r in results if not r.get("ok") and r.get("port")})
        # Never wipe or collapse a previously healthy cache on transient probe sweep jitter
        raw_prev = db.get(GUARD_GEMINI_CACHE_KEY)
        if raw_prev:
            try:
                prev_ex = json.loads(raw_prev)
                prev_working = prev_ex.get("working") or []
                if (not working and prev_working) or (len(working) <= 1 and len(prev_working) >= 4):
                    logging.warning(f"[GuardGeminiProbe] Sweep yielded {len(working)} working ports vs {len(prev_working)} prior; preserving previous working list")
                    return prev_ex
            except Exception:
                pass
        payload = {
            "tested_at": now,
            "working": working,
            "blocked_ports": blocked_ports,
        }
        db.put(GUARD_GEMINI_CACHE_KEY, json.dumps(payload, ensure_ascii=False))
        logging.info(f"[GuardGeminiProbe] Verified {len(working)} working Guard ports (blocked={blocked_ports})")
        return payload
    finally:
        _GUARD_GEMINI_PROBE_LOCK.release()


def build_gemini_guard_nodes_for_user(user_data: dict, nodes: list, user_panel_ids: list) -> list:
    """
    Option B: Returns ranked Gemini-compatible GoGuard nodes for EVERY `normal` and `vip` user.
    Only `unlimited` users are excluded from Gemini routing (`[]`).
    Each node carries this user's own GoGuard UUID so Gemini traffic deducts cleanly from their account.
    """
    if _normalize_subscription_tier(user_data) == "unlimited":
        return []

    raw_gg = [n for n in (nodes or []) if n.get("panel_id") == "panel_goguard_default"]
    if not raw_gg:
        raw_gg = [n for n in (user_data.get("cached_nodes") or []) if n.get("panel_id") == "panel_goguard_default"]

    dedup = {}
    for n in raw_gg:
        srv = str(n.get("server") or "").strip()
        port = safe_int(n.get("port"))
        if not srv or port <= 0:
            continue
        k = (srv, port)
        if k not in dedup:
            dedup[k] = dict(n)
    if not dedup:
        return []

    probe_cache = {}
    raw_cache = db.get(GUARD_GEMINI_CACHE_KEY)
    if raw_cache:
        try:
            probe_cache = json.loads(raw_cache)
        except Exception:
            probe_cache = {}

    blocked_ports = {int(p) for p in (probe_cache.get("blocked_ports") or [])}
    verified_rank = {}
    for idx, item in enumerate(probe_cache.get("working") or []):
        vp = safe_int(item.get("port"))
        if vp > 0 and vp not in verified_rank:
            verified_rank[vp] = (idx, safe_int(item.get("latency_ms")))

    candidates = [
        n for (_srv, port), n in dedup.items()
        if port not in blocked_ports and not _is_guard_node_gemini_restricted(n)
    ]
    if not candidates:
        candidates = [n for n in dedup.values() if not _is_guard_node_gemini_restricted(n)]

    def sort_key(n):
        port = safe_int(n.get("port"))
        v = verified_rank.get(port)
        if v is not None:
            return (0, v[0], v[1], port)
        return (1, _guard_country_preference_score(n), 99999, port)

    candidates.sort(key=sort_key)
    out = []
    for n in candidates[:6]:
        item = dict(n)
        port = safe_int(item.get("port"))
        if port in verified_rank and verified_rank[port][1] > 0:
            item["latency"] = verified_rank[port][1]
        out.append(item)
    return out


def background_sync_thread():
    time.sleep(10)
    while True:
        run_traffic_sync_cycle()
        time.sleep(pqs.BACKGROUND_SYNC_INTERVAL_SEC)

sync_thread = threading.Thread(target=background_sync_thread, daemon=True)
if os.environ.get("ASANVPN_SKIP_BG") != "1":
    sync_thread.start()


# ==========================================
# APP VERSION & ABI SPLIT MANAGER
# ==========================================
def get_app_update_info(abi: str = None, edition: str = "mobile") -> dict:
    is_tv = str(edition or "mobile").strip().lower() in ("tv", "androidtv", "android-tv")
    edition_norm = "tv" if is_tv else "mobile"
    raw = (db.get("__CONFIG_TV_APP_UPDATE__") if is_tv else None) or db.get("__CONFIG_APP_UPDATE__")
    config = {}
    if raw:
        try:
            config = json.loads(raw)
        except Exception:
            config = {}

    ver_name = str(config.get("versionName") or config.get("version") or APP_VERSION).strip()
    try:
        ver_code = int(config.get("versionCode") or config.get("version_code") or APP_VERSION_CODE)
    except Exception:
        ver_code = APP_VERSION_CODE
    force_update = bool(config.get("forceUpdate", False))
    notes = str(config.get("releaseNotes") or config.get("changelog") or "بهینه‌سازی هوشمند سرعت دانلود در پس‌زمینه (در منوی چرخدنده)، رفع خطای اتصال کاربران جدید، فیلتر برنامه‌ها و پایداری شبکه").strip()

    base_opt = "/opt/asanvpn"

    def resolve_apk(abi_name):
        if is_tv:
            candidates = [
                os.path.join(base_opt, f"AsanVPN-TV-v{ver_name}-{abi_name}.apk"),
                os.path.join(base_opt, f"app-tv-{abi_name}-release.apk"),
                os.path.join(base_opt, f"AsanVPN-TV-{abi_name}.apk"),
            ]
            if abi_name == "universal":
                candidates.extend([
                    os.path.join(base_opt, "AsanVPN-TV-universal.apk"),
                    os.path.join(base_opt, "AsanVPN-TV.apk"),
                ])
        else:
            candidates = [
                os.path.join(base_opt, f"AsanVPN-v{ver_name}-{abi_name}.apk"),
                os.path.join(base_opt, f"app-mobile-{abi_name}-release.apk"),
                os.path.join(base_opt, f"AsanVPN-{abi_name}.apk"),
                os.path.join(base_opt, f"asanvpn-{abi_name}.apk"),
            ]
            if abi_name == "universal":
                candidates.extend([
                    os.path.join(base_opt, f"AsanVPN-v{ver_name}-universal.apk"),
                    os.path.join(base_opt, "AsanVPN-universal.apk"),
                    os.path.join(base_opt, "AsanVPN.apk"),
                    os.path.join(base_opt, "AsanVPN-latest.apk"),
                    os.path.join(base_opt, "asanvpn.apk")
                ])
        for p in candidates:
            if os.path.exists(p):
                return p
        return candidates[0]

    files = {
        "arm64-v8a": resolve_apk("arm64-v8a"),
        "armeabi-v7a": resolve_apk("armeabi-v7a"),
        "universal": resolve_apk("universal"),
    }

    sizes = {}
    for k, p in files.items():
        if os.path.exists(p):
            sizes[k] = os.path.getsize(p)
        else:
            sizes[k] = 29350000 if "64" in k else (30265000 if "v7" in k else 85830000)

    dl_path = "/download/tv" if is_tv else "/download"
    ed_q = "&edition=tv" if is_tv else "&edition=mobile"
    primary_base = str(os.environ.get("ASANVPN_PUBLIC_URL") or "https://asancloud.top").rstrip("/")
    backup_arvan_base = "https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir"
    abis_info = {
        "arm64-v8a": {
            "url": f"{primary_base}{dl_path}?abi=arm64-v8a{ed_q}",
            "backupUrl": f"{backup_arvan_base}{dl_path}?abi=arm64-v8a{ed_q}",
            "fallbackUrl": f"{backup_arvan_base}{dl_path}?abi=arm64-v8a{ed_q}",
            "size": sizes["arm64-v8a"]
        },
        "armeabi-v7a": {
            "url": f"{primary_base}{dl_path}?abi=armeabi-v7a{ed_q}",
            "backupUrl": f"{backup_arvan_base}{dl_path}?abi=armeabi-v7a{ed_q}",
            "fallbackUrl": f"{backup_arvan_base}{dl_path}?abi=armeabi-v7a{ed_q}",
            "size": sizes["armeabi-v7a"]
        },
        "universal": {
            "url": f"{primary_base}{dl_path}?abi=universal{ed_q}",
            "backupUrl": f"{backup_arvan_base}{dl_path}?abi=universal{ed_q}",
            "fallbackUrl": f"{backup_arvan_base}{dl_path}?abi=universal{ed_q}",
            "size": sizes["universal"]
        }
    }

    target_dl = abis_info.get(abi, {}).get("url") if abi in abis_info else abis_info["universal"]["url"]
    target_fallback = abis_info.get(abi, {}).get("fallbackUrl") if abi in abis_info else abis_info["universal"]["fallbackUrl"]
    target_size = abis_info.get(abi, {}).get("size") if abi in abis_info else sizes["universal"]

    share_url = str(config.get("shareUrl") or "https://drive.google.com/file/d/1Uwd1jj3AtZSX7Fdz95xYzAFaq7L6cYeP/view?usp=drivesdk").strip()
    if any(bad in share_url.lower() for bad in ("armanpier", "asanvpn-dashboard", "arvanedge")):
        share_url = "https://drive.google.com/file/d/1Uwd1jj3AtZSX7Fdz95xYzAFaq7L6cYeP/view?usp=drivesdk"

    gh_apk = f"AsanVPN-TV-v{ver_name}-universal.apk" if is_tv else f"AsanVPN-v{ver_name}-universal.apk"
    return {
        "success": True,
        "edition": edition_norm,
        "versionName": ver_name,
        "versionCode": ver_code,
        "forceUpdate": force_update,
        "totalSize": target_size,
        "downloadUrl": target_dl,
        "backupUrl": f"{backup_arvan_base}{dl_path}?abi={abi if abi in abis_info else 'universal'}{ed_q}",
        "fallbackUrl": target_fallback,
        "vpsFallbackUrl": f"http://85.202.207.115{dl_path}?abi={abi if abi in abis_info else 'universal'}{ed_q}",
        "shareUrl": share_url,
        "githubUrl": f"https://github.com/armanpier/AsanVPN/releases/download/v{ver_name}/{gh_apk}",
        "releaseNotes": notes,
        "abis": abis_info,
        "publishedAt": int(time.time())
    }


def get_live_3xui_nodes_for_user(user_data):
    """
    Dynamically extracts fresh active 3X-UI nodes.
    First tries authentic local 3X-UI subscription endpoint https://127.0.0.1:2016/xx11fs28c0ea3gr5/{subId}.
    Guarantees 100% identical parameters to official 3X-UI subscription links (as seen in v2rayNG).
    Falls back to querying local SQLite /etc/x-ui/x-ui.db with full parameter fidelity.
    """
    pin = str(user_data.get("pin") or "").strip()
    name = (user_data.get("name") or "").lower()
    clean_name = name.replace("@", "")

    # Look for subId in user_data
    sub_id = None
    sub_url = user_data.get("remote_panel_mappings", {}).get("panel_3xui_default", {}).get("subUrl") or ""
    if not sub_url:
        for u in user_data.get("upstream_sub_urls", []):
            if "2016" in u:
                sub_url = u
                break
    if sub_url and "/" in sub_url:
        sub_id = sub_url.rstrip("/").split("/")[-1]

    xui_db_path = XUI_DB_PATH

    # If subId not in user_data, look up in x-ui.db
    if not sub_id and os.path.exists(xui_db_path) and pin:
        try:
            with sqlite3.connect(xui_db_path, timeout=5) as conn:
                cur = conn.cursor()
                cur.execute("SELECT sub_id FROM clients WHERE email = ? OR email = ? OR email LIKE ?", (f"user_{pin}", f"tg_{pin}", f"%_{pin[-6:]}"))
                row = cur.fetchone()
                if row and row[0]:
                    sub_id = row[0]
        except Exception:
            pass

    # 1. Primary: Fetch authentic subscription directly from local 3X-UI endpoint
    if sub_id:
        try:
            local_url = f"https://127.0.0.1:2016/xx11fs28c0ea3gr5/{sub_id}"
            req = urllib.request.Request(local_url, headers={"User-Agent": "v2rayNG/1.8.5"})
            with urllib.request.urlopen(req, timeout=3, context=INSECURE_SSL_CTX) as resp:
                if resp.status == 200:
                    resp_body = resp.read().decode("utf-8", errors="replace").strip()
                    if resp_body:
                        decoded = base64.b64decode(resp_body).decode("utf-8", errors="replace")
                        auth_nodes = []
                        for line in decoded.strip().splitlines():
                            line = line.strip()
                            if not line:
                                continue
                            if "@localhost:" in line:
                                line = line.replace("@localhost:", "@85.202.207.115:")
                            node_obj = parse_raw_proxy_link(
                                line,
                                panel_id="panel_3xui_default",
                                panel_name="سرور ۳X-UI اصلی",
                                priority=1
                            )
                            if node_obj:
                                node_obj["remark"] = sanitize_node_remark(node_obj.get("remark", ""))
                                if node_obj.get("port") == 2082 and node_obj.get("type") in ("xhttp", "splithttp"):
                                    ex_d = {"mode": "packet-up", "scMaxEachPostBytes": 16384, "xPaddingBytes": "100-1000", "xmux": {"maxConnections": 4, "cMaxReuseTimes": 1, "hMaxRequestTimes": 1}}
                                    ex_str = json.dumps(ex_d, separators=(",", ":"))
                                    node_obj["extra"] = ex_str
                                    node_obj["mode"] = "packet-up"
                                    rl = node_obj.get("raw_link") or ""
                                    if "extra=" in rl:
                                        node_obj["raw_link"] = re.sub(r"extra=[^&#]*", "extra=" + urllib.parse.quote(ex_str), rl)
                                auth_nodes.append(node_obj)
                        if auth_nodes:
                            auth_nodes.sort(key=lambda x: (0 if x.get("port") == 2082 else 1))
                            return auth_nodes
        except Exception as e_sub:
            logging.warning(f"Error fetching local 3X-UI sub for {pin}: {e_sub}")

    # 2. Fallback: Parse directly from local x-ui.db SQLite
    if not os.path.exists(xui_db_path):
        return []
    nodes = []
    try:
        with sqlite3.connect(xui_db_path, timeout=5) as conn:
            cur = conn.cursor()
            cur.execute("SELECT id, port, protocol, settings, stream_settings, remark FROM inbounds WHERE enable = 1")
            inbounds = cur.fetchall()
            for inb_id, port, proto, settings_raw, stream_raw, remark in inbounds:
                try:
                    s_json = json.loads(settings_raw or "{}")
                    clients = s_json.get("clients", [])
                    mapped_email = ((user_data.get("remote_panel_mappings") or {}).get("panel_3xui_default") or {}).get("username") or ""
                    mapped_email_l = str(mapped_email).strip().lower()
                    matched_client = None
                    for c in clients:
                        email = (c.get("email") or "").lower()
                        if pqs.is_conflicting_pin_username(email, pin):
                            continue
                        if (mapped_email_l and email == mapped_email_l) or (pin and (pin in email or (len(pin) >= 6 and email.endswith(f"_{pin[-6:]}")))) or (clean_name and clean_name == email):
                            matched_client = c
                            break
                    if not matched_client:
                        continue
                    
                    stream_json = json.loads(stream_raw or "{}")
                    net = stream_json.get("network", "tcp")
                    sec = stream_json.get("security", "none")
                    clean_remark = sanitize_node_remark(remark or f"Server-{port}")
                    
                    # Server IP resolution:
                    # Port 443 (index) listens on direct VPS IP 85.202.207.115
                    # Port 8443 (Tunnel-8443) and 28443 (Hysteria-Tunnel) route through Iran tunnel 188.121.110.232
                    if port == 443 or "index" in clean_remark.lower() or not ("tunnel" in clean_remark.lower() or "ir" in clean_remark.lower()):
                        server_ip = "85.202.207.115"
                    else:
                        server_ip = "188.121.110.232"
                    
                    node = {
                        "panel_id": "panel_3xui_default",
                        "panel_name": "سرور ۳X-UI اصلی",
                        "panel_priority": 1,
                        "protocol": proto.lower(),
                        "remark": clean_remark,
                        "server": server_ip,
                        "port": port
                    }
                    
                    if proto.lower() == "vless":
                        uuid_val = matched_client.get("id", "")
                        node["uuid"] = uuid_val
                        node["flow"] = matched_client.get("flow", "")
                        node["security"] = sec
                        node["type"] = net
                        node["encryption"] = "none"
                        
                        path_val = ""
                        mode_val = "auto"
                        host_val = ""
                        if net in ["xhttp", "splithttp"]:
                            x_settings = stream_json.get("xhttpSettings", {})
                            path_val = x_settings.get("path") or "/index/main/"
                            mode_val = x_settings.get("mode") or "auto"
                            host_val = x_settings.get("host") or ""
                            node["path"] = path_val
                            node["mode"] = mode_val
                            node["hostHeader"] = host_val
                            ex_obj = {"mode": mode_val, "xPaddingBytes": x_settings.get("xPaddingBytes") or "100-1000"}
                            if x_settings.get("scMaxEachPostBytes"):
                                ex_obj["scMaxEachPostBytes"] = x_settings["scMaxEachPostBytes"]
                            if x_settings.get("xmux"):
                                ex_obj["xmux"] = x_settings["xmux"]
                            node["extra"] = json.dumps(ex_obj)
                        elif net == "ws":
                            ws_settings = stream_json.get("wsSettings", {})
                            path_val = ws_settings.get("path") or "/"
                            host_val = ws_settings.get("headers", {}).get("Host") or ""
                            node["path"] = path_val
                            node["hostHeader"] = host_val
                        
                        sni_val = ""
                        pbk_val = ""
                        sid_val = ""
                        spx_val = ""
                        fp_val = "chrome"
                        if sec == "reality":
                            # In Reality XHTTP, host header MUST remain empty to avoid HTTP/2 authority mismatches
                            host_val = ""
                            node["hostHeader"] = ""
                            r_settings = stream_json.get("realitySettings", {})
                            s_names = r_settings.get("serverNames") or []
                            if port == 8443 and "instinct.radeon.com" in s_names:
                                sni_val = "instinct.radeon.com"
                            elif port == 443 and "drivers.amd.com" in s_names:
                                sni_val = "drivers.amd.com"
                            elif s_names:
                                sni_val = s_names[0]
                            else:
                                sni_val = "amd.com"
                            
                            r_inner = r_settings.get("settings", {})
                            pbk_val = r_inner.get("publicKey", "")
                            spx_val = r_inner.get("spiderX") or ""
                            s_ids = r_settings.get("shortIds") or []
                            if port == 8443 and "216a" in s_ids:
                                sid_val = "216a"
                            elif port == 443 and "4e0bbb18892126" in s_ids:
                                sid_val = "4e0bbb18892126"
                            elif s_ids:
                                sid_val = s_ids[0]
                            else:
                                sid_val = ""
                            fp_val = r_inner.get("fingerprint") or "chrome"
                            
                            node["sni"] = sni_val
                            node["pbk"] = pbk_val
                            node["sid"] = sid_val
                            node["spx"] = spx_val
                            node["fingerprint"] = fp_val
                        
                        elif sec == "tls":
                            t_settings = stream_json.get("tlsSettings", {})
                            sni_val = t_settings.get("serverName") or server_ip
                            alpn_list = t_settings.get("alpn") or ["http/1.1"]
                            node["sni"] = sni_val
                            node["alpn"] = alpn_list

                        raw_params = [
                            ("encryption", "none"),
                            ("security", sec),
                            ("type", net)
                        ]
                        if path_val:
                            raw_params.append(("path", path_val))
                        if mode_val:
                            raw_params.append(("mode", mode_val))
                        if host_val:
                            raw_params.append(("host", host_val))
                        if sni_val:
                            raw_params.append(("sni", sni_val))
                        if fp_val:
                            raw_params.append(("fp", fp_val))
                        if pbk_val:
                            raw_params.append(("pbk", pbk_val))
                        if sid_val:
                            raw_params.append(("sid", sid_val))
                        if spx_val:
                            raw_params.append(("spx", spx_val))
                        if net in ["xhttp", "splithttp"]:
                            raw_params.append(("extra", node.get("extra") or json.dumps({"mode": mode_val, "xPaddingBytes": "100-1000"})))
                            raw_params.append(("x_padding_bytes", "100-1000"))
                            raw_params.append(("support-x25519mlkem768", "true"))
                        
                        q_str = "&".join(f"{k}={urllib.parse.quote(str(v))}" for k, v in raw_params)
                        node["raw_link"] = f"vless://{uuid_val}@{server_ip}:{port}?{q_str}#{urllib.parse.quote(clean_remark)}"
                        
                    elif proto.lower() in ["hysteria", "hysteria2", "hy2"]:
                        auth_val = matched_client.get("auth") or matched_client.get("id") or ""
                        node["protocol"] = "hysteria"
                        node["uuid"] = auth_val
                        node["password"] = auth_val
                        node["type"] = "udp"
                        node["security"] = "tls"
                        tls_settings = stream_json.get("tlsSettings", {})
                        sni_val = tls_settings.get("serverName") or "85.202.207.115"
                        node["sni"] = sni_val
                        node["hostHeader"] = sni_val
                        node["raw_link"] = f"hysteria2://{auth_val}@{server_ip}:{port}?security=tls&sni={urllib.parse.quote(sni_val)}#{urllib.parse.quote(clean_remark)}"
                    
                    nodes.append(node)
                except Exception as inner_e:
                    logging.warning(f"Error parsing 3X-UI inbound {inb_id}: {inner_e}")
    except Exception as e:
        logging.warning(f"Error querying 3X-UI inbounds: {e}")
    nodes.sort(key=lambda x: (0 if x.get("port") == 2082 else 1))
    return nodes


# ==========================================
# HTTP SERVER & API ROUTER
# ==========================================
class ThreadedHTTPServer(ThreadingMixIn, HTTPServer):
    daemon_threads = True
    request_queue_size = 128


_SYNTHETIC_TEST_DEVICE_RE = re.compile(
    r"^(?:test(?:[-_].*)?|.*[-_]test|debug[-_].*|sync[-_]test|new[-_]dev[-_]test|new[-_]phone[-_]device)$",
    re.IGNORECASE,
)
DEVICE_STALE_PRUNE_SECONDS = 30 * 86400


def is_synthetic_test_device_id(device_id: str) -> bool:
    s = (device_id or "").strip()
    return bool(not s or _SYNTHETIC_TEST_DEVICE_RE.match(s))


def reconcile_user_devices(user: dict, device_id: str, now: int) -> tuple[bool, int, bool]:
    """
    Validates & updates user's bound device list cleanly:
    - Deduplicates and strips empty/synthetic test IDs from real device slots.
    - Tracks per-device last_seen timestamps and prunes inactive devices (>30d) if full.
    Returns (allowed, max_dev, mutated).
    """
    raw_max = user.get("max_devices")
    try:
        max_dev = int(raw_max) if raw_max is not None and str(raw_max).strip() != "" else 2
    except Exception:
        max_dev = 2

    raw_devices = user.get("devices") or ([] if not user.get("device_id") else [user.get("device_id")])
    last_seen = dict(user.get("device_last_seen") or {})
    cleaned_devices = []
    seen = set()
    mutated = False

    for d in raw_devices:
        ds = str(d or "").strip()
        if not ds or is_synthetic_test_device_id(ds):
            mutated = True
            last_seen.pop(ds, None)
            continue
        if ds not in seen:
            seen.add(ds)
            cleaned_devices.append(ds)
            if ds not in last_seen:
                last_seen[ds] = now
                mutated = True
        else:
            mutated = True

    if len(cleaned_devices) != len(raw_devices):
        mutated = True

    req_dev = (device_id or "").strip()
    if not req_dev or is_synthetic_test_device_id(req_dev):
        user["devices"] = cleaned_devices
        user["device_last_seen"] = last_seen
        user["device_id"] = cleaned_devices[0] if cleaned_devices else user.get("device_id", "")
        return True, max_dev, mutated

    if req_dev in seen:
        prev_seen = safe_int(last_seen.get(req_dev))
        # Throttle device_last_seen persistence to once per hour to avoid SQLite write churn on every connect/poll
        should_bump = (prev_seen <= 0) or (now - prev_seen >= 3600)
        if should_bump:
            last_seen[req_dev] = now
            mutated = True
        user["devices"] = cleaned_devices
        user["device_last_seen"] = last_seen
        user["device_id"] = cleaned_devices[0] if cleaned_devices else req_dev
        return True, max_dev, mutated

    # New device connecting
    if max_dev > 0 and len(cleaned_devices) >= max_dev:
        # Prune stale devices inactive for > 30 days before rejecting
        active_devices = [
            d for d in cleaned_devices
            if (now - int(last_seen.get(d, now))) <= DEVICE_STALE_PRUNE_SECONDS
        ]
        if len(active_devices) < len(cleaned_devices):
            for d in cleaned_devices:
                if d not in active_devices:
                    last_seen.pop(d, None)
            cleaned_devices = active_devices
            mutated = True

        if len(cleaned_devices) >= max_dev:
            user["devices"] = cleaned_devices
            user["device_last_seen"] = last_seen
            user["device_id"] = cleaned_devices[0] if cleaned_devices else ""
            return False, max_dev, mutated

    cleaned_devices.append(req_dev)
    last_seen[req_dev] = now
    user["devices"] = cleaned_devices
    user["device_last_seen"] = last_seen
    user["device_id"] = cleaned_devices[0]
    return True, max_dev, True


def get_sub_public_base_url() -> str:
    try:
        custom = (db.get("__SUB_PUBLIC_BASE_URL__") or "").strip().rstrip("/")
        if custom.startswith("https://") or custom.startswith("http://"):
            return custom
    except Exception:
        pass
    return SUB_PUBLIC_BASE_URL


def ensure_user_sub_token(pin: str, user: dict, persist: bool = True) -> str:
    """Returns a stable 24-char URL-safe secret subscription token for a user, creating one if absent."""
    tok = str(user.get("sub_token") or "").strip()
    if len(tok) >= 16 and re.fullmatch(r"[A-Za-z0-9_-]+", tok):
        return tok
    tok = secrets.token_urlsafe(18)
    user["sub_token"] = tok
    if persist and pin:
        try:
            db.put(str(pin), json.dumps(user, ensure_ascii=False))
        except Exception as e:
            logging.warning(f"[UnifiedSub] Failed persisting sub_token for {pin}: {e}")
    return tok


def rotate_user_sub_token(pin: str) -> tuple:
    """Immediately revokes the old unified subscription URL and mints a fresh token."""
    raw = db.get(str(pin))
    if not raw:
        return (None, None)
    user = json.loads(raw)
    new_tok = secrets.token_urlsafe(18)
    user["sub_token"] = new_tok
    user["sub_token_rotated_at"] = int(time.time())
    db.put(str(pin), json.dumps(user, ensure_ascii=False))
    return (new_tok, f"{get_sub_public_base_url()}/sub/{new_tok}")


def build_user_sub_url(pin: str, user: dict, persist: bool = True) -> str:
    tok = ensure_user_sub_token(pin, user, persist=persist)
    return f"{get_sub_public_base_url()}/sub/{tok}"


def find_user_by_sub_token(sub_token: str):
    """Constant-time lookup of a user record by their secret sub_token."""
    clean = str(sub_token or "").strip()
    if len(clean) < 16 or not re.fullmatch(r"[A-Za-z0-9_-]+", clean):
        return (None, None)
    matched_pin = None
    matched_user = None
    for u in db.get_all_full_users():
        cand = str(u.get("sub_token") or "").strip()
        if cand and hmac.compare_digest(cand, clean):
            matched_pin = str(u.get("pin") or "").strip()
            matched_user = u
    return (matched_pin, matched_user)


def get_panel_short_prefix(panel_id: str, panel_name: str = "") -> str:
    pid = str(panel_id or "").strip().lower()
    if pid in PANEL_SHORT_PREFIXES:
        return PANEL_SHORT_PREFIXES[pid]
    pname = str(panel_name or "").lower()
    if "rebecca" in pname or "abrgozar" in pname:
        return "[RB]"
    if "pasarguard" in pname or "پاسارگاد" in pname:
        return "[PG]"
    if "solidlayer" in pname or "node" in pname:
        return "[SL]"
    if "3x" in pname or "۳x" in pname:
        return "[3X]"
    if "goguard" in pname or "گوگارد" in pname:
        return "[GG]"
    return ""


def prefix_proxy_link_remark(raw_link: str, prefix: str) -> str:
    """Prepends a short panel tag (e.g. '[RB] ') to a proxy URI remark without breaking query params."""
    link = str(raw_link or "").strip()
    tag = str(prefix or "").strip()
    if not link or not tag:
        return link
    if link.lower().startswith("vmess://"):
        b64_part = link[8:].strip()
        pad = (-len(b64_part)) % 4
        try:
            obj = json.loads(base64.b64decode(b64_part + ("=" * pad)).decode("utf-8", errors="ignore"))
            ps = str(obj.get("ps") or "").strip()
            if not ps.startswith(tag):
                obj["ps"] = f"{tag} {ps}".strip()
            new_b64 = base64.b64encode(json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")).decode("ascii")
            return f"vmess://{new_b64}"
        except Exception:
            return link
    if "#" in link:
        base_part, frag = link.rsplit("#", 1)
        dec = urllib.parse.unquote(frag).strip()
        if not dec.startswith(tag):
            dec = f"{tag} {dec}".strip()
        return f"{base_part}#{urllib.parse.quote(dec, safe='')}"
    return f"{link}#{urllib.parse.quote(tag, safe='')}"


def build_unified_subscription_payload(pin: str, user: dict, live_panels: list = None, raw_format: bool = False):
    """
    Builds a universal Base64 (or raw plaintext) subscription payload aggregating all proxy links
    from panels eligible for this user's subscription tier:
      - Normal users: strictly EXCLUDES panel_goguard_default (matching Android visibility rules).
      - Adds short panel prefixes ([RB], [PG], [SL], [3X], [GG]) to every node remark.
      - Sorted ascending by live panel_priority and deduplicated.
    Returns (body_bytes, headers_dict, status_code).
    """
    now_ts = int(time.time())
    if live_panels is None:
        try:
            p_raw = db.get("__CONFIG_PANELS__")
            live_panels = json.loads(p_raw) if p_raw else list(DEFAULT_INITIAL_PANELS)
        except Exception:
            live_panels = list(DEFAULT_INITIAL_PANELS)

    panel_prio_map = {p["id"]: int(p.get("priority", 1)) for p in live_panels if p.get("id")}
    panel_name_map = {p["id"]: p.get("name") or "" for p in live_panels if p.get("id")}

    user_tier = _normalize_subscription_tier(user)
    eligible_pids = list(get_effective_panel_ids_for_user(user, live_panels))
    if user_tier == "normal":
        eligible_pids = [pid for pid in eligible_pids if pid != "panel_goguard_default"]
    eligible_set = set(eligible_pids)

    total_bytes = max(0, safe_int(user.get("traffic_total_bytes"), 0))
    rem_raw = user.get("traffic_remaining_bytes")
    is_unlimited = (user_tier == "unlimited") or (total_bytes <= 0) or (rem_raw is not None and safe_int(rem_raw, -1) < 0)
    if is_unlimited:
        used_bytes = 0
        header_total = 0
        remaining_bytes = -1
    else:
        remaining_bytes = max(0, safe_int(rem_raw, total_bytes)) if rem_raw is not None else total_bytes
        used_bytes = max(0, total_bytes - remaining_bytes)
        header_total = total_bytes

    expire_ts = max(0, pqs.parse_epoch_seconds(user.get("expires_at")) or 0)
    is_expired = bool(expire_ts > 0 and expire_ts <= now_ts)
    is_exhausted = (not is_unlimited) and (remaining_bytes <= 0)
    is_disabled = (user.get("active", True) is False)

    disp_name = str(user.get("name") or "AsanVPN").strip()[:40]
    title_b64 = base64.b64encode(f"AsanVPN - {disp_name}".encode("utf-8")).decode("ascii")
    headers = {
        "Content-Type": "text/plain; charset=utf-8",
        "Subscription-Userinfo": f"upload=0; download={used_bytes if not (is_disabled or is_expired or is_exhausted) else (header_total or 1)}; total={header_total}; expire={expire_ts}",
        "Profile-Title": f"base64:{title_b64}",
        "Profile-Update-Interval": "1",
        "Support-URL": f"https://t.me/{SUPPORT_TELEGRAM.lstrip('@')}",
        "Content-Disposition": 'attachment; filename="AsanVPN.txt"',
        "Cache-Control": "no-cache, no-store, must-revalidate",
    }

    if is_disabled or is_expired or is_exhausted:
        state_lbl = "expired" if is_expired else ("exhausted" if is_exhausted else "disabled")
        fa_lbl = "اشتراک منقضی شده است" if is_expired else ("حجم اشتراک به پایان رسیده است" if is_exhausted else "اشتراک غیرفعال است")
        headers["X-Asan-Status"] = state_lbl
        dummy = f"vless://00000000-0000-0000-0000-000000000000@127.0.0.1:443?security=none#{urllib.parse.quote(fa_lbl, safe='')}"
        payload = dummy.encode("utf-8") if raw_format else base64.b64encode(dummy.encode("utf-8"))
        return (payload, headers, 200)

    nodes = list(user.get("cached_nodes") or [])
    if "panel_3xui_default" in eligible_set:
        try:
            live_3xui = get_live_3xui_nodes_for_user(user)
            if live_3xui:
                nodes = live_3xui + [n for n in nodes if n.get("panel_id") != "panel_3xui_default"]
        except Exception:
            pass

    enriched = []
    for n in nodes:
        if not isinstance(n, dict):
            continue
        rl = str(n.get("raw_link") or "").strip()
        if not rl or "://" not in rl:
            continue
        pid = str(n.get("panel_id") or "").strip()
        if not pid or pid not in panel_prio_map:
            rl_l = rl.lower()
            pname_l = str(n.get("panel_name") or "").lower()
            if any(k in rl_l for k in ("starzio.ir", "rebecca")) or "rebecca" in pname_l or "abrgozar" in pname_l:
                pid = "panel_rebecca_default"
            elif any(k in rl_l for k in ("gridpointgo.com", "solidlayerco.com", "hyperlinklt.com", "hyperlinkbt.com")) or "solidlayer" in pname_l:
                pid = "panel_solidlayer_default"
            elif any(k in rl_l for k in ("bertly.top", "erfjab.com", "fadaei.top", "sudopen.org")) or "goguard" in pname_l:
                pid = "panel_goguard_default"
            elif "trafficfast" in rl_l or "darklink" in rl_l or "pasarguard" in pname_l:
                pid = "panel_pasarguard_default"
            elif "85.202.207.115" in rl_l or "3x" in pname_l:
                pid = "panel_3xui_default"
        if eligible_set and pid not in eligible_set:
            continue
        if user_tier == "normal" and pid == "panel_goguard_default":
            continue
        prio = panel_prio_map.get(pid, safe_int(n.get("panel_priority"), 99))
        prefix = get_panel_short_prefix(pid, panel_name_map.get(pid, n.get("panel_name") or ""))
        enriched.append((prio, pid, prefix, rl))

    enriched.sort(key=lambda x: x[0])
    seen = set()
    lines = []
    for _, _, prefix, rl in enriched:
        if rl in seen:
            continue
        seen.add(rl)
        lines.append(prefix_proxy_link_remark(rl, prefix))

    raw_text = "\n".join(lines)
    headers["X-Asan-Node-Count"] = str(len(lines))
    payload = raw_text.encode("utf-8") if raw_format else base64.b64encode(raw_text.encode("utf-8"))
    return (payload, headers, 200)


IOS_APP_ICON_SVG = (
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 180 180">'
    '<defs>'
    '<linearGradient id="bg" x1="0" y1="0" x2="1" y2="1">'
    '<stop offset="0%" stop-color="#0F172A"/>'
    '<stop offset="100%" stop-color="#064E3B"/>'
    '</linearGradient>'
    '<linearGradient id="bolt" x1="0" y1="0" x2="1" y2="1">'
    '<stop offset="0%" stop-color="#34D399"/>'
    '<stop offset="100%" stop-color="#0EA5E9"/>'
    '</linearGradient>'
    '</defs>'
    '<rect width="180" height="180" rx="42" fill="url(#bg)"/>'
    '<path d="M90 26L142 46V86C142 121 119 147 90 158C61 147 38 121 38 86V46L90 26Z" '
    'fill="rgba(52,211,153,0.12)" stroke="url(#bolt)" stroke-width="5"/>'
    '<path d="M97 52L64 98H89L82 128L116 82H91L97 52Z" fill="url(#bolt)"/>'
    '</svg>'
)


def _format_admin_user_with_links(pin: str, user_dict: dict) -> dict:
    out = dict(user_dict)
    if pin and str(pin).isdigit():
        out["sub_url"] = build_user_sub_url(pin, user_dict, persist=True)
        out["ios_url"] = f"{IOS_PUBLIC_BASE_URL}/ios?pin={pin}"
    return out


class RequestHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def send_cors_headers(self):
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Admin-Token, X-Edge-Secret, Authorization")
        self.send_header("Connection", "close")
        self.send_header("Server", "AsanVPN-Edge-VPS/1.0")
        self.close_connection = True

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_cors_headers()
        self.end_headers()

    def is_authenticated_transit(self):
        client_host = self.client_address[0]
        if client_host in ("127.0.0.1", "::1", "localhost"):
            return True
        edge_secret = self.headers.get("X-Edge-Secret") or self.headers.get("x-edge-secret")
        if edge_secret and edge_secret == EDGE_SECRET:
            return True
        return False

    def check_admin_auth(self):
        token = self.headers.get("X-Admin-Token") or self.headers.get("x-admin-token") or ""
        if not token:
            parsed = urllib.parse.urlparse(self.path)
            qs = urllib.parse.parse_qs(parsed.query)
            token = qs.get("token", [""])[0] or qs.get("admin_token", [""])[0] or qs.get("key", [""])[0]
        token = token.strip()
        stored_custom = db.get("__ADMIN_CUSTOM_PASSWORD__")
        # Once a custom password is saved in DB, the hardcoded default MUST no longer grant access.
        expected_pwd = (stored_custom.strip() if (stored_custom and stored_custom.strip()) else ADMIN_PASSWORD.strip())
        if token and hmac.compare_digest(token, expected_pwd):
            return True

        # Check authorization cookie (exact case-sensitive constant-time comparison)
        cookie_hdr = self.headers.get("Cookie") or self.headers.get("cookie") or ""
        if "asan_edge_auth=" in cookie_hdr:
            for part in cookie_hdr.split(";"):
                part = part.strip()
                if part.startswith("asan_edge_auth="):
                    cookie_token = part.split("asan_edge_auth=", 1)[1].strip()
                    if cookie_token and hmac.compare_digest(cookie_token, expected_pwd):
                        return True
        return False

    def send_json(self, status_code, data):
        payload = json.dumps(data, ensure_ascii=False).encode("utf-8")
        self.send_response(status_code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "no-cache, no-store, must-revalidate")
        self.send_header("Vary", "User-Agent, X-Asan-Edition")
        self.send_header("Pragma", "no-cache")
        self.send_header("Expires", "0")
        self.send_cors_headers()
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(payload)
            try:
                self.wfile.flush()
            except Exception:
                pass

    def read_json_body(self):
        try:
            length = int(self.headers.get("Content-Length", 0))
            parsed_path = urllib.parse.urlparse(self.path).path
            max_bytes = (25 * 1024 * 1024) if parsed_path in ("/api/v1/admin/backup/restore", "/api/v1/admin/backup/import") else (2 * 1024 * 1024)
            if 0 < length <= max_bytes:
                raw = self.rfile.read(length).decode("utf-8")
                return json.loads(raw)
            elif length > max_bytes:
                logging.warning(f"[HTTP] Rejected oversized body ({length} bytes) on {parsed_path}")
        except Exception:
            pass
        return {}

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path

        # Health
        if path in ["/health", "/ping"]:
            return self.send_json(200, {
                "status": "ok",
                "service": "AsanVPN VPS Core API",
                "time": int(time.time())
            })

        # Logout
        if path == "/logout":
            self.send_response(302)
            self.send_header("Set-Cookie", "asan_edge_auth=; Path=/; Expires=Thu, 01 Jan 1970 00:00:00 GMT; HttpOnly")
            self.send_header("Location", "/")
            self.send_cors_headers()
            self.end_headers()
            return

        # iPhone Web App (PWA) & Manifest & Icon
        if path in ["/ios", "/ios/"]:
            html_path = IOS_PORTAL_HTML_PATH
            if not os.path.exists(html_path):
                local_cand = os.path.join(os.path.dirname(os.path.abspath(__file__)), "ios_portal.html")
                if os.path.exists(local_cand):
                    html_path = local_cand
            if os.path.exists(html_path):
                with open(html_path, "rb") as f:
                    html_bytes = f.read()
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(html_bytes)))
                self.send_header("Cache-Control", "no-cache, no-store, must-revalidate")
                self.send_cors_headers()
                self.end_headers()
                if self.command != "HEAD":
                    self.wfile.write(html_bytes)
                    try:
                        self.wfile.flush()
                    except Exception:
                        pass
                return
            return self.send_json(404, {"error": "iOS portal template not found"})

        if path == "/ios/manifest.webmanifest":
            manifest = {
                "name": "آسان وی‌پی‌ان — آیفون",
                "short_name": "AsanVPN",
                "description": "مدیریت اشتراک و اتصال هوشمند آیفون آسان وی‌پی‌ان",
                "start_url": "/ios",
                "scope": "/ios",
                "display": "standalone",
                "orientation": "portrait",
                "background_color": "#0B1120",
                "theme_color": "#10B981",
                "lang": "fa",
                "dir": "rtl",
                "icons": [
                    {"src": "/ios/icon.svg", "sizes": "any", "type": "image/svg+xml", "purpose": "any maskable"}
                ],
            }
            raw = json.dumps(manifest, ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/manifest+json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "public, max-age=3600")
            self.send_cors_headers()
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(raw)
            return

        if path == "/ios/icon.svg":
            svg_bytes = IOS_APP_ICON_SVG.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "image/svg+xml; charset=utf-8")
            self.send_header("Content-Length", str(len(svg_bytes)))
            self.send_header("Cache-Control", "public, max-age=86400")
            self.send_cors_headers()
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(svg_bytes)
            return

        # Unified per-user subscription URL for iOS / standard proxy clients (Hiddify, Karing, V2Box)
        if path.startswith("/sub/"):
            token = path[len("/sub/"):].strip().strip("/")
            qs = urllib.parse.parse_qs(parsed.query)
            raw_fmt = str((qs.get("format") or [""])[0] or "").strip().lower() in ("raw", "plain", "txt")
            u_pin, u_obj = find_user_by_sub_token(token)
            if not u_pin or not u_obj:
                return self.send_json(404, {"error": "Subscription not found or revoked"})
            body_bytes, sub_headers, status_code = build_unified_subscription_payload(u_pin, u_obj, raw_format=raw_fmt)
            self.send_response(status_code)
            for hk, hv in sub_headers.items():
                self.send_header(hk, hv)
            self.send_header("Content-Length", str(len(body_bytes)))
            self.send_cors_headers()
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body_bytes)
                try:
                    self.wfile.flush()
                except Exception:
                    pass
            return

        # Admin Dashboard Frontend
        if path in ["/", "/admin", "/dashboard", "/panel", "/portal"]:
            if os.path.exists(DASHBOARD_HTML_PATH):
                with open(DASHBOARD_HTML_PATH, "rb") as f:
                    html_bytes = f.read()
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(html_bytes)))
                self.send_header("Cache-Control", "no-cache, no-store, must-revalidate")
                self.send_cors_headers()
                self.end_headers()
                if self.command != "HEAD":
                    self.wfile.write(html_bytes)
                    try:
                        self.wfile.flush()
                    except Exception:
                        pass
                return
            else:
                return self.send_json(404, {"error": "Dashboard template not found"})

        # Dedicated Android TV version check (completely separated from mobile)
        if path in ["/api/v1/tv/version", "/api/v1/app/tv/version"]:
            qs = urllib.parse.parse_qs(parsed.query)
            abi = qs.get("abi", [None])[0]
            info = get_app_update_info(abi, edition="tv")
            return self.send_json(200, {**info, "server_time": int(time.time())})

        # Version check (supports ?abi=arm64-v8a|armeabi-v7a&edition=mobile|tv)
        if path in ["/api/v1/app/version", "/api/v1/version", "/version"]:
            qs = urllib.parse.parse_qs(parsed.query)
            abi = qs.get("abi", [None])[0]
            ua = self.headers.get("User-Agent", "")
            x_ed = (self.headers.get("X-Asan-Edition") or "").strip().lower()
            default_ed = "tv" if ("AsanVPN-TV" in ua or "-TV" in ua or x_ed == "tv") else "mobile"
            edition = qs.get("edition", [default_ed])[0]
            # Serve authentic TV update metadata to legacy TV builds (<1.3.92) that still query /api/v1/app/version.
            # Safe because legacy un-editioned `AsanVPN-Updater` /download probes are rejected below so downloadApk falls through to edition=tv downloadUrl.
            is_tv_req = str(edition or "").strip().lower() in ("tv", "androidtv", "android-tv") or "-TV" in ua or "AsanVPN-TV" in ua or x_ed == "tv"
            info = get_app_update_info(abi, edition=("tv" if is_tv_req else edition))
            return self.send_json(200, {**info, "server_time": int(time.time())})

        # CLIENT: Mobile-only broadcast notifications (strictly empty for Android TV)
        if path == "/api/v1/notifications":
            qs = urllib.parse.parse_qs(parsed.query)
            is_tv = is_tv_client_request(qs, self.headers)
            tier = str((qs.get("tier") or ["all"])[0] or "all").strip().lower()
            now_ts = int(time.time())
            items = [] if is_tv else filter_mobile_notifications(_load_broadcast_notifications(), tier=tier, is_tv=False, now=now_ts, limit=10)
            return self.send_json(200, {
                "success": True,
                "edition": "tv" if is_tv else "mobile",
                "server_time": now_ts,
                "notifications": items,
            })

        # Free Cloudflare WARP WireGuard profile provisioning for app startup
        if path == "/api/v1/warp":
            wc = get_or_register_warp_profile()
            if wc:
                return self.send_json(200, {"status": "success", "warp_config": wc})
            return self.send_json(503, {
                "status": "error",
                "message_fa": "امکان ایجاد پروفایل Cloudflare WARP در سرور وجود ندارد."
            })

        # Direct APK Download (dedicated /download/tv for Android TV, /download for mobile)
        if path in ["/download", "/downloads", "/download/tv", "/downloads/tv", "/AsanVPN.apk", "/apk"] or path.startswith("/download/") or path.startswith("/downloads/"):
            qs = urllib.parse.parse_qs(parsed.query)
            abi = qs.get("abi", [None])[0]
            ua = self.headers.get("User-Agent", "")
            x_ed = (self.headers.get("X-Asan-Edition") or "").strip().lower()
            if path in ["/download/tv", "/downloads/tv"] or path.startswith("/download/tv/") or path.startswith("/downloads/tv/"):
                edition = "tv"
                is_tv = True
                if not abi:
                    sub = path.removeprefix("/download/tv").removeprefix("/downloads/tv").strip("/")
                    abi = sub or None
                if abi and abi.strip().lower() == "tv":
                    abi = None
            else:
                default_ed = "tv" if ("AsanVPN-TV" in ua or "-TV" in ua or x_ed == "tv" or (abi or "").strip().lower() == "tv") else "mobile"
                edition = qs.get("edition", [default_ed])[0]
                is_tv = str(edition or "mobile").strip().lower() in ("tv", "androidtv", "android-tv") or "AsanVPN-TV" in ua or "-TV" in ua or x_ed == "tv"
                if (abi or "").strip().lower() == "tv":
                    abi = None
                if not abi:
                    if path.startswith("/download/"):
                        abi = path.removeprefix("/download/").strip("/")
                    elif path.startswith("/downloads/"):
                        abi = path.removeprefix("/downloads/").strip("/")

            abi_norm = (abi or "").strip()
            valid_abis = ("", "universal", "arm64-v8a", "arm64", "armeabi-v7a", "armeabi", "armv7")
            safe_direct_apk = os.path.basename(abi_norm) if (abi_norm and abi_norm == os.path.basename(abi_norm) and abi_norm.endswith(".apk") and (("AsanVPN-TV" in abi_norm or "-tv-" in abi_norm.lower()) == is_tv)) else None

            if (
                not is_tv
                and not safe_direct_apk
                and ua.strip() == "AsanVPN-Updater"
                and "edition" not in qs
                and not x_ed
            ):
                return self.send_json(400, {
                    "success": False,
                    "error": "Un-editioned updater probe rejected; retry using explicit edition downloadUrl"
                })

            if abi_norm.lower() not in valid_abis and not (safe_direct_apk and os.path.exists(os.path.join("/opt/asanvpn", safe_direct_apk))):
                return self.send_json(400, {"success": False, "error": f"Invalid ABI or mismatched APK parameter: {abi_norm}"})

            update_info = get_app_update_info(abi, edition=edition)
            ver_name = update_info.get("versionName") or APP_VERSION

            apk_path = None
            filename = f"AsanVPN-TV-v{ver_name}-universal.apk" if is_tv else f"AsanVPN-v{ver_name}-universal.apk"

            if safe_direct_apk and os.path.exists(os.path.join("/opt/asanvpn", safe_direct_apk)):
                apk_path = os.path.join("/opt/asanvpn", safe_direct_apk)
                filename = safe_direct_apk
            elif abi_norm.lower() in ("arm64-v8a", "arm64"):
                cands = (
                    [
                        f"/opt/asanvpn/AsanVPN-TV-v{ver_name}-arm64-v8a.apk",
                        "/opt/asanvpn/app-tv-arm64-v8a-release.apk",
                        "/opt/asanvpn/AsanVPN-TV-arm64-v8a.apk",
                    ] if is_tv else [
                        f"/opt/asanvpn/AsanVPN-v{ver_name}-arm64-v8a.apk",
                        "/opt/asanvpn/app-mobile-arm64-v8a-release.apk",
                        "/opt/asanvpn/AsanVPN-arm64-v8a.apk",
                        "/opt/asanvpn/asanvpn-arm64.apk",
                    ]
                )
                for cand in cands:
                    if os.path.exists(cand):
                        apk_path = cand
                        filename = f"AsanVPN-TV-v{ver_name}-arm64-v8a.apk" if is_tv else f"AsanVPN-v{ver_name}-arm64-v8a.apk"
                        break
            elif abi_norm.lower() in ("armeabi-v7a", "armeabi", "armv7"):
                cands = (
                    [
                        f"/opt/asanvpn/AsanVPN-TV-v{ver_name}-armeabi-v7a.apk",
                        "/opt/asanvpn/app-tv-armeabi-v7a-release.apk",
                        "/opt/asanvpn/AsanVPN-TV-armeabi-v7a.apk",
                    ] if is_tv else [
                        f"/opt/asanvpn/AsanVPN-v{ver_name}-armeabi-v7a.apk",
                        "/opt/asanvpn/app-mobile-armeabi-v7a-release.apk",
                        "/opt/asanvpn/AsanVPN-armeabi-v7a.apk",
                    ]
                )
                for cand in cands:
                    if os.path.exists(cand):
                        apk_path = cand
                        filename = f"AsanVPN-TV-v{ver_name}-armeabi-v7a.apk" if is_tv else f"AsanVPN-v{ver_name}-armeabi-v7a.apk"
                        break

            if not apk_path:
                univ_cands = (
                    [
                        f"AsanVPN-TV-v{ver_name}-universal.apk",
                        "app-tv-universal-release.apk",
                        "AsanVPN-TV-universal.apk",
                        "AsanVPN-TV.apk",
                    ] if is_tv else [
                        f"AsanVPN-v{ver_name}-universal.apk",
                        "app-mobile-universal-release.apk",
                        "AsanVPN-universal.apk",
                        "AsanVPN.apk",
                        "AsanVPN-latest.apk",
                        "asanvpn.apk",
                        f"AsanVPN-v{ver_name}-arm64-v8a.apk",
                        "AsanVPN-arm64-v8a.apk",
                    ]
                )
                for candidate_name in univ_cands:
                    p = os.path.join("/opt/asanvpn", candidate_name)
                    if os.path.exists(p):
                        apk_path = p
                        filename = f"AsanVPN-TV-v{ver_name}-universal.apk" if is_tv else f"AsanVPN-v{ver_name}-universal.apk"
                        break

            if apk_path and os.path.exists(apk_path):
                file_size = os.path.getsize(apk_path)
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.android.package-archive")
                self.send_header("Content-Length", str(file_size))
                self.send_header("Content-Disposition", f'attachment; filename="{filename}"')
                self.send_header("X-Asan-Edition", "tv" if is_tv else "mobile")
                self.send_header("Vary", "User-Agent, X-Asan-Edition")
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Cache-Control", "no-cache, no-store, must-revalidate")
                self.send_header("Pragma", "no-cache")
                self.send_header("Expires", "0")
                self.send_cors_headers()
                self.end_headers()
                if self.command != "HEAD":
                    with open(apk_path, "rb") as f:
                        while chunk := f.read(131072):
                            self.wfile.write(chunk)
                    try:
                        self.wfile.flush()
                    except Exception:
                        pass
                return
            else:
                gh_fallback_apk = f"AsanVPN-TV-v{ver_name}-universal.apk" if is_tv else f"AsanVPN-v{ver_name}-universal.apk"
                self.send_response(302)
                self.send_header("Location", f"https://github.com/armanpier/AsanVPN/releases/download/v{ver_name}/{gh_fallback_apk}")
                self.send_header("Cache-Control", "no-cache, no-store, must-revalidate")
                self.send_cors_headers()
                self.end_headers()
                return

        # ADMIN: Get App Update Configuration
        if path == "/api/v1/admin/config/update":
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            qs = urllib.parse.parse_qs(parsed.query)
            abi = qs.get("abi", [None])[0]
            info = get_app_update_info(abi)
            return self.send_json(200, {"success": True, "config": info})

        # ADMIN: Get single user
        if path == "/api/v1/admin/user":
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            qs = urllib.parse.parse_qs(parsed.query)
            pin = qs.get("pin", [""])[0].strip()
            raw = db.get(pin)
            if raw:
                try:
                    return self.send_json(200, {"success": True, "user": _format_admin_user_with_links(pin, json.loads(raw))})
                except Exception:
                    pass
            return self.send_json(404, {"error": "User not found", "message": "کاربر یافت نشد."})

        # ADMIN: Get all users
        if path == "/api/v1/admin/users":
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            users = db.get_all_users()
            for u_it in users:
                u_pin_i = str(u_it.get("pin") or "").strip()
                if u_pin_i.isdigit():
                    raw_i = db.get(u_pin_i)
                    if raw_i:
                        try:
                            full_i = json.loads(raw_i)
                            u_it["sub_url"] = build_user_sub_url(u_pin_i, full_i, persist=True)
                            u_it["ios_url"] = f"{IOS_PUBLIC_BASE_URL}/ios?pin={u_pin_i}"
                        except Exception:
                            pass
            return self.send_json(200, {
                "total": len(users),
                "users": users
            })

        # ADMIN: List mobile broadcast notifications
        if path == "/api/v1/admin/notifications":
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            return self.send_json(200, {
                "success": True,
                "notifications": _load_broadcast_notifications(),
            })

        # ADMIN: Inspect Privacy-Safe Telemetry Logs & Panel Health
        if path == "/api/v1/admin/telemetry/logs":
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            qs = urllib.parse.parse_qs(parsed.query)
            limit = max(1, min(200, safe_int(qs.get("limit", [50])[0], 50)))
            try:
                raw_logs = db.get("__TELEMETRY_LOGS__")
                reports = json.loads(raw_logs) if raw_logs else []
                if not isinstance(reports, list):
                    reports = []
            except Exception:
                reports = []
            return self.send_json(200, {
                "success": True,
                "telemetry_config": get_telemetry_config(),
                "panel_health": get_panel_health_snapshot(),
                "total": len(reports),
                "reports": list(reversed(reports[-limit:])),
            })

        # ADMIN: Get panels
        if path == "/api/v1/admin/panels":
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            panels_json = db.get("__CONFIG_PANELS__")
            panels = json.loads(panels_json) if panels_json else DEFAULT_INITIAL_PANELS
            return self.send_json(200, {
                "panels": panels,
                "panels_version": get_panels_version(),
                "coverage": get_panel_coverage_snapshot(),
            })

        # ADMIN: Download / Export Full System Backup
        if path in ["/api/v1/admin/backup/download", "/api/v1/admin/backup/export", "/api/v1/admin/backup"]:
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            all_kv = db.get_all_kv()
            timestamp_str = time.strftime("%Y-%m-%d_%H-%M-%S")
            backup_payload = {
                "_asanvpn_meta": {
                    "version": "2.0",
                    "backup_time": int(time.time()),
                    "backup_date": time.strftime("%Y-%m-%d %H:%M:%S UTC", time.gmtime()),
                    "server_ip": "85.202.207.115",
                    "key_count": len(all_kv)
                },
                "kv_data": all_kv
            }
            raw_bytes = json.dumps(backup_payload, ensure_ascii=False, indent=2).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw_bytes)))
            self.send_header("Content-Disposition", f'attachment; filename="asanvpn-backup-{timestamp_str}.json"')
            self.send_cors_headers()
            self.end_headers()
            self.wfile.write(raw_bytes)
            try:
                self.wfile.flush()
            except Exception:
                pass
            return

        # ADMIN: Remote Users from Panel
        if path == "/api/v1/admin/panels/remote_users":
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            qs = urllib.parse.parse_qs(parsed.query)
            target_pid = qs.get("panel_id", [""])[0].strip()
            panels_json = db.get("__CONFIG_PANELS__")
            panels = json.loads(panels_json) if panels_json else DEFAULT_INITIAL_PANELS
            target_panel = next((p for p in panels if p.get("id") == target_pid), None)
            remote_users = []
            if target_panel:
                p_type = target_panel.get("type", "").lower()
                p_url = target_panel.get("url", "")
                p_key = target_panel.get("apiKey", "")
                p_sub = target_panel.get("subBaseUrl", "")
                p_auth = target_panel.get("authType", "apiKey")
                p_user = target_panel.get("username", "")
                p_pass = target_panel.get("password", "")

                if is_guard_protocol_type(p_type):
                    g_url, g_headers, g_sub, _ = get_guard_panel_connection(panel=target_panel)
                    remote_users = fetch_goguard_remote_users(g_url, p_key, g_sub, panel_type=p_type, auth_headers=g_headers)
                elif (p_auth == "userPass" or (p_user and p_pass)) and ("pasarguard" in p_type or "marzban" in p_type):
                    remote_users = fetch_pasarguard_remote_users(p_url, p_user, p_pass, p_sub)
                elif "3x" in p_type or p_type == "3xui":
                    xui_db_path = "/etc/x-ui/x-ui.db"
                    if os.path.exists(xui_db_path):
                        try:
                            with sqlite3.connect(xui_db_path, timeout=5) as conn:
                                cur = conn.cursor()
                                traffic_map = {}
                                cur.execute("SELECT email, up, down, total, expiry_time, enable FROM client_traffics")
                                for em, up, down, tot, exp_ms, en in cur.fetchall():
                                    if em:
                                        traffic_map[em.lower()] = {
                                            "used": (up or 0) + (down or 0),
                                            "total": tot or 0,
                                            "expire": (exp_ms // 1000) if (exp_ms and exp_ms > 0) else 0,
                                            "enable": bool(en)
                                        }
                                cur.execute("SELECT id, settings FROM inbounds")
                                for inb_id, inb_settings_raw in cur.fetchall():
                                    if inb_settings_raw:
                                        try:
                                            inb_cfg = json.loads(inb_settings_raw)
                                            for c in inb_cfg.get("clients", []):
                                                c_email = c.get("email", "")
                                                c_sub_id = c.get("subId") or c.get("id") or ""
                                                sub_link = p_sub.replace("{subId}", c_sub_id) if (p_sub and "{subId}" in p_sub) else f"https://85.202.207.115:2016/xx11fs28c0ea3gr5/{c_sub_id}"
                                                t_info = traffic_map.get(c_email.lower(), {})
                                                d_limit = t_info.get("total") or int(c.get("totalGB", 0) or 0)
                                                u_traf = t_info.get("used", 0)
                                                c_exp = t_info.get("expire") or (int(c.get("expiryTime", 0)) // 1000 if c.get("expiryTime") else 0)
                                                remote_users.append({
                                                    "name": c_email,
                                                    "username": c_email,
                                                    "subUrl": sub_link,
                                                    "data_limit": d_limit,
                                                    "used_traffic": u_traf,
                                                    "expire": c_exp,
                                                    "status": "active" if c.get("enable", True) else "disabled",
                                                    "panelType": "3xui"
                                                })
                                        except Exception:
                                            pass
                        except Exception as e:
                            logging.warning(f"Error reading 3X-UI remote users: {e}")
                elif "pasarguard" in p_type and p_key:
                    try:
                        req = urllib.request.Request(f"{p_url.rstrip('/')}/api/users", headers={"User-Agent": "Mozilla/5.0", "Authorization": f"ApiKey {p_key}", "X-API-KEY": p_key})
                        with urllib.request.urlopen(req, timeout=7, context=INSECURE_SSL_CTX) as res:
                            if res.status == 200:
                                u_data = json.loads(res.read().decode("utf-8"))
                                for u in u_data.get("users", []):
                                    uname = u.get("username", "")
                                    s_url = u.get("subscription_url") or ""
                                    if s_url and s_url.startswith("/") and p_sub:
                                        s_url = p_sub.rstrip("/") + s_url
                                    remote_users.append({
                                        "name": uname,
                                        "username": uname,
                                        "subUrl": s_url,
                                        "panelType": "pasarguard"
                                    })
                    except Exception as e:
                        logging.warning(f"Error reading PasarGuard remote users with API key: {e}")

            return self.send_json(200, {"success": True, "users": remote_users})

        # ADMIN: Get current password
        if path == "/api/v1/admin/password":
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            pwd = db.get("__ADMIN_CUSTOM_PASSWORD__") or ADMIN_PASSWORD
            return self.send_json(200, {"password": pwd})

        self.send_json(404, {"error": "Not Found", "path": path})

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        body = self.read_json_body()

        # ADMIN: Logout (clears HttpOnly auth cookie)
        if path == "/api/v1/admin/logout":
            payload = json.dumps({"success": True, "message": "خروج با موفقیت انجام شد."}, ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(payload)))
            self.send_header("Set-Cookie", "asan_edge_auth=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0")
            self.send_cors_headers()
            self.end_headers()
            self.wfile.write(payload)
            return

        # ADMIN: Login
        if path == "/api/v1/admin/login":
            forwarded = self.headers.get("X-Forwarded-For") or ""
            cf_ip = self.headers.get("CF-Connecting-IP") or ""
            ar_ip = self.headers.get("AR-Real-IP") or ""
            client_ip = cf_ip or ar_ip or (forwarded.split(",")[0].strip() if forwarded else "") or self.client_address[0]
            admin_ip_key = f"admin_ip:{client_ip}"

            # Rate limit check for admin brute-force protection
            is_locked, rem_sec = check_rate_limit(admin_ip_key, "")
            if is_locked:
                return self.send_json(429, {
                    "success": False,
                    "error": f"تعداد تلاش‌های ناموفق ورود بیش از ۵ بار بوده است. لطفاً {max(1, rem_sec // 60)} دقیقه دیگر تلاش کنید.",
                    "retry_after_seconds": rem_sec
                })

            input_token = str(body.get("token") or body.get("password") or self.headers.get("X-Admin-Token") or "").strip()
            stored_custom = db.get("__ADMIN_CUSTOM_PASSWORD__")
            expected_pwd = (stored_custom.strip() if (stored_custom and stored_custom.strip()) else ADMIN_PASSWORD.strip())

            is_valid = bool(input_token) and hmac.compare_digest(input_token, expected_pwd)
            if is_valid:
                clear_rate_limit(admin_ip_key, "")
                payload = json.dumps({
                    "success": True,
                    "message": "ورود با موفقیت انجام شد.",
                    "token": input_token
                }, ensure_ascii=False).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(payload)))
                self.send_header("Set-Cookie", f"asan_edge_auth={input_token}; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000")
                self.send_cors_headers()
                self.end_headers()
                self.wfile.write(payload)
                try:
                    self.wfile.flush()
                except Exception:
                    pass
                return
            else:
                locked, rem_sec, rem_attempts = record_failed_attempt(admin_ip_key, "")
                if locked:
                    return self.send_json(429, {
                        "success": False,
                        "error": "تعداد تلاش‌های ناموفق ورود بیش از حد مجاز بوده است. دسترسی مدیریت به مدت ۳۰ دقیقه مسدود شد.",
                        "retry_after_seconds": 1800
                    })
                return self.send_json(401, {
                    "success": False,
                    "error": f"رمز عبور وارد شده نادرست است. ({rem_attempts} فرصت باقی مانده)"
                })

        # Check Admin Auth for all admin endpoints
        if path.startswith("/api/v1/admin/"):
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})

            # ADMIN: Extend User
            if path == "/api/v1/admin/extend":
                pin = str(body.get("pin", "")).strip()
                days = int(body.get("days", 30))
                traffic_gb = float(body.get("traffic_gb", 0))
                raw_user = db.get(pin)
                if not raw_user:
                    return self.send_json(404, {"error": "User not found", "message": "کاربر یافت نشد."})
                try:
                    user = json.loads(raw_user)
                    now = int(time.time())
                    current_exp = user.get("expires_at")
                    if current_exp and current_exp > now:
                        new_exp = current_exp + (days * 86400)
                    else:
                        new_exp = now + (days * 86400)
                    user["expires_at"] = new_exp
                    user["active"] = True

                    traffic_bytes_to_add = int(round(traffic_gb * (1024**3)))
                    current_total = int(user.get("traffic_total_bytes", 0) or 0)
                    current_rem = int(user.get("traffic_remaining_bytes", 0) or 0)
                    set_unlimited = bool(body.get("set_unlimited", False))
                    if set_unlimited or (current_total == 0 and current_rem < 0):
                        user["traffic_total_bytes"] = 0
                        user["traffic_remaining_bytes"] = -1
                    elif traffic_gb > 0:
                        user["traffic_total_bytes"] = current_total + traffic_bytes_to_add
                        user["traffic_remaining_bytes"] = max(0, current_rem) + traffic_bytes_to_add
                    # When traffic_gb <= 0 on a finite-quota user (e.g. quick "extend 30 days"), preserve existing quota.

                    user["panel_usage_snapshots"] = {}
                    user["updated_at"] = now
                    try:
                        user = sync_user_to_panels(user)
                    except Exception as sync_ext_err:
                        logging.warning(f"Error syncing user to panels on extend: {sync_ext_err}")
                    db.put(pin, json.dumps(user, ensure_ascii=False), sync_3xui=True)
                    return self.send_json(200, {
                        "status": "success",
                        "pin": pin,
                        "new_expires_at": user["expires_at"],
                        "traffic_total_bytes": user["traffic_total_bytes"],
                        "traffic_remaining_bytes": user["traffic_remaining_bytes"]
                    })
                except Exception as e:
                    return self.send_json(500, {"error": str(e)})

            # ADMIN: Add/Edit User
            if path in ["/api/v1/admin/user", "/api/v1/admin/create", "/api/v1/admin/update"]:
                # Idempotency check for bot retries (never mint duplicate PINs for same order/test claim)
                req_idem = str(body.get("idempotency_key") or "").strip()
                if req_idem and path in ["/api/v1/admin/user", "/api/v1/admin/create"]:
                    for existing_u in db.get_all_full_users():
                        if str(existing_u.get("idempotency_key") or "").strip() == req_idem:
                            return self.send_json(200, {
                                "success": True,
                                "status": "idempotent",
                                "user": existing_u,
                                "message": "کاربر از قبل برای این سفارش ثبت شده است."
                            })

                pin = str(body.get("pin", "")).strip()
                if not pin:
                    pin = generate_secure_10digit_pin(lambda p: db.get(p) is not None)
                    body["pin"] = pin
                if not is_valid_pin_format(pin):
                    return self.send_json(400, {"error": "Invalid PIN", "message": "کد اشتراک باید ۱۰ رقم (یا ۸ رقم برای کدهای قدیمی) باشد."})

                raw_existing = db.get(pin)
                user_record = {}
                if raw_existing:
                    try:
                        user_record = json.loads(raw_existing)
                    except Exception:
                        user_record = {}

                has_explicit_panel_ids = "panel_ids" in body and isinstance(body.get("panel_ids"), list)
                reset_override = bool(body.get("reset_panel_override")) or (body.get("custom_panel_override") is False)

                # Merge body onto user_record
                incoming_name = str(body.get("name") or "").strip()
                if incoming_name and is_foreign_shadow_name(incoming_name, pin):
                    return self.send_json(400, {
                        "error": "Invalid shadow username",
                        "message": "نام کاربر نمی‌تواند شناسه سیستمی یا پین کاربر دیگری باشد."
                    })
                is_new_record = not bool(user_record)
                preserved_name = str(user_record.get("name") or "").strip() if not is_new_record else ""

                _allowed_user_fields = {
                    "pin", "active", "expires_at", "traffic_total_bytes", "traffic_remaining_bytes",
                    "max_devices", "panel_ids", "panel_type", "comment", "telegram_id",
                    "subscription_tier", "tier", "custom_panel_override", "idempotency_key",
                    "goguard_services", "solidlayer_services", "source", "days", "traffic_gb",
                    "upstream_sub_url", "upstream_sub_urls", "device_id", "devices",
                }
                for k, v in body.items():
                    if k in ("reset_panel_override", "name") or k not in _allowed_user_fields:
                        continue
                    if v is not None:
                        user_record[k] = v

                # Track explicit admin disable vs automated quota exhaustion
                if "active" in body and body.get("active") is False:
                    user_record["manually_disabled"] = True
                    user_record["disabled_reason"] = str(body.get("disabled_reason") or "manual_admin")
                elif "active" in body and body.get("active") is True:
                    user_record["manually_disabled"] = False
                    user_record.pop("disabled_reason", None)

                if is_new_record:
                    req_source = str(body.get("source") or "").strip().lower()
                    if not req_source:
                        if body.get("telegram_id") or incoming_name.lower().startswith(("telegram", "test tg", "test_tg")):
                            req_source = "telegram"
                        else:
                            req_source = "admin"
                    user_record["name"] = build_canonical_username(pin, incoming_name, source=req_source)
                else:
                    # Option A: u.name is immutable after creation so editing grandfathered legacy users never fails
                    user_record["name"] = preserved_name or build_canonical_username(pin, incoming_name, source="admin")

                # Normalize subscription tier and resolve panel_ids (respecting manual per-user overrides!)
                raw_tier = str(user_record.get("subscription_tier") or "normal").lower()
                user_record["subscription_tier"] = raw_tier if raw_tier in ("vip", "unlimited") else "normal"
                panels_raw_cfg = db.get("__CONFIG_PANELS__")
                try:
                    cfg_panels = json.loads(panels_raw_cfg) if panels_raw_cfg else list(DEFAULT_INITIAL_PANELS)
                except Exception:
                    cfg_panels = list(DEFAULT_INITIAL_PANELS)
                valid_cfg_ids = {p["id"] for p in cfg_panels if p.get("id")}

                if reset_override:
                    user_record["custom_panel_override"] = False
                    user_record["panel_ids"] = get_effective_panel_ids_for_user(user_record, cfg_panels)
                elif has_explicit_panel_ids:
                    chosen_panel_ids = [pid for pid in dict.fromkeys(body.get("panel_ids") or []) if pid in valid_cfg_ids]
                    user_record["panel_ids"] = chosen_panel_ids
                    user_record["custom_panel_override"] = True
                else:
                    user_record["panel_ids"] = get_effective_panel_ids_for_user(user_record, cfg_panels)

                now = int(time.time())
                user_record["updated_at"] = now
                days_val = body.get("days")
                if days_val is not None and str(days_val).strip() != "":
                    try:
                        d_num = int(days_val)
                        if d_num > 0:
                            user_record["expires_at"] = now + (d_num * 86400)
                        elif d_num == 0:
                            user_record["expires_at"] = now - 3600 # Expired
                    except Exception:
                        pass
                elif not user_record.get("expires_at"):
                    user_record["expires_at"] = now + (30 * 86400)

                traffic_gb_val = body.get("traffic_gb")
                if user_record.get("subscription_tier") == "unlimited":
                    # Any subscription in 'unlimited' tier always uses zero/unlimited quota on panels
                    user_record["traffic_total_bytes"] = 0
                    user_record["traffic_remaining_bytes"] = -1
                    if body.get("active") is not False:
                        user_record["active"] = True
                    user_record["panel_usage_snapshots"] = {}
                elif traffic_gb_val is not None and str(traffic_gb_val).strip() != "":
                    try:
                        t_gb = float(traffic_gb_val)
                        if t_gb > 0:
                            t_bytes = int(round(t_gb * (1024**3)))
                            old_total = int(user_record.get("traffic_total_bytes", 0) or 0)
                            old_rem = int(user_record.get("traffic_remaining_bytes", 0) or 0)
                            used_est = max(0, old_total - old_rem) if old_total > 0 else 0
                            user_record["traffic_total_bytes"] = t_bytes
                            user_record["traffic_remaining_bytes"] = max(0, t_bytes - used_est)
                            if user_record["traffic_remaining_bytes"] > 0 and body.get("active") is not False:
                                user_record["active"] = True
                        else:
                            user_record["traffic_total_bytes"] = 0
                            user_record["traffic_remaining_bytes"] = -1
                            if body.get("active") is not False:
                                user_record["active"] = True
                        user_record["panel_usage_snapshots"] = {}
                    except Exception:
                        pass
                elif "traffic_total_bytes" not in user_record:
                    user_record["traffic_total_bytes"] = 0
                    user_record["traffic_remaining_bytes"] = -1

                if not user_record.get("created_at"):
                    user_record["created_at"] = now
                if "active" not in user_record:
                    user_record["active"] = True
                if user_record.get("traffic_total_bytes", 0) > 0 and int(user_record.get("traffic_remaining_bytes", 0) or 0) == 0:
                    user_record["active"] = False
                    user_record["disabled_reason"] = user_record.get("disabled_reason") or "quota_exhausted"
                # Only reset panel_usage_snapshots when traffic_gb or unlimited tier actually changed (lines above).

                # Synchronize user across assigned panels (Option 1: create remote accounts ONLY on brand-new user creation)
                try:
                    allow_panel_create = bool(is_new_record or path == "/api/v1/admin/create")
                    user_record = sync_user_to_panels(user_record, allow_create=allow_panel_create)
                except Exception as sync_e:
                    logging.warning(f"Error during user panel sync: {sync_e}")

                db.put(pin, json.dumps(user_record, ensure_ascii=False))
                db.dump_to_backup_file()
                return self.send_json(200, {
                    "success": True,
                    "status": "created" if path == "/api/v1/admin/create" else "success",
                    "user": user_record,
                    "message": "کاربر با موفقیت ثبت و با پنل‌ها همگام شد."
                })

                # ADMIN: Delete User (POST)
            if path == "/api/v1/admin/delete":
                pin = str(body.get("pin", "")).strip()
                if not pin:
                    return self.send_json(400, {"error": "Missing PIN"})
                self._delete_user_by_pin(pin)
                return self.send_json(200, {"status": "success", "message": f"کاربر {pin} با موفقیت از سرور و تمامی پنل‌ها حذف شد."})

            # ADMIN: Save Panels (Supports single panel update/add OR bulk list update)
            if path in ["/api/v1/admin/panels", "/api/v1/admin/panels/save"]:
                panels_raw = db.get("__CONFIG_PANELS__")
                try:
                    existing_panels = json.loads(panels_raw) if panels_raw else list(DEFAULT_INITIAL_PANELS)
                except Exception:
                    existing_panels = list(DEFAULT_INITIAL_PANELS)

                # Case A: Bulk list of panels
                if "panels" in body and isinstance(body.get("panels"), list):
                    new_panels = body["panels"]
                    if not new_panels and not body.get("allow_empty"):
                        return self.send_json(400, {"error": "Refusing to overwrite panels with empty list."})
                    db.put("__CONFIG_PANELS__", json.dumps(new_panels, ensure_ascii=False))
                    new_ver = bump_panels_version()
                    db.dump_to_backup_file()
                    threading.Thread(target=lambda: audit_and_heal_panel_coverage(panels=new_panels, attempt_heal=True, trigger_alert=True), daemon=True).start()
                    return self.send_json(200, {"success": True, "panels_version": new_ver, "message": "لیست پنل‌ها با موفقیت ذخیره گردید."})

                # Case B: Single panel save / edit (Sent from dashboard panel modal)
                target_id = body.get("id") or ""
                p_name = str(body.get("name", "")).strip()
                p_type = str(body.get("type", "3xui")).strip().lower()
                p_auth = str(body.get("authType", "apiKey")).strip()
                p_url = normalize_panel_url(str(body.get("url", "")))
                p_api_key = str(body.get("apiKey", "")).strip()
                p_user = str(body.get("username", "")).strip()
                p_pass = str(body.get("password", "")).strip()
                p_sub_base = str(body.get("subBaseUrl", "")).strip()
                p_priority = int(body.get("priority", 1) or 1)
                p_auto_sync = bool(body.get("autoSync", True))
                p_normal_enabled = bool(body.get("normalEnabled", True))
                p_vip_enabled = bool(body.get("vipEnabled", False))
                p_unlimited_enabled = bool(body.get("unlimitedEnabled", False))
                has_goguard_services = "goguardServices" in body and isinstance(body.get("goguardServices"), list)
                svc_default = [4] if p_type == "solidlayer" else [1]
                p_goguard_services = normalize_goguard_service_ids(body.get("goguardServices"), default_ids=svc_default) if has_goguard_services else None
                p_goguard_labels = body.get("goguardServiceLabels") if isinstance(body.get("goguardServiceLabels"), dict) else None
                p_service_id = safe_int(body.get("serviceId"), 0) if "serviceId" in body else None

                if not p_name or not p_url:
                    return self.send_json(400, {"error": "Missing required fields", "message": "نام و آدرس پنل الزامی هستند."})

                matched = False
                saved_panel = None
                for i, p in enumerate(existing_panels):
                    if target_id and p.get("id") == target_id:
                        existing_panels[i]["name"] = p_name
                        existing_panels[i]["type"] = p_type
                        existing_panels[i]["authType"] = p_auth
                        existing_panels[i]["url"] = p_url
                        existing_panels[i]["apiKey"] = p_api_key
                        existing_panels[i]["username"] = p_user
                        existing_panels[i]["password"] = p_pass
                        existing_panels[i]["subBaseUrl"] = p_sub_base
                        existing_panels[i]["priority"] = p_priority
                        existing_panels[i]["autoSync"] = p_auto_sync
                        existing_panels[i]["normalEnabled"] = p_normal_enabled
                        existing_panels[i]["vipEnabled"] = p_vip_enabled
                        existing_panels[i]["unlimitedEnabled"] = p_unlimited_enabled
                        if p_goguard_services is not None:
                            existing_panels[i]["goguardServices"] = p_goguard_services
                        if p_goguard_labels is not None:
                            existing_panels[i]["goguardServiceLabels"] = p_goguard_labels
                        if p_service_id is not None and p_service_id > 0:
                            existing_panels[i]["serviceId"] = p_service_id
                        saved_panel = existing_panels[i]
                        matched = True
                        break

                if not matched:
                    new_id = target_id or f"panel_{p_type}_{int(time.time())}"
                    saved_panel = {
                        "id": new_id,
                        "name": p_name,
                        "type": p_type,
                        "authType": p_auth,
                        "url": p_url,
                        "apiKey": p_api_key,
                        "username": p_user,
                        "password": p_pass,
                        "subBaseUrl": p_sub_base,
                        "priority": p_priority,
                        "autoSync": p_auto_sync,
                        "normalEnabled": p_normal_enabled,
                        "vipEnabled": p_vip_enabled,
                        "unlimitedEnabled": p_unlimited_enabled,
                        "goguardServices": p_goguard_services if p_goguard_services is not None else ([4] if p_type == "solidlayer" else [1]),
                        "goguardServiceLabels": p_goguard_labels or ({"4": "Full"} if p_type == "solidlayer" else {}),
                        "userCount": 0,
                        "createdAt": int(time.time()),
                        "lastSync": None,
                        "lastSyncStatus": None,
                        "lastSyncMessage": None
                    }
                    if p_service_id is not None and p_service_id > 0:
                        saved_panel["serviceId"] = p_service_id
                    existing_panels.append(saved_panel)

                db.put("__CONFIG_PANELS__", json.dumps(existing_panels, ensure_ascii=False))
                new_ver = bump_panels_version()
                # Immediately update panel_priority & panel_name inside all users' cached_nodes so priorities shift in <10ms
                try:
                    prio_by_id = {p["id"]: int(p.get("priority", 1)) for p in existing_panels if p.get("id")}
                    name_by_id = {p["id"]: p.get("name", "") for p in existing_panels if p.get("id")}
                    for u_obj in db.get_all_full_users():
                        u_pin = str(u_obj.get("pin") or "").strip()
                        c_nodes = u_obj.get("cached_nodes") or []
                        if not u_pin or not c_nodes:
                            continue
                        node_updated = False
                        for cn in c_nodes:
                            cn_pid = cn.get("panel_id")
                            if cn_pid in prio_by_id:
                                if cn.get("panel_priority") != prio_by_id[cn_pid] or cn.get("panel_name") != name_by_id[cn_pid]:
                                    cn["panel_priority"] = prio_by_id[cn_pid]
                                    cn["panel_name"] = name_by_id[cn_pid]
                                    node_updated = True
                        if node_updated:
                            c_nodes.sort(key=lambda n: int(n.get("panel_priority", 99)))
                            u_obj["cached_nodes"] = c_nodes
                            db.put(u_pin, json.dumps(u_obj, ensure_ascii=False))
                except Exception as prio_upd_e:
                    logging.warning(f"Immediate priority propagation error: {prio_upd_e}")
                db.dump_to_backup_file()
                # Apply GoGuard/SolidLayer service filter batch-immediately + refresh all cached_nodes in background
                def apply_panel_update_bg():
                    try:
                        if saved_panel and is_guard_protocol_type(saved_panel.get("type")) and p_goguard_services is not None:
                            gg_url, gg_headers, _, _ = get_guard_panel_connection(panel=saved_panel)
                            gg_pid = saved_panel.get("id")
                            affected_usernames = []
                            for u_obj in db.get_all_full_users():
                                eff_pids = get_effective_panel_ids_for_user(u_obj, existing_panels)
                                if gg_pid in eff_pids:
                                    u_map = (u_obj.get("remote_panel_mappings") or {}).get(gg_pid) or {}
                                    uname = str(u_map.get("username") or "").strip()
                                    if uname:
                                        affected_usernames.append(uname)
                            for uname_chunk in _chunk_list(affected_usernames, 10):
                                batch_payload = json.dumps({"usernames": uname_chunk, "services": p_goguard_services}).encode("utf-8")
                                req_batch = urllib.request.Request(
                                    f"{gg_url}/api/subscriptions",
                                    data=batch_payload,
                                    headers=gg_headers,
                                    method="PUT"
                                )
                                with urllib.request.urlopen(req_batch, timeout=12, context=INSECURE_SSL_CTX) as br:
                                    logging.info(f"[{saved_panel.get('type')}] Batch updated services={p_goguard_services} for {len(uname_chunk)} users (status={br.status})")
                    except Exception as gg_be:
                        logging.warning(f"[Guard/SolidLayer] Batch service push warning: {gg_be}")
                    run_traffic_sync_cycle()
                    try:
                        audit_and_heal_panel_coverage(panels=existing_panels, attempt_heal=True, trigger_alert=True)
                    except Exception as audit_bg_e:
                        logging.warning(f"[PanelAudit] BG audit after panel save error: {audit_bg_e}")
                try:
                    threading.Thread(target=apply_panel_update_bg, daemon=True).start()
                except Exception as te:
                    logging.warning(f"Failed to spawn background sync after panel update: {te}")
                return self.send_json(200, {
                    "success": True,
                    "panel": saved_panel,
                    "panels_version": new_ver,
                    "message": "مشخصات پنل با موفقیت ذخیره گردید."
                })

            # ADMIN: List live GoGuard / SolidLayer services
            if path == "/api/v1/admin/panels/goguard_services":
                target_pid = str(body.get("panel_id") or "").strip()
                g_type = str(body.get("type") or "").strip().lower()
                g_url = str(body.get("url") or "").strip()
                g_key = str(body.get("apiKey") or "").strip()
                g_user = str(body.get("username") or "").strip()
                g_pass = str(body.get("password") or "").strip()
                g_auth = str(body.get("authType") or "").strip()
                if target_pid:
                    panels_raw = db.get("__CONFIG_PANELS__")
                    cfg_p = json.loads(panels_raw) if panels_raw else list(DEFAULT_INITIAL_PANELS)
                    matched_p = next((p for p in cfg_p if p.get("id") == target_pid), None)
                    if matched_p:
                        g_type = g_type or str(matched_p.get("type") or "goguard").lower()
                        g_url = g_url or (matched_p.get("url") or "")
                        g_key = g_key or (matched_p.get("apiKey") or "")
                        g_user = g_user or (matched_p.get("username") or "")
                        g_pass = g_pass or (matched_p.get("password") or "")
                        g_auth = g_auth or (matched_p.get("authType") or "apiKey")
                try:
                    c_url, c_headers, _, c_type = get_guard_panel_connection(
                        panel_url=g_url,
                        api_key=g_key,
                        panel_type=g_type or "goguard",
                        username=g_user,
                        password=g_pass,
                        auth_type=g_auth,
                    )
                    services = fetch_goguard_services(c_url, auth_headers=c_headers, panel_type=c_type)
                    return self.send_json(200, {"success": True, "services": services})
                except Exception as ge:
                    return self.send_json(502, {"success": False, "error": str(ge), "message": f"خطا در دریافت سرویس‌ها: {ge}"})

            # ADMIN: Delete Panel
            if path in ["/api/v1/admin/panels/delete", "/api/v1/admin/panel/delete"]:
                target_id = body.get("id") or body.get("panel_id")
                if not target_id:
                    return self.send_json(400, {"error": "Missing panel id"})
                panels_raw = db.get("__CONFIG_PANELS__")
                existing_panels = json.loads(panels_raw) if panels_raw else []
                new_panels = [p for p in existing_panels if p.get("id") != target_id]
                db.put("__CONFIG_PANELS__", json.dumps(new_panels, ensure_ascii=False))
                new_ver = bump_panels_version()
                db.dump_to_backup_file()
                return self.send_json(200, {"success": True, "panels_version": new_ver, "message": "پنل مورد نظر با موفقیت حذف گردید."})

            # ADMIN: Repair missing panel mappings & nodes universally
            if path == "/api/v1/admin/panels/repair":
                target_pid = str(body.get("panel_id") or "").strip() or None
                try:
                    cov = audit_and_heal_panel_coverage(
                        target_panel_id=target_pid,
                        attempt_heal=True,
                        trigger_alert=True,
                    )
                    return self.send_json(200, {
                        "success": True,
                        "coverage": cov,
                        "panels_version": get_panels_version(),
                        "message": f"بررسی و ترمیم انجام شد ({cov.get('healed_count', 0)} مورد ترمیم شد).",
                    })
                except Exception as rep_e:
                    logging.warning(f"[PanelRepair] Repair error: {rep_e}")
                    return self.send_json(500, {"success": False, "error": str(rep_e)})

            # ADMIN: Backup Restore / Import
            if path in ["/api/v1/admin/backup/restore", "/api/v1/admin/backup/import"]:
                if not body:
                    return self.send_json(400, {"error": "Empty backup payload"})
                kv_data = body.get("kv_data") if (isinstance(body, dict) and "kv_data" in body) else body
                if not isinstance(kv_data, dict):
                    return self.send_json(400, {"error": "Invalid backup format. Expected key-value dictionary."})
                db.import_from_dict(kv_data)
                db.dump_to_backup_file()
                # Also ensure all users in DB are synced to panels (full records, never stripped summaries!)
                try:
                    for u_obj in db.get_all_full_users():
                        u_pin = u_obj.get("pin")
                        if u_pin:
                            synced_u = sync_user_to_panels(u_obj)
                            db.put(u_pin, json.dumps(synced_u, ensure_ascii=False), sync_3xui=True)
                except Exception as sync_all_err:
                    logging.warning(f"Error syncing users across panels: {sync_all_err}")

                threading.Thread(target=run_traffic_sync_cycle, daemon=True).start()
                return self.send_json(200, {
                    "success": True,
                    "restored_keys": len(kv_data),
                    "message": f"بکاپ با موفقیت بازیابی شد ({len(kv_data)} رکورد بروزرسانی گردید)."
                })

            # ADMIN: Test Panel Latency & Auth
            if path == "/api/v1/admin/panels/test":
                p_id = body.get("panel_id") or body.get("id") or ""
                p_url = body.get("url", "").strip()
                p_type = body.get("type", "").lower()
                p_auth = body.get("authType", "apiKey")
                p_key = body.get("apiKey", "")
                p_user = body.get("username", "").strip()
                p_pass = body.get("password", "").strip()

                if (not p_url or (not p_key and not (p_user and p_pass))) and p_id:
                    panels_json = db.get("__CONFIG_PANELS__")
                    if panels_json:
                        try:
                            for p in json.loads(panels_json):
                                if p.get("id") == p_id:
                                    p_url = p.get("url", "").strip()
                                    p_type = p.get("type", "").lower()
                                    p_auth = p.get("authType", "apiKey")
                                    p_key = p.get("apiKey", "")
                                    p_user = p.get("username", "").strip()
                                    p_pass = p.get("password", "").strip()
                                    break
                        except Exception:
                            pass

                p_url = normalize_panel_url(p_url)
                start_t = time.time()
                try:
                    headers = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AsanVPN/1.0"}
                    if (p_auth == "userPass" or (p_user and p_pass)) and ("pasarguard" in p_type or "marzban" in p_type):
                        tok = get_panel_jwt_token(p_url, p_user, p_pass, force_refresh=True)
                        if not tok:
                            return self.send_json(200, {"ok": False, "error": "احراز هویت ناموفق بود (نام کاربری یا رمز عبور اشتباه است)", "message": "خطا در لاگین به پنل"})
                        headers["Authorization"] = f"Bearer {tok}"
                        req = urllib.request.Request(f"{p_url.rstrip('/')}/api/users", headers=headers)
                        with urllib.request.urlopen(req, timeout=7, context=INSECURE_SSL_CTX) as res:
                            elapsed = int((time.time() - start_t) * 1000)
                            u_data = json.loads(res.read().decode("utf-8"))
                            cnt = len(u_data.get("users", [])) if isinstance(u_data, dict) else len(u_data)
                            return self.send_json(200, {
                                "ok": True,
                                "latency": elapsed,
                                "message": f"اتصال و لاگین موفق با اکانت {p_user} ({elapsed}ms - {cnt} کاربر در پنل)"
                            })
                    elif p_type == "pasarguard":
                        headers["Authorization"] = f"ApiKey {p_key}"
                        headers["X-API-KEY"] = p_key
                        req = urllib.request.Request(f"{p_url.rstrip('/')}/api/users", headers=headers)
                    elif is_guard_protocol_type(p_type):
                        _, gg_headers, _, _ = get_guard_panel_connection(
                            panel_url=p_url,
                            api_key=p_key,
                            panel_type=p_type,
                            username=p_user,
                            password=p_pass,
                            auth_type=p_auth,
                        )
                        if not gg_headers.get("X-API-Key") and not gg_headers.get("Authorization"):
                            return self.send_json(200, {"ok": False, "error": "احراز هویت ناموفق بود (کلید API یا نام کاربری/رمز نامعتبر)", "message": "خطا در احراز هویت پنل"})
                        req = urllib.request.Request(f"{p_url.rstrip('/')}/api/subscriptions?limit=1", headers=gg_headers)
                        with urllib.request.urlopen(req, timeout=7, context=INSECURE_SSL_CTX) as res:
                            elapsed = int((time.time() - start_t) * 1000)
                            g_data = json.loads(res.read().decode("utf-8"))
                            g_total = g_data.get("total", len(g_data.get("items", []))) if isinstance(g_data, dict) else 0
                            return self.send_json(200, {
                                "ok": True,
                                "latency": elapsed,
                                "message": f"اتصال موفق به پنل ({elapsed}ms - {g_total} اشتراک)"
                            })
                    elif p_type == "rebecca":
                        rb_panel = {"url": p_url, "apiKey": p_key, "username": p_user, "password": p_pass, "authType": p_auth}
                        rb_headers = get_rebecca_auth_headers(rb_panel)
                        if not rb_headers.get("Authorization"):
                            return self.send_json(200, {"ok": False, "error": "کلید API پنل Rebecca (rk_...) یا نام کاربری/رمز الزامی است", "message": "خطا در احراز هویت پنل"})
                        req = urllib.request.Request(f"{p_url.rstrip('/')}/api/users?offset=0&limit=1", headers=rb_headers)
                        with urllib.request.urlopen(req, timeout=8, context=INSECURE_SSL_CTX) as res:
                            elapsed = int((time.time() - start_t) * 1000)
                            r_data = json.loads(res.read().decode("utf-8"))
                            r_total = r_data.get("total", len(r_data.get("users", []))) if isinstance(r_data, dict) else 0
                            svcs = fetch_rebecca_services(rb_panel)
                            svc_txt = ", ".join(f"{s.get('name')} (#{s.get('id')})" for s in svcs[:3]) or "نامشخص"
                            return self.send_json(200, {
                                "ok": True,
                                "latency": elapsed,
                                "services": svcs,
                                "message": f"اتصال موفق به پنل Rebecca ({elapsed}ms - {r_total} کاربر - سرویس: {svc_txt})"
                            })
                    elif p_type == "3xui" or "3x" in p_type:
                        xui_db = "/etc/x-ui/x-ui.db"
                        if os.path.exists(xui_db):
                            return self.send_json(200, {"ok": True, "latency": 1, "message": "اتصال محلی ۳X-UI فعال است (1ms)"})
                        req = urllib.request.Request(p_url, headers=headers)
                    else:
                        req = urllib.request.Request(p_url, headers=headers)
                    with urllib.request.urlopen(req, timeout=7, context=INSECURE_SSL_CTX) as res:
                        elapsed = int((time.time() - start_t) * 1000)
                        return self.send_json(200, {"ok": True, "latency": elapsed, "message": f"اتصال موفق ({elapsed}ms)"})
                except Exception as e:
                    return self.send_json(200, {"ok": False, "error": str(e), "message": f"خطا در اتصال: {e}"})

            # ADMIN: Clear lockout for single user
            if path in ["/api/v1/admin/clear_lockout", "/api/v1/admin/reset_device"]:
                pin = str(body.get("pin", "")).strip()
                raw_user = db.get(pin)
                if raw_user:
                    try:
                        u = json.loads(raw_user)
                        old_dev = u.get("device_id")
                        old_devs = list(u.get("devices") or [])
                        u["device_id"] = None
                        u["devices"] = []
                        u["lockout_cleared"] = True
                        u["lockout_cleared_at"] = int(time.time())
                        if old_dev:
                            clear_rate_limit(dev_key=f"dev:{old_dev}")
                        for od in old_devs:
                            if od:
                                clear_rate_limit(dev_key=f"dev:{od}")
                        db.put(pin, json.dumps(u, ensure_ascii=False))
                        return self.send_json(200, {"success": True, "message": f"قفل دستگاه برای کاربر {pin} باز شد."})
                    except Exception as e:
                        return self.send_json(500, {"error": str(e)})
                return self.send_json(404, {"error": "User not found"})

            # ADMIN: Clear single or all lockouts (ALWAYS using full records, never stripped get_all_users!)
            if path in ["/api/v1/admin/clear_all_lockouts", "/api/v1/admin/unlock_rate_limit"]:
                req_pin = str(body.get("pin") or "").strip()
                if path == "/api/v1/admin/unlock_rate_limit" and req_pin:
                    raw_u = db.get(req_pin)
                    if not raw_u:
                        return self.send_json(404, {"success": False, "error": "کاربر یافت نشد."})
                    u = json.loads(raw_u)
                    old_dev = u.get("device_id")
                    old_devs = list(u.get("devices") or [])
                    u["lockout_cleared"] = True
                    u["lockout_cleared_at"] = int(time.time())
                    u["updated_at"] = int(time.time())
                    if old_dev:
                        clear_rate_limit(dev_key=f"dev:{old_dev}")
                    for od in old_devs:
                        if od:
                            clear_rate_limit(dev_key=f"dev:{od}")
                    db.put(req_pin, json.dumps(u, ensure_ascii=False))
                    return self.send_json(200, {"success": True, "message": f"قفل موقت ۳۰ دقیقه‌ای برای پین {req_pin} برطرف شد."})

                users = db.get_all_full_users()
                count = 0
                now_ts = int(time.time())
                for u in users:
                    pin = u.get("pin")
                    if pin:
                        old_dev = u.get("device_id")
                        old_devs = list(u.get("devices") or [])
                        u["device_id"] = None
                        u["devices"] = []
                        u["lockout_cleared"] = True
                        u["lockout_cleared_at"] = now_ts
                        u["updated_at"] = now_ts
                        if old_dev:
                            clear_rate_limit(dev_key=f"dev:{old_dev}")
                        for od in old_devs:
                            if od:
                                clear_rate_limit(dev_key=f"dev:{od}")
                        db.put(pin, json.dumps(u, ensure_ascii=False))
                        count += 1
                clear_rate_limit(clear_all=True)
                return self.send_json(200, {"success": True, "message": f"قفل دستگاه {count} کاربر باز شد."})

            # ADMIN: Change Password
            if path in ["/api/v1/admin/password", "/api/v1/admin/change_password"]:
                current_pwd = str(body.get("currentPassword") or body.get("current_password") or "").strip()
                new_pwd = str(body.get("newPassword") or body.get("new_password") or body.get("password") or "").strip()
                if current_pwd:
                    stored_custom = db.get("__ADMIN_CUSTOM_PASSWORD__")
                    expected_pwd = (stored_custom.strip() if (stored_custom and stored_custom.strip()) else ADMIN_PASSWORD.strip())
                    if not hmac.compare_digest(current_pwd, expected_pwd):
                        return self.send_json(403, {"error": "رمز عبور فعلی نادرست است.", "message": "رمز عبور فعلی نادرست است."})
                if not new_pwd or len(new_pwd) < 6:
                    return self.send_json(400, {"error": "Invalid password", "message": "رمز عبور جدید باید حداقل ۶ نویسه باشد."})
                db.put("__ADMIN_CUSTOM_PASSWORD__", new_pwd)
                db.dump_to_backup_file()
                return self.send_json(200, {"success": True, "message": "رمز عبور با موفقیت به‌روزرسانی شد."})

            # ADMIN: Sync Panels (Manual trigger)
            if path in ["/api/v1/admin/sync_panels", "/api/v1/admin/panels/sync"]:
                if not _SYNC_PANELS_LOCK.acquire(blocking=False):
                    return self.send_json(409, {
                        "success": False,
                        "message": "همگام‌سازی پنل‌ها هم‌اکنون در حال اجراست. لطفاً چند ثانیه صبر کنید."
                    })
                try:
                    p_id = body.get("id") or body.get("panel_id") or ""
                    auto_import_native = bool(body.get("import_unknown", False))
                    panels_json = db.get("__CONFIG_PANELS__")
                    panels = json.loads(panels_json) if panels_json else list(DEFAULT_INITIAL_PANELS)
                    target_panels = [p for p in panels if p.get("id") == p_id] if p_id else panels

                    total_users = 0
                    added_users = 0
                    updated_users = 0
                    skipped_shadow = 0
                    skipped_unknown = 0

                    # Map existing Arvan users
                    existing_users = db.get_all_full_users()
                    user_by_pin = {str(u.get("pin")): u for u in existing_users if u.get("pin")}

                    # Fetch users from each panel and synchronize credits
                    for p in target_panels:
                        p_pid = p.get("id")
                        p_type = p.get("type", "").lower()
                        p_url = p.get("url", "")
                        p_key = p.get("apiKey", "")
                        p_sub = p.get("subBaseUrl", "")

                        rem_users = []
                        sync_error_msg = None
                        try:
                            if is_guard_protocol_type(p_type):
                                g_url, g_headers, g_sub, _ = get_guard_panel_connection(panel=p)
                                raw_gg = fetch_goguard_raw_items(g_url, raise_on_error=True, auth_headers=g_headers)
                                rem_users = []
                                for it in raw_gg:
                                    uname = it.get("username") or ""
                                    sub_link = it.get("subscription_link") or ""
                                    if sub_link and sub_link.startswith("/") and g_sub:
                                        sub_link = g_sub.rstrip("/") + sub_link
                                    elif not sub_link and it.get("access_key") and g_sub:
                                        sub_link = f"{g_sub.rstrip('/')}/access/{it['access_key']}"
                                    is_enabled = pqs.parse_goguard_enabled(it)
                                    rem_users.append({
                                        "name": uname,
                                        "username": uname,
                                        "subUrl": sub_link,
                                        "data_limit": int(it.get("limit_usage") or 0),
                                        "used_traffic": int(it.get("total_usage") or 0),
                                        "expire": int(it.get("limit_expire") or 0),
                                        "note": it.get("note") or "",
                                        "enabled": is_enabled,
                                        "status": "active" if is_enabled else "disabled",
                                        "panelType": p_type,
                                    })
                            elif "pasarguard" in p_type or "marzban" in p_type:
                                rem_users = fetch_pasarguard_remote_users(p, raise_on_error=True)
                            elif p_type == "rebecca":
                                rem_users = fetch_rebecca_remote_users(p, raise_on_error=True)
                            elif "3x" in p_type or p_type == "3xui":
                                xui_db_path = "/etc/x-ui/x-ui.db"
                                if os.path.exists(xui_db_path):
                                    with sqlite3.connect(xui_db_path, timeout=5) as conn:
                                        cur = conn.cursor()
                                        traffic_map = {}
                                        cur.execute("SELECT email, up, down, total, expiry_time, enable FROM client_traffics")
                                        for em, up, down, tot, exp_ms, en in cur.fetchall():
                                            if em:
                                                traffic_map[em.lower()] = {
                                                    "used": (up or 0) + (down or 0),
                                                    "total": tot or 0,
                                                    "expire": (exp_ms // 1000) if (exp_ms and exp_ms > 0) else 0,
                                                    "enable": bool(en)
                                                }
                                        cur.execute("SELECT id, settings FROM inbounds")
                                        for inb_id, inb_settings_raw in cur.fetchall():
                                            if inb_settings_raw:
                                                try:
                                                    inb_cfg = json.loads(inb_settings_raw)
                                                    for c in inb_cfg.get("clients", []):
                                                        c_email = (c.get("email") or "").strip()
                                                        if not c_email:
                                                            continue
                                                        c_sub_id = c.get("subId") or c.get("id") or ""
                                                        sub_link = p_sub.replace("{subId}", c_sub_id) if (p_sub and "{subId}" in p_sub) else f"https://85.202.207.115:2016/xx11fs28c0ea3gr5/{c_sub_id}"
                                                        t_info = traffic_map.get(c_email.lower(), {})
                                                        d_limit = t_info.get("total") or int(c.get("totalGB", 0) or 0)
                                                        u_traf = t_info.get("used", 0)
                                                        c_exp = t_info.get("expire") or (int(c.get("expiryTime", 0)) // 1000 if c.get("expiryTime") else 0)
                                                        rem_users.append({
                                                            "name": c_email,
                                                            "username": c_email,
                                                            "subId": c_sub_id,
                                                            "subUrl": sub_link,
                                                            "comment": c.get("comment") or "",
                                                            "data_limit": d_limit,
                                                            "used_traffic": u_traf,
                                                            "expire": c_exp,
                                                            "status": "active" if c.get("enable", True) else "disabled",
                                                            "panelType": "3xui"
                                                        })
                                                except Exception:
                                                    pass
                        except Exception as p_sync_e:
                            sync_error_msg = str(p_sync_e)
                            logging.warning(f"Panel sync error for {p_pid}: {p_sync_e}")

                        if sync_error_msg:
                            p["lastSync"] = int(time.time())
                            p["lastSyncStatus"] = "error"
                            p["lastSyncMessage"] = f"خطا در همگام‌سازی: {sync_error_msg}"
                            continue

                        # Always deduplicate remote users per panel (e.g. 3X-UI multi-inbound duplicates)
                        rem_users = dedupe_remote_users(rem_users)

                        p["userCount"] = len(rem_users)
                        p["lastSync"] = int(time.time())
                        p["lastSyncStatus"] = "success"
                        p["lastSyncMessage"] = f"همگام‌سازی موفق ({len(rem_users)} کاربر)"
                        total_users += len(rem_users)

                        # Match or (when explicitly opted in for genuine native users) import each remote user
                        for ru in rem_users:
                            r_uname = (ru.get("username") or ru.get("name") or "").strip()
                            r_note = (ru.get("note") or "").strip()
                            r_limit = int(ru.get("data_limit") or 0)
                            r_expire = int(ru.get("expire") or 0)
                            r_used = int(ru.get("used_traffic") or 0)

                            matched_arvan_user = match_remote_user_to_arvan(ru, p_pid, user_by_pin)

                            if matched_arvan_user:
                                changed = False
                                if r_limit > 0 and "traffic_total_bytes" not in matched_arvan_user:
                                    matched_arvan_user["traffic_total_bytes"] = r_limit
                                    changed = True
                                if r_expire > 1000000000 and not matched_arvan_user.get("expires_at"):
                                    matched_arvan_user["expires_at"] = r_expire
                                    changed = True
                                if r_used > 0:
                                    t_tot = matched_arvan_user.get("traffic_total_bytes", 0) or 0
                                    if t_tot > 0:
                                        matched_arvan_user["traffic_remaining_bytes"] = max(0, t_tot - r_used)
                                        changed = True

                                # Link panel mapping if missing so future syncs match in Tier 1
                                maps = matched_arvan_user.get("remote_panel_mappings")
                                if not isinstance(maps, dict):
                                    maps = {}
                                    matched_arvan_user["remote_panel_mappings"] = maps
                                if p_pid not in maps and r_uname:
                                    maps[p_pid] = {
                                        "username": r_uname,
                                        "subUrl": ru.get("subUrl") or "",
                                        "panelType": p_type
                                    }
                                    changed = True

                                m_pin = matched_arvan_user.get("pin")
                                if changed and m_pin:
                                    updated_users += 1
                                    db.put(m_pin, json.dumps(matched_arvan_user, ensure_ascii=False))
                            else:
                                # NEVER auto-create Arvan users from AsanVPN shadow usernames (*_xxxxxx, user_xxxxxx, etc.)
                                if is_shadow_panel_username(r_uname, f"{ru.get('comment') or ''} {r_note}"):
                                    skipped_shadow += 1
                                    continue
                                if not auto_import_native:
                                    skipped_unknown += 1
                                    continue

                                explicit_pins = [p_cand for p_cand in re.findall(r'(?<!\d)(\d{8,10})(?!\d)', f"{r_note} {r_uname}") if p_cand not in user_by_pin]
                                new_pin = explicit_pins[0] if explicit_pins else generate_secure_10digit_pin(lambda p_chk: db.get(p_chk) is not None)
                                new_u = {
                                    "pin": new_pin,
                                    "name": r_uname,
                                    "created_at": int(time.time()),
                                    "expires_at": r_expire if r_expire > 1000000000 else int(time.time()) + (30 * 86400),
                                    "traffic_total_bytes": r_limit,
                                    "traffic_remaining_bytes": max(0, r_limit - r_used) if r_limit > 0 else -1,
                                    "active": ru.get("status") != "disabled",
                                    "panel_ids": [p_pid],
                                    "remote_panel_mappings": {
                                        p_pid: {
                                            "username": r_uname,
                                            "subUrl": ru.get("subUrl") or "",
                                            "panelType": p_type
                                        }
                                    }
                                }
                                user_by_pin[new_pin] = new_u
                                db.put(new_pin, json.dumps(new_u, ensure_ascii=False))
                                added_users += 1

                    db.put("__CONFIG_PANELS__", json.dumps(panels, ensure_ascii=False))
                    db.dump_to_backup_file()

                    # Dispatch full uniform cross-panel push in dedicated background thread for sub-second HTTP response
                    # If syncing a SolidLayer/Rebecca panel (or explicit provision_missing), auto-create missing accounts
                    provision_missing = bool(body.get("provision_missing", False))
                    solidlayer_pids = [
                        p.get("id") for p in target_panels
                        if p.get("id") and str(p.get("type") or "").lower() == "solidlayer"
                    ]
                    rebecca_pids = [
                        p.get("id") for p in target_panels
                        if p.get("id") and str(p.get("type") or "").lower() == "rebecca"
                    ]
                    pasarguard_pids = [
                        p.get("id") for p in target_panels
                        if p.get("id") and ("pasarguard" in str(p.get("type") or "").lower() or "marzban" in str(p.get("type") or "").lower())
                    ]
                    def run_full_cross_push():
                        c_cnt = 0
                        for u_pin in list(user_by_pin.keys()):
                            fresh_raw = db.get(u_pin)
                            if not fresh_raw:
                                continue
                            u_obj = json.loads(fresh_raw)
                            pre_ts = u_obj.get("updated_at")
                            if is_foreign_shadow_name(u_obj.get("name") or "", u_pin):
                                logging.warning(f"[SyncPanels] Skipping cross-sync for foreign shadow record {u_pin} ({u_obj.get('name')})")
                                continue
                            try:
                                eff_pids = get_effective_panel_ids_for_user(u_obj, panels)
                                u_maps = u_obj.get("remote_panel_mappings") or {}
                                u_dmaps = u_obj.get("disabled_panel_mappings") or {}
                                need_sl_create = any(
                                    spid in eff_pids and spid not in u_maps and spid not in u_dmaps
                                    for spid in solidlayer_pids
                                )
                                need_rb_create = any(
                                    rpid not in u_maps and not (u_dmaps.get(rpid) or {}).get("username")
                                    for rpid in rebecca_pids
                                )
                                need_pg_create = any(
                                    pgpid in eff_pids and pgpid not in u_maps and not (u_dmaps.get(pgpid) or {}).get("username")
                                    for pgpid in pasarguard_pids
                                )
                                allow_c = provision_missing or need_sl_create or need_rb_create or need_pg_create
                                if p_id and ((solidlayer_pids and p_id in solidlayer_pids) or (rebecca_pids and p_id in rebecca_pids) or (pasarguard_pids and p_id in pasarguard_pids)) and not provision_missing:
                                    synced_u = sync_user_to_panels(u_obj, target_panel_ids=[p_id], allow_create=allow_c)
                                else:
                                    synced_u = sync_user_to_panels(u_obj, allow_create=allow_c)
                                check_raw = db.get(u_pin)
                                if check_raw and json.loads(check_raw).get("updated_at") == pre_ts:
                                    db.put(u_pin, json.dumps(synced_u, ensure_ascii=False), sync_3xui=True)
                                c_cnt += 1
                            except Exception as s_err:
                                logging.warning(f"Background cross-sync error for {u_pin}: {s_err}")
                        run_traffic_sync_cycle()
                        logging.info(f"[SyncPanels] Finished background cross-sync for {c_cnt} users.")

                    threading.Thread(target=run_full_cross_push, daemon=True).start()

                    return self.send_json(200, {
                        "success": True,
                        "total": total_users,
                        "totalAdded": added_users,
                        "totalUpdated": updated_users,
                        "skippedShadow": skipped_shadow,
                        "skippedUnknown": skipped_unknown,
                        "crossSynced": len(user_by_pin),
                        "message": "همگام‌سازی پنل‌ها با موفقیت انجام شد و به‌روزرسانی اعتبارات در پس‌زمینه آغاز گردید."
                    })
                finally:
                    _SYNC_PANELS_LOCK.release()

            # ADMIN: Publish mobile-only broadcast notification
            if path == "/api/v1/admin/notifications":
                try:
                    notif = create_broadcast_notification(
                        title=body.get("title", ""),
                        body=body.get("body", ""),
                        target_tier=body.get("target_tier", "all"),
                        expires_hours=body.get("expires_hours", 72),
                    )
                except ValueError as ve:
                    return self.send_json(400, {"success": False, "error": str(ve)})
                return self.send_json(200, {
                    "success": True,
                    "message": "اعلان همگانی برای کاربران موبایل ثبت شد.",
                    "notification": notif,
                })

            # ADMIN: Configure Sampling Telemetry
            if path == "/api/v1/admin/telemetry/config":
                cfg = get_telemetry_config()
                if "enabled" in body:
                    cfg["enabled"] = bool(body["enabled"])
                if "sample_percent" in body:
                    cfg["sample_percent"] = max(0, min(100, safe_int(body["sample_percent"], 25)))
                if "min_interval_sec" in body:
                    cfg["min_interval_sec"] = max(60, min(86400, safe_int(body["min_interval_sec"], 1800)))
                db.put("__CONFIG_TELEMETRY__", json.dumps(cfg, ensure_ascii=False))
                return self.send_json(200, {"success": True, "telemetry_config": cfg})

            # ADMIN: Update App Version & Force/Optional Settings
            if path in ["/api/v1/admin/config/update", "/api/v1/admin/app/version"]:
                existing_raw = db.get("__CONFIG_APP_UPDATE__")
                cfg = {}
                if existing_raw:
                    try:
                        cfg = json.loads(existing_raw)
                    except Exception:
                        cfg = {}
                if "versionName" in body and str(body["versionName"]).strip():
                    cfg["versionName"] = str(body["versionName"]).strip()
                if "versionCode" in body:
                    try:
                        cfg["versionCode"] = int(body["versionCode"])
                    except Exception:
                        pass
                if "forceUpdate" in body:
                    cfg["forceUpdate"] = bool(body["forceUpdate"])
                if "releaseNotes" in body and str(body["releaseNotes"]).strip():
                    cfg["releaseNotes"] = str(body["releaseNotes"]).strip()

                db.put("__CONFIG_APP_UPDATE__", json.dumps(cfg, ensure_ascii=False))
                updated_info = get_app_update_info()
                return self.send_json(200, {
                    "success": True,
                    "message": "تنظیمات نسخه و آپدیت با موفقیت ذخیره شد.",
                    "config": updated_info
                })

        # CLIENT: Lockout status check
        if path in ["/api/v1/check_lockout", "/api/v1/check-lockout"]:
            pin = str(body.get("pin", "")).strip()
            device_id = str(body.get("device_id", "")).strip()

            is_valid_sig, sig_err = verify_client_signature(pin, self.headers)
            if not is_valid_sig:
                return self.send_json(403, {
                    "status": "forbidden",
                    "server_time": int(time.time()),
                    "message_fa": sig_err or "امضای امنیتی درخواست نامعتبر است."
                })

            forwarded = self.headers.get("X-Forwarded-For") or ""
            cf_ip = self.headers.get("CF-Connecting-IP") or ""
            ar_ip = self.headers.get("AR-Real-IP") or ""
            client_ip = cf_ip or ar_ip or (forwarded.split(",")[0].strip() if forwarded else "") or self.client_address[0]
            ip_subnet = get_ip_subnet(client_ip)
            ip_key = f"ip:{ip_subnet}" if ip_subnet else ""
            dev_key = f"dev:{device_id}" if device_id else ""
            is_locked, rem_sec = check_rate_limit(ip_key, dev_key)
            return self.send_json(200, {
                "status": "success",
                "locked": is_locked,
                "remaining_seconds": rem_sec if is_locked else 0,
                "message_fa": "حساب مسدود است." if is_locked else "حساب فعال است."
            })

        # CLIENT: Privacy-safe diagnostic telemetry upload (zero PIN/IP/UUID/raw-link stored)
        if path == "/api/v1/telemetry/logs":
            cohort_id = re.sub(r'[^a-fA-F0-9]', '', str(body.get("cohort_id") or ""))[:16]
            if not verify_telemetry_signature(cohort_id, self.headers, body):
                return self.send_json(403, {"status": "forbidden", "server_time": int(time.time()), "message_fa": "امضای امنیتی گزارش نامعتبر است."})
            t_cfg = get_telemetry_config()
            if not t_cfg.get("enabled", True):
                return self.send_json(200, {"status": "disabled", "telemetry_config": t_cfg})
            stored = sanitize_and_store_telemetry_report(body)
            return self.send_json(200, {
                "status": "ok",
                "stored_logs": len(stored.get("recent_logs") or []),
                "telemetry": t_cfg,
            })

        # CLIENT: Non-lockout lightweight session validity check
        if path == "/api/v1/session/check":
            pin = str(body.get("pin", "")).strip()
            device_id = str(body.get("device_id", "")).strip()
            user, devices, max_dev, now = self._evaluate_user_session(pin, device_id, record_brute_force=False)
            if user is None:
                return
            return self.send_json(200, {
                "status": "valid",
                "server_time": now,
                "panels_version": get_panels_version(),
                "user_info": self._build_user_info(pin, user, devices, max_dev, now),
                "telemetry": get_telemetry_config(),
            })

        # ADMIN: Rotate / revoke unified iPhone subscription URL without changing PIN or Android app
        if path == "/api/v1/admin/user/rotate_sub_token":
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            pin = str(body.get("pin") or "").strip()
            new_tok, new_url = rotate_user_sub_token(pin)
            if not new_tok:
                return self.send_json(404, {"success": False, "error": "کاربر یافت نشد."})
            return self.send_json(200, {
                "success": True,
                "pin": pin,
                "sub_url": new_url,
                "ios_url": f"{IOS_PUBLIC_BASE_URL}/ios?pin={pin}",
                "message": "لینک ساب‌اسکریپشن قبلی باطل شد و لینک جدید ساخته شد."
            })

        # iOS WEB APP: Lightweight PIN login (does NOT consume Android hardware device_id slot)
        if path == "/api/v1/ios/login":
            pin = str(body.get("pin", "")).strip()
            ip_key, _ = self._get_rate_limit_keys("ios_web")
            is_locked, rem_sec = check_rate_limit(ip_key, "")
            if is_locked:
                return self.send_json(429, {
                    "status": "locked",
                    "message_fa": f"تعداد تلاش‌های ناموفق زیاد بوده است. لطفاً {max(1, rem_sec // 60)} دقیقه دیگر تلاش کنید.",
                    "retry_after_seconds": rem_sec
                })
            if not pin or not pin.isdigit() or len(pin) not in (8, 10):
                record_failed_attempt(ip_key, "")
                return self.send_json(400, {
                    "status": "invalid",
                    "message_fa": "کد اشتراک باید ۸ یا ۱۰ رقم عددی باشد."
                })
            raw_user = db.get(pin)
            if not raw_user:
                record_failed_attempt(ip_key, "")
                return self.send_json(401, {
                    "status": "invalid",
                    "message_fa": "کد اشتراک وارد شده معتبر نیست."
                })
            clear_rate_limit(ip_key, "")
            user = json.loads(raw_user)
            now = int(time.time())
            user_tier = _normalize_subscription_tier(user)
            total_bytes = max(0, safe_int(user.get("traffic_total_bytes"), 0))
            rem_raw = user.get("traffic_remaining_bytes")
            is_unlimited = (user_tier == "unlimited") or (total_bytes <= 0) or (rem_raw is not None and safe_int(rem_raw, -1) < 0)
            rem_bytes = -1 if is_unlimited else max(0, safe_int(rem_raw, total_bytes))
            expire_ts = max(0, pqs.parse_epoch_seconds(user.get("expires_at")) or 0)
            days_left = max(0, (expire_ts - now) // 86400) if expire_ts > 0 else "نامحدود"
            is_expired = bool(expire_ts > 0 and expire_ts <= now)
            is_exhausted = (not is_unlimited) and (rem_bytes <= 0)
            is_active = bool(user.get("active", True)) and (not is_expired) and (not is_exhausted)

            sub_url = build_user_sub_url(pin, user, persist=True)
            _, sub_hdrs, _ = build_unified_subscription_payload(pin, user, raw_format=True)
            node_count = safe_int(sub_hdrs.get("X-Asan-Node-Count"), 0) if is_active else 0

            return self.send_json(200, {
                "status": "success",
                "server_time": now,
                "sub_url": sub_url,
                "ios_url": f"{IOS_PUBLIC_BASE_URL}/ios?pin={pin}",
                "user_info": {
                    "name": user.get("name") or "کاربر گرامی",
                    "tier": user_tier,
                    "active": is_active,
                    "expired": is_expired,
                    "exhausted": is_exhausted,
                    "days_left": days_left,
                    "expires_at": expire_ts,
                    "traffic_remaining_bytes": rem_bytes,
                    "traffic_total_bytes": 0 if is_unlimited else total_bytes,
                    "node_count": node_count,
                }
            })

        # CLIENT: Connect endpoint (< 2ms instant response)
        if path == "/api/v1/connect":
            pin = str(body.get("pin", "")).strip()
            device_id = str(body.get("device_id", "")).strip()
            record_bf = (self.headers.get("X-Session-Check") != "1")
            user, devices, max_dev, now = self._evaluate_user_session(pin, device_id, record_brute_force=record_bf)
            if user is None:
                return
            total_bytes = int(user.get("traffic_total_bytes", 0) or 0)

            # Strictly guarantee waterfall priority assignment and sorting based on LIVE __CONFIG_PANELS__
            panels_raw = db.get("__CONFIG_PANELS__")
            try:
                live_panels = json.loads(panels_raw) if panels_raw else DEFAULT_INITIAL_PANELS
            except Exception:
                live_panels = DEFAULT_INITIAL_PANELS

            nodes = user.get("cached_nodes") or []
            user_tier = _normalize_subscription_tier(user)
            user_panel_ids = get_effective_panel_ids_for_user(user, live_panels)
            cached_pids = {n.get("panel_id") for n in nodes if n.get("panel_id")}
            user_maps = user.get("remote_panel_mappings") or {}
            user_disabled_maps = user.get("disabled_panel_mappings") or {}
            gg_panel_active = any(
                p.get("id") == "panel_goguard_default" and p.get("autoSync") is not False
                for p in live_panels
            )
            solidlayer_pids = {
                p.get("id") for p in live_panels
                if p.get("id") and str(p.get("type") or "").lower() == "solidlayer" and p.get("autoSync") is not False
            }
            rebecca_pids = {
                p.get("id") for p in live_panels
                if p.get("id") and str(p.get("type") or "").lower() == "rebecca" and p.get("autoSync") is not False
            }
            missing_assigned = [
                pid for pid in user_panel_ids
                if pid != "panel_3xui_default" and (pid not in cached_pids or pid not in user_maps)
            ]
            need_gg_provision = (
                user_tier != "unlimited"
                and gg_panel_active
                and ("panel_goguard_default" not in cached_pids or "panel_goguard_default" not in user_maps)
            )
            need_sl_provision = bool(user.get("active", True)) and any(
                pid in solidlayer_pids and (pid not in user_maps or pid not in cached_pids) and pid not in user_disabled_maps
                for pid in user_panel_ids
            )
            need_rb_provision = bool(user.get("active", True)) and any(
                pid in rebecca_pids and (pid not in user_maps or pid not in cached_pids) and not (user_disabled_maps.get(pid) or {}).get("username")
                for pid in user_panel_ids
            )
            if list(user.get("panel_ids") or []) != list(user_panel_ids) or missing_assigned or need_gg_provision or need_sl_provision or need_rb_provision:
                try:
                    user["panel_ids"] = user_panel_ids
                    sync_targets = list(user_panel_ids)
                    if need_gg_provision and "panel_goguard_default" not in sync_targets:
                        sync_targets.append("panel_goguard_default")
                    user = sync_user_to_panels(user, target_panel_ids=sync_targets, allow_create=(need_gg_provision or need_sl_provision or need_rb_provision))
                    db.put(pin, json.dumps(user, ensure_ascii=False))
                except Exception as tier_sync_e:
                    logging.warning(f"On-demand panel sync error for {pin}: {tier_sync_e}")
                nodes = user.get("cached_nodes") or []

            panel_prio_map = {}
            panel_name_map = {}
            for p in live_panels:
                pid = p.get("id")
                if pid:
                    panel_prio_map[pid] = int(p.get("priority", 1))
                    panel_name_map[pid] = p.get("name")

            assigned_healthy_exists = any(
                (p_id in panel_prio_map and not is_panel_degraded(p_id, now))
                for p_id in (user_panel_ids or panel_prio_map.keys())
            )
            if assigned_healthy_exists:
                for p_id in list(panel_prio_map.keys()):
                    if is_panel_degraded(p_id, now):
                        panel_prio_map[p_id] = int(panel_prio_map[p_id]) + 10

            def get_node_live_info(n):
                pid = n.get("panel_id")
                raw_l = (n.get("raw_link") or "").lower()
                srv = (n.get("server") or "").lower()
                rem = (n.get("remark") or "").lower()
                p_name = (n.get("panel_name") or "").lower()

                if not pid or pid == "custom_panel" or pid not in panel_prio_map:
                    if any(k in raw_l for k in ["starzio.ir", "rebecca"]) or "rebecca" in p_name or "abrgozar" in p_name:
                        pid = "panel_rebecca_default"
                    elif any(k in raw_l for k in ["gridpointgo.com", "solidlayerco.com", "hyperlinklt.com", "hyperlinkbt.com"]) or "solidlayer" in p_name or "hyperlinklt" in srv or "hyperlinkbt" in srv:
                        pid = "panel_solidlayer_default"
                    elif any(k in raw_l for k in ["bertly.top", "erfjab.com", "fadaei.top", "sudopen.org"]) or "goguard" in p_name or "go guard" in p_name:
                        pid = "panel_goguard_default"
                    elif "85.202.207.115" in srv or "fastly" in rem or "3x" in p_name:
                        pid = "panel_3xui_default"
                    elif "94.183.166.44" in srv or "94.139.179.53" in srv or "farsistar" in raw_l or "apple" in p_name:
                        pid = "panel_pasarguard_applemarket"
                    elif "trafficfast" in raw_l or "darklink" in raw_l or "pasarguard" in p_name:
                        pid = "panel_pasarguard_default"
                    else:
                        pid = "panel_3xui_default"

                prio = panel_prio_map.get(pid, int(n.get("panel_priority", 2)))
                name = panel_name_map.get(pid, n.get("panel_name") or "سرور")
                return pid, name, prio

            # Only include 3X-UI live nodes IF 3X-UI is in user's assigned panel_ids (or if no restriction)
            should_include_3xui = (not user_panel_ids) or ("panel_3xui_default" in user_panel_ids)
            if should_include_3xui:
                try:
                    live_3xui = get_live_3xui_nodes_for_user(user)
                    if not live_3xui:
                        user = sync_user_to_panels(user, target_panel_ids=["panel_3xui_default"], allow_create=True)
                        db.put(pin, json.dumps(user, ensure_ascii=False))
                        live_3xui = get_live_3xui_nodes_for_user(user)
                    if live_3xui:
                        nodes = [n for n in nodes if n.get("panel_id") != "panel_3xui_default" and not ("85.202.207.115" in (n.get("server") or "") or "188.121.110.232" in (n.get("server") or ""))]
                        nodes = live_3xui + nodes
                except Exception as e3:
                    logging.warning(f"Error merging live 3X-UI nodes: {e3}")
            else:
                # User is NOT assigned 3X-UI; strip all 3X-UI nodes
                nodes = [n for n in nodes if n.get("panel_id") != "panel_3xui_default" and not ("85.202.207.115" in (n.get("server") or "") or "188.121.110.232" in (n.get("server") or ""))]

            for n in nodes:
                pid, pname, prio = get_node_live_info(n)
                n["panel_id"] = pid
                n["panel_name"] = pname
                n["panel_priority"] = prio

            # Strictly filter to user's assigned panels
            if user_panel_ids:
                nodes = [n for n in nodes if n.get("panel_id") in user_panel_ids]

            # If nodes empty (e.g. freshly created or panel assignment changed), sync on the fly!
            if not nodes:
                try:
                    user = sync_user_to_panels(user)
                    db.put(pin, json.dumps(user, ensure_ascii=False))
                    all_c = user.get("cached_nodes") or []
                    for n in all_c:
                        pid, pname, prio = get_node_live_info(n)
                        n["panel_id"] = pid
                        n["panel_name"] = pname
                        n["panel_priority"] = prio
                    if user_panel_ids:
                        nodes = [n for n in all_c if n.get("panel_id") in user_panel_ids]
                    else:
                        nodes = all_c
                except Exception as on_demand_e:
                    logging.warning(f"On-demand sync error for {pin}: {on_demand_e}")

            # Sort strictly by panel_priority (lowest number = top priority)
            nodes = sorted(nodes, key=lambda x: int(x.get("panel_priority", 99)))
            gemini_guard_nodes = build_gemini_guard_nodes_for_user(user, nodes, user_panel_ids)

            return self.send_json(200, {
                "status": "success",
                "server_time": now,
                "panels_version": get_panels_version(),
                "user_info": self._build_user_info(pin, user, devices, max_dev, now),
                "nodes": nodes,
                "gemini_guard_nodes": gemini_guard_nodes,
                "warp_config": get_or_register_warp_profile(),
                "telemetry": get_telemetry_config(),
            })

        self.send_json(404, {"error": "Not Found", "path": path})

    def _delete_user_by_pin(self, pin: str):
        raw_user = db.get(pin)
        u_del = None
        if raw_user:
            try:
                u_del = json.loads(raw_user)
            except Exception:
                pass
        try:
            delete_user_from_panels(pin, u_del)
        except Exception as e:
            logging.warning(f"Error during panel user deletion: {e}")
        db.delete(pin)

    def _get_rate_limit_keys(self, device_id: str):
        forwarded = self.headers.get("X-Forwarded-For") or ""
        cf_ip = self.headers.get("CF-Connecting-IP") or ""
        ar_ip = self.headers.get("AR-Real-IP") or ""
        client_ip = cf_ip or ar_ip or (forwarded.split(",")[0].strip() if forwarded else "") or self.client_address[0]
        ip_subnet = get_ip_subnet(client_ip)
        ip_key = f"ip:{ip_subnet}" if ip_subnet else ""
        dev_key = f"dev:{device_id}" if device_id else ""
        return ip_key, dev_key

    def _build_user_info(self, pin: str, user: dict, devices: list, max_dev: int, now: int) -> dict:
        total_raw = int(user.get("traffic_total_bytes", 0) or 0)
        days_left = max(0, (user["expires_at"] - now) // 86400) if user.get("expires_at") else "نامحدود"
        remaining_bytes = user.get("traffic_remaining_bytes")
        if remaining_bytes is None or (total_raw <= 0 and remaining_bytes == 0):
            remaining_bytes = -1
        total_bytes = user.get("traffic_total_bytes", 26843545600)
        return {
            "name": user.get("name") or "کاربر گرامی",
            "days_left": days_left,
            "traffic_remaining_bytes": remaining_bytes,
            "traffic_total_bytes": total_bytes,
            "max_devices": max_dev,
            "active_devices_count": len(devices),
            "subscription_tier": _normalize_subscription_tier(user),
            "support_phone": SUPPORT_PHONE,
            "support_telegram": SUPPORT_TELEGRAM,
            "is_admin": pin in ["22858950", "Arman4237340"],
        }

    def _evaluate_user_session(self, pin: str, device_id: str, record_brute_force: bool = True):
        is_valid_sig, sig_err = verify_client_signature(pin, self.headers)
        if not is_valid_sig:
            self.send_json(403, {
                "status": "forbidden",
                "server_time": int(time.time()),
                "message_fa": sig_err or "امضای امنیتی درخواست نامعتبر است.",
                "support_phone": SUPPORT_PHONE,
                "support_telegram": SUPPORT_TELEGRAM
            })
            return None, None, None, None

        ip_key, dev_key = self._get_rate_limit_keys(device_id)
        if record_brute_force:
            is_locked, rem_sec = check_rate_limit(ip_key, dev_key)
            if is_locked:
                self.send_json(429, {
                    "status": "rate_limited",
                    "message_fa": f"تعداد تلاش‌های ناموفق بیش از ۳ بار بوده است. لطفاً {max(1, rem_sec // 60)} دقیقه دیگر تلاش کنید.",
                    "retry_after_seconds": rem_sec,
                    "locked_until_timestamp": (int(time.time()) + rem_sec) * 1000,
                    "support_phone": SUPPORT_PHONE,
                    "support_telegram": SUPPORT_TELEGRAM
                })
                return None, None, None, None

        if not is_valid_pin_format(pin):
            if record_brute_force:
                locked, rem_sec, rem_attempts = record_failed_attempt(ip_key, dev_key)
                if locked:
                    self.send_json(429, {
                        "status": "rate_limited",
                        "message_fa": "تعداد تلاش‌های ناموفق به ۳ بار رسید. ورود به مدت ۳۰ دقیقه مسدود شد.",
                        "retry_after_seconds": 1800,
                        "locked_until_timestamp": (int(time.time()) + 1800) * 1000,
                        "support_phone": SUPPORT_PHONE,
                        "support_telegram": SUPPORT_TELEGRAM
                    })
                    return None, None, None, None
                self.send_json(403, {
                    "status": "invalid_pin",
                    "message_fa": f"کد اشتراک باید ۱۰ رقم (یا ۸ رقم برای کدهای قدیمی) باشد. ({rem_attempts} فرصت باقی مانده)",
                    "remaining_attempts": rem_attempts,
                    "support_phone": SUPPORT_PHONE,
                    "support_telegram": SUPPORT_TELEGRAM
                })
            else:
                self.send_json(403, {
                    "status": "invalid_pin",
                    "message_fa": "کد اشتراک یافت نشد یا معتبر نمی‌باشد.",
                    "support_phone": SUPPORT_PHONE,
                    "support_telegram": SUPPORT_TELEGRAM
                })
            return None, None, None, None

        raw_user = db.get(pin)
        if not raw_user:
            if record_brute_force:
                locked, rem_sec, rem_attempts = record_failed_attempt(ip_key, dev_key)
                if locked:
                    self.send_json(429, {
                        "status": "rate_limited",
                        "message_fa": "تعداد تلاش‌های ناموفق به ۳ بار رسید. ورود به مدت ۳۰ دقیقه مسدود شد.",
                        "retry_after_seconds": 1800,
                        "locked_until_timestamp": (int(time.time()) + 1800) * 1000,
                        "support_phone": SUPPORT_PHONE,
                        "support_telegram": SUPPORT_TELEGRAM
                    })
                    return None, None, None, None
                self.send_json(403, {
                    "status": "invalid_pin",
                    "message_fa": f"کد اشتراک یافت نشد یا معتبر نمی‌باشد. ({rem_attempts} فرصت باقی مانده)",
                    "remaining_attempts": rem_attempts,
                    "support_phone": SUPPORT_PHONE,
                    "support_telegram": SUPPORT_TELEGRAM
                })
            else:
                self.send_json(403, {
                    "status": "invalid_pin",
                    "message_fa": "کد اشتراک یافت نشد یا معتبر نمی‌باشد.",
                    "support_phone": SUPPORT_PHONE,
                    "support_telegram": SUPPORT_TELEGRAM
                })
            return None, None, None, None

        if record_brute_force:
            clear_rate_limit(ip_key, dev_key)

        user = json.loads(raw_user)
        now = int(time.time())

        if user.get("expires_at") and user["expires_at"] > 0 and user["expires_at"] < now:
            self.send_json(403, {
                "status": "expired",
                "message_fa": "مدت زمان (روزهای) اشتراک شما به پایان رسیده و اشتراک غیرفعال شده است. لطفاً برای خرید یا تمدید از ربات تلگرام اقدام کنید.",
                "support_phone": SUPPORT_PHONE,
                "support_telegram": SUPPORT_TELEGRAM
            })
            return None, None, None, None

        total_bytes = int(user.get("traffic_total_bytes", 0) or 0)
        rem_bytes = user.get("traffic_remaining_bytes")
        if total_bytes > 0 and rem_bytes is not None and rem_bytes != -1 and rem_bytes <= 0:
            self.send_json(403, {
                "status": "traffic_exhausted",
                "message_fa": "حجم اینترنت اشتراک شما به پایان رسیده و اشتراک غیرفعال شده است. لطفاً برای خرید حجم یا اشتراک جدید به ربات تلگرام مراجعه کنید.",
                "support_phone": SUPPORT_PHONE,
                "support_telegram": SUPPORT_TELEGRAM
            })
            return None, None, None, None

        if user.get("active") is False:
            self.send_json(403, {
                "status": "disabled",
                "message_fa": "اشتراک شما توسط مدیر غیرفعال شده است.",
                "support_phone": SUPPORT_PHONE,
                "support_telegram": SUPPORT_TELEGRAM
            })
            return None, None, None, None

        allowed, max_dev, dev_mutated = reconcile_user_devices(user, device_id, now)
        devices = user.get("devices") or []
        if dev_mutated:
            db.put(pin, json.dumps(user, ensure_ascii=False))
        if not allowed:
            self.send_json(403, {
                "status": "device_locked",
                "message_fa": f"این اشتراک روی دستگاه دیگری فعال است (حداکثر {max_dev} دستگاه).",
                "support_phone": SUPPORT_PHONE,
                "support_telegram": SUPPORT_TELEGRAM
            })
            return None, None, None, None

        return user, devices, max_dev, now

    def do_DELETE(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        if path == "/api/v1/admin/notifications":
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            params = urllib.parse.parse_qs(parsed.query)
            notif_id = (params.get("id") or [""])[0]
            if not notif_id:
                body = self.read_json_body()
                notif_id = body.get("id", "")
            if delete_broadcast_notification(notif_id):
                return self.send_json(200, {"success": True, "message": "اعلان با موفقیت حذف شد."})
            return self.send_json(404, {"success": False, "error": "اعلان یافت نشد."})
        if path == "/api/v1/admin/telemetry/logs":
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            with _TELEMETRY_LOCK:
                _PANEL_HEALTH_STATE.clear()
                db.put("__TELEMETRY_LOGS__", "[]")
            return self.send_json(200, {"success": True, "message": "گزارش‌های تشخیصی با موفقیت پاک شدند."})
        if path == "/api/v1/admin/user":
            if not self.check_admin_auth():
                return self.send_json(401, {"error": "Unauthorized", "message": "رمز عبور یا توکن مدیریت نامعتبر است"})
            params = urllib.parse.parse_qs(parsed.query)
            pin = params.get("pin", [""])[0]
            if not pin:
                body = self.read_json_body()
                pin = body.get("pin", "")
            pin = str(pin).strip()
            if pin:
                self._delete_user_by_pin(pin)
                return self.send_json(200, {"success": True, "message": f"کاربر {pin} با موفقیت حذف گردید."})
            return self.send_json(400, {"error": "Missing PIN"})
        self.send_json(404, {"error": "Not Found"})


_WARP_CACHE_LOCK = threading.Lock()
_WARP_TTL_SECONDS = 7 * 86400

def get_or_register_warp_profile():
    """
    Returns a cached or freshly registered free Cloudflare WARP WireGuard profile
    for client-side Gemini routing (`dialerProxy -> warp-gemini`).
    """
    now = int(time.time())
    try:
        raw = db.get("__CONFIG_WARP__")
        if raw:
            cached = json.loads(raw)
            if (
                isinstance(cached, dict)
                and cached.get("secretKey")
                and cached.get("publicKey")
                and (now - int(cached.get("created_at", 0))) < _WARP_TTL_SECONDS
            ):
                return {
                    "secretKey": cached["secretKey"],
                    "publicKey": cached["publicKey"],
                    "address": cached.get("address", "172.16.0.2/32"),
                    "endpoint": cached.get("endpoint", "162.159.192.1:2408"),
                    "mtu": int(cached.get("mtu", 1280)),
                }
    except Exception as e:
        logging.warning(f"WARP cache read error: {e}")

    with _WARP_CACHE_LOCK:
        try:
            raw2 = db.get("__CONFIG_WARP__")
            if raw2:
                cached2 = json.loads(raw2)
                if (
                    isinstance(cached2, dict)
                    and cached2.get("secretKey")
                    and cached2.get("publicKey")
                    and (now - int(cached2.get("created_at", 0))) < _WARP_TTL_SECONDS
                ):
                    return {
                        "secretKey": cached2["secretKey"],
                        "publicKey": cached2["publicKey"],
                        "address": cached2.get("address", "172.16.0.2/32"),
                        "endpoint": cached2.get("endpoint", "162.159.192.1:2408"),
                        "mtu": int(cached2.get("mtu", 1280)),
                    }
        except Exception:
            pass

        try:
            xray_bin = "/usr/local/x-ui/bin/xray-linux-amd64"
            kp = subprocess.run([xray_bin, "x25519"], capture_output=True, text=True, timeout=8)
            priv = None
            pub = None
            for line in kp.stdout.splitlines():
                if "Private" in line:
                    priv = line.split(":", 1)[1].strip()
                elif ("Public" in line or "Password" in line) and pub is None:
                    pub = line.split(":", 1)[1].strip()
            if not priv or not pub:
                return None

            def _std_b64(s):
                s = s.replace("-", "+").replace("_", "/")
                return s + "=" * ((-len(s)) % 4)

            priv_b64 = _std_b64(priv)
            pub_b64 = _std_b64(pub)
            tos = time.strftime("%Y-%m-%dT%H:%M:%S.000Z", time.gmtime())
            req = urllib.request.Request(
                "https://api.cloudflareclient.com/v0a2158/reg",
                data=json.dumps({
                    "key": pub_b64,
                    "install_id": "",
                    "fcm_token": "",
                    "tos": tos,
                    "type": "Android",
                    "locale": "en_US",
                }).encode("utf-8"),
                headers={
                    "Content-Type": "application/json",
                    "User-Agent": "okhttp/3.12.1",
                },
            )
            with urllib.request.urlopen(req, timeout=10) as resp:
                reg = json.loads(resp.read().decode("utf-8"))
            cfg_block = reg.get("config", {})
            peers = cfg_block.get("peers") or []
            v4_addr = (cfg_block.get("interface") or {}).get("addresses", {}).get("v4", "172.16.0.2")
            peer_pub = peers[0].get("public_key") if peers else None
            if not peer_pub:
                return None

            profile = {
                "secretKey": priv_b64,
                "publicKey": peer_pub,
                "address": f"{v4_addr}/32",
                "endpoint": "162.159.192.1:2408",
                "mtu": 1280,
                "created_at": now,
            }
            db.put("__CONFIG_WARP__", json.dumps(profile))
            logging.info(f"[WARP] Registered & cached free WARP profile ({profile['address']})")
            return {
                "secretKey": profile["secretKey"],
                "publicKey": profile["publicKey"],
                "address": profile["address"],
                "endpoint": profile["endpoint"],
                "mtu": profile["mtu"],
            }
        except Exception as e:
            logging.warning(f"WARP registration failed: {e}")
            return None


def run():
    server = ThreadedHTTPServer(("0.0.0.0", PORT), RequestHandler)
    logging.info(f"AsanVPN Standalone Core API Server (SSOT) running on port {PORT}...")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()

if __name__ == "__main__":
    run()
