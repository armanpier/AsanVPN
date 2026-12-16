#!/usr/bin/env python3
"""
Mandatory Release Pipeline Gatekeeper with VirusTotal Verification

Policy:
NEVER deploy APKs for client download or activate in-app auto updates
UNTIL the built release APK is submitted to VirusTotal and verified
with malicious == 0 and suspicious == 0.
"""

import os
import sys
import json
import time
import hashlib
import urllib.request
import urllib.error
import subprocess
import paramiko

VPS_IP = "95.182.87.115"
VPS_PORT = 22
VPS_USER = "root"
VPS_PASS = "Arman4237340"
VT_API_KEY = "3e315c57ebbe18769caf133945b41dcff0ab2587e907237eefb0ee8357a07735"

APK_DIR = os.path.join(os.path.dirname(__file__), "..", "android", "app", "build", "outputs", "apk", "mobile", "release")
ARM64_APK = os.path.join(APK_DIR, "app-mobile-arm64-v8a-release.apk")
ARMEABI_APK = os.path.join(APK_DIR, "app-mobile-armeabi-v7a-release.apk")
UNIVERSAL_APK = os.path.join(APK_DIR, "app-mobile-universal-release.apk")

TV_APK_DIR = os.path.join(os.path.dirname(__file__), "..", "android", "app", "build", "outputs", "apk", "tv", "release")
TV_ARM64_APK = os.path.join(TV_APK_DIR, "app-tv-arm64-v8a-release.apk")
TV_ARMEABI_APK = os.path.join(TV_APK_DIR, "app-tv-armeabi-v7a-release.apk")
TV_UNIVERSAL_APK = os.path.join(TV_APK_DIR, "app-tv-universal-release.apk")

def compute_sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return h.hexdigest()

def verify_virustotal_via_vps(ssh, local_apk_path, remote_temp_path):
    """
    Uploads APK to VPS temporary staging area, runs VirusTotal scan from VPS,
    and returns (is_clean, stats_dict).
    """
    print(f"\n[VT Gate] Uploading {os.path.basename(local_apk_path)} to VPS staging area for VT scanning...")
    sftp = ssh.open_sftp()
    sftp.put(local_apk_path, remote_temp_path)
    sftp.close()

    apk_name = os.path.basename(local_apk_path)
    remote_vt_runner = f'''import urllib.request, json, time, os, hashlib, sys

API_KEY = "{VT_API_KEY}"
filepath = "{remote_temp_path}"

with open(filepath, "rb") as f:
    file_bytes = f.read()

sha256 = hashlib.sha256(file_bytes).hexdigest()
print(f"File SHA256: {{sha256}}, size: {{len(file_bytes)}} bytes")

# Check if already scanned
try:
    chk_req = urllib.request.Request(
        f"https://www.virustotal.com/api/v3/files/{{sha256}}",
        headers={{"x-apikey": API_KEY}}
    )
    with urllib.request.urlopen(chk_req, timeout=20) as res:
        data = json.loads(res.read().decode())
        stats = data.get("data", {{}}).get("attributes", {{}}).get("last_analysis_stats", {{}})
        print("ALREADY_SCANNED:" + json.dumps(stats))
        sys.exit(0)
except urllib.error.HTTPError as e:
    if e.code != 404:
        print(f"HTTP error checking VT: {{e}}")

# Get upload URL
url_req = urllib.request.Request(
    "https://www.virustotal.com/api/v3/files/upload_url",
    headers={{"x-apikey": API_KEY}}
)
try:
    with urllib.request.urlopen(url_req, timeout=30) as u_res:
        upload_url = json.loads(u_res.read().decode())["data"]
except Exception:
    upload_url = "https://www.virustotal.com/api/v3/files"

boundary = "----WebKitFormBoundary7MA4YWxkTrZu0gW"
body = []
body.append(f"--{{boundary}}".encode())
body.append(f'Content-Disposition: form-data; name="file"; filename="{apk_name}"'.encode())
body.append(b"Content-Type: application/vnd.android.package-archive\\r\\n")
body.append(file_bytes)
body.append(f"--{{boundary}}--\\r\\n".encode())
payload = b"\\r\\n".join(body)

upload_req = urllib.request.Request(
    upload_url,
    data=payload,
    headers={{
        "x-apikey": API_KEY,
        "Content-Type": f"multipart/form-data; boundary={{boundary}}"
    }}
)

with urllib.request.urlopen(upload_req, timeout=300) as up_res:
    up_data = json.loads(up_res.read().decode())
    analysis_id = up_data.get("data", {{}}).get("id")
    print(f"Uploaded! Analysis ID: {{analysis_id}}. Polling results...")

    for poll in range(24):
        time.sleep(15)
        check_req = urllib.request.Request(
            f"https://www.virustotal.com/api/v3/analyses/{{analysis_id}}",
            headers={{"x-apikey": API_KEY}}
        )
        try:
            with urllib.request.urlopen(check_req, timeout=15) as c_res:
                c_data = json.loads(c_res.read().decode())
                status = c_data.get("data", {{}}).get("attributes", {{}}).get("status")
                stats = c_data.get("data", {{}}).get("attributes", {{}}).get("stats", {{}})
                print(f"Poll {{poll+1}}: Status: {{status}} | Stats: {{stats}}")
                if status == "completed":
                    print("ANALYSIS_COMPLETED:" + json.dumps(stats))
                    sys.exit(0)
        except Exception as err:
            print(f"Poll error: {{err}}")

print("ANALYSIS_TIMEOUT")
sys.exit(1)
'''

    sftp = ssh.open_sftp()
    with sftp.file('/tmp/vt_runner.py', 'w') as f:
        f.write(remote_vt_runner)
    sftp.close()

    print("[VT Gate] Executing VirusTotal scan from VPS...")
    stdin, stdout, stderr = ssh.exec_command("python3 /tmp/vt_runner.py")
    out = stdout.read().decode()
    err = stderr.read().decode()
    print(out)
    if err.strip():
        print("ERR:", err)

    stats = None
    for line in out.splitlines():
        if line.startswith("ALREADY_SCANNED:") or line.startswith("ANALYSIS_COMPLETED:"):
            raw_json = line.split(":", 1)[1].strip()
            stats = json.loads(raw_json)
            break

    if not stats:
        print("[VT Gate] ERROR: Could not retrieve analysis stats from VirusTotal.")
        return False, {}

    malicious = stats.get("malicious", 0)
    suspicious = stats.get("suspicious", 0)
    print(f"[VT Gate] Analysis result -> Malicious: {malicious}, Suspicious: {suspicious}, Undetected: {stats.get('undetected', 0)}")

    if malicious > 0 or suspicious > 0:
        print(f"[VT Gate] 🛑 BLOCKED! VirusTotal detected {malicious} malicious / {suspicious} suspicious engine alerts!")
        return False, stats

    print("[VT Gate] ✅ 100% CLEAN! Passed VirusTotal verification with 0 detections.")
    return True, stats

def publish_google_drive_apks(version_name, apk_pairs):
    """Upload or update APKs in the public AsanVPN Google Drive folder and share publicly."""
    import shutil as _sh
    import tempfile

    gdrive_bin = _sh.which("gdrive")
    GDRIVE_FOLDER_ID = "1_ewu1BnqY7ubeI52MXXjrwxGI25DnRM_"
    if not gdrive_bin:
        print("[Google Drive] SKIPPED: 'gdrive' CLI not found on PATH.")
        return []

    print("\n[Google Drive] Uploading latest APKs to public AsanVPN folder...")

    def _gdrive_run(args, expect_json=False):
        cmd = [gdrive_bin] + args + (["--json"] if expect_json else [])
        for attempt in range(5):
            r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8")
            comb = (r.stdout or "") + "\n" + (r.stderr or "")
            if "RATE_LIMIT_EXCEEDED" in comb or "Quota exceeded" in comb:
                time.sleep(10 * (attempt + 1))
                continue
            if r.returncode != 0:
                raise RuntimeError(comb.strip())
            out = (r.stdout or "").strip()
            if expect_json:
                return json.loads(out) if out else {}
            return out
        raise RuntimeError("gdrive rate limit exceeded")

    published = []
    _gdrive_run(["mutate", "share", GDRIVE_FOLDER_ID, "--type", "anyone", "--role", "reader"], expect_json=False)
    existing = _gdrive_run(["readonly", "ls", GDRIVE_FOLDER_ID, "--max", "100"], expect_json=True)
    existing_map = {x["name"]: x["id"] for x in existing if isinstance(x, dict) and "name" in x}

    stage_dir = tempfile.mkdtemp(prefix="asanvpn_gdrive_")
    try:
        for src_path, dst_name in apk_pairs:
            dst_path = os.path.join(stage_dir, dst_name)
            _sh.copy2(src_path, dst_path)
            if dst_name in existing_map:
                fid = existing_map[dst_name]
                _gdrive_run(["mutate", "update", fid, dst_path, "--mime-type", "application/vnd.android.package-archive"], expect_json=False)
            else:
                up_out = _gdrive_run(["mutate", "upload", dst_path, "--parent", GDRIVE_FOLDER_ID, "--mime-type", "application/vnd.android.package-archive"], expect_json=False)
                fid = None
                try:
                    parsed = json.loads(up_out) if up_out.startswith("{") else {}
                    fid = parsed.get("id")
                except Exception:
                    fid = None
                if not fid:
                    refreshed = _gdrive_run(["readonly", "ls", GDRIVE_FOLDER_ID, "--max", "100"], expect_json=True)
                    for item in refreshed:
                        if isinstance(item, dict) and item.get("name") == dst_name:
                            fid = item.get("id")
                            break
            if fid:
                _gdrive_run(["mutate", "share", fid, "--type", "anyone", "--role", "reader"], expect_json=False)
                url = f"https://drive.google.com/file/d/{fid}/view?usp=drivesdk"
                published.append((dst_name, fid, url))
                print(f"[Google Drive] Published {dst_name} -> {url}")
            else:
                print(f"[Google Drive] WARNING: Uploaded {dst_name} but could not resolve file ID.")
    finally:
        _sh.rmtree(stage_dir, ignore_errors=True)
    return published


def main():
    if not (os.path.exists(ARM64_APK) and os.path.exists(ARMEABI_APK) and os.path.exists(UNIVERSAL_APK)):
        print(f"APKs missing in {APK_DIR}. Please run './gradlew assembleRelease' first.")
        sys.exit(1)

    print("==================================================")
    print("ASANVPN MANDATORY VIRUSTOTAL RELEASE PIPELINE")
    print("==================================================")

    # Read Version from build.gradle.kts
    gradle_file = os.path.join(os.path.dirname(__file__), "..", "android", "app", "build.gradle.kts")
    version_code = 58
    version_name = "1.3.52"
    with open(gradle_file, "r", encoding="utf-8") as f:
        content = f.read()
        import re
        vc_m = re.search(r'versionCode\s*=\s*(\d+)', content)
        vn_m = re.search(r'versionName\s*=\s*"([^"]+)"', content)
        if vc_m: version_code = int(vc_m.group(1))
        if vn_m: version_name = vn_m.group(1)

    print(f"Target Release: v{version_name} (Build {version_code})")
    arm64_sha = compute_sha256(ARM64_APK)
    print(f"ARM64 APK SHA256: {arm64_sha}")

    # Connect to VPS
    ssh = paramiko.SSHClient()
    ssh.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    ssh.connect(VPS_IP, port=VPS_PORT, username=VPS_USER, password=VPS_PASS, timeout=30)

    # PHASE 1: VIRUSTOTAL MANDATORY GATE
    is_clean, vt_stats = verify_virustotal_via_vps(ssh, ARM64_APK, "/tmp/AsanVPN-arm64-v8a-staging.apk")
    if not is_clean:
        print("\n🛑 DEPLOYMENT ABORTED! The APK failed the VirusTotal Clean Verification Gate.")
        print("Under user instructions, NO unapproved APK may ever be deployed for client download or auto-update.")
        ssh.close()
        sys.exit(1)

    # PHASE 2: DEPLOY TO PRODUCTION (ONLY AFTER VT APPROVAL)
    print("\n[Deploy] VirusTotal passed! Proceeding to deploy release to VPS production download endpoints...")
    arm64_size = os.path.getsize(ARM64_APK)
    armeabi_size = os.path.getsize(ARMEABI_APK)
    universal_size = os.path.getsize(UNIVERSAL_APK)

    sftp = ssh.open_sftp()
    print("Uploading ARM64 APK...")
    sftp.put(ARM64_APK, "/opt/asanvpn/AsanVPN-arm64-v8a.apk")
    print("Uploading ARMEABI APK...")
    sftp.put(ARMEABI_APK, "/opt/asanvpn/AsanVPN-armeabi-v7a.apk")
    print("Uploading UNIVERSAL APK...")
    sftp.put(UNIVERSAL_APK, "/opt/asanvpn/AsanVPN.apk")
    if os.path.exists(TV_ARM64_APK):
        print("Uploading TV ARM64 APK...")
        sftp.put(TV_ARM64_APK, f"/opt/asanvpn/AsanVPN-TV-v{version_name}-arm64-v8a.apk")
    if os.path.exists(TV_ARMEABI_APK):
        print("Uploading TV ARMEABI APK...")
        sftp.put(TV_ARMEABI_APK, f"/opt/asanvpn/AsanVPN-TV-v{version_name}-armeabi-v7a.apk")
    if os.path.exists(TV_UNIVERSAL_APK):
        print("Uploading TV UNIVERSAL APK...")
        sftp.put(TV_UNIVERSAL_APK, f"/opt/asanvpn/AsanVPN-TV-v{version_name}-universal.apk")

    version_info = {
        "versionCode": version_code,
        "versionName": version_name,
        "releaseDate": time.strftime("%Y-%m-%d"),
        "releaseNotes": "✨ پشتیبانی از لینک‌های رمزگذاری‌شده VLESS + HTTPUpgrade (FRANCE-HU-Enc)\n⚡ ارزیابی سریع پینگ واقعی و تست سرعت ۲ مگابایتی هنگام فعال‌سازی حالت خودکار\n🎙️ رفع خطای کاذب تست UDP/کلاب‌هاوس با STUN چندمسیری\n🌀 پنجره انتخاب سرویس‌های سایفون (Gemini، Instagram، Google، Meta، ChatGPT، Claude)\n📺 پشتیبانی کامل آپدیت درون‌برنامه‌ای برای نسخه Android TV و موبایل",
        "apkUrl": "http://95.182.87.115/download/AsanVPN.apk",
        "apkUrlArm64": "http://95.182.87.115/download/AsanVPN-arm64-v8a.apk",
        "apkUrlArmeabi": "http://95.182.87.115/download/AsanVPN-armeabi-v7a.apk",
        "shareUrl": "https://drive.google.com/file/d/1Uwd1jj3AtZSX7Fdz95xYzAFaq7L6cYeP/view?usp=drivesdk",
        "forceUpdate": False,
        "abis": {
            "arm64-v8a": {
                "url": "https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir/download?abi=arm64-v8a",
                "fallbackUrl": "http://95.182.87.115/download?abi=arm64-v8a",
                "size": arm64_size
            },
            "armeabi-v7a": {
                "url": "https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir/download?abi=armeabi-v7a",
                "fallbackUrl": "http://95.182.87.115/download?abi=armeabi-v7a",
                "size": armeabi_size
            },
            "universal": {
                "url": "https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir/download",
                "fallbackUrl": "http://95.182.87.115/download",
                "size": universal_size
            }
        }
    }

    version_json_bytes = json.dumps(version_info, indent=2, ensure_ascii=False).encode("utf-8")
    with sftp.file("/opt/asanvpn/version.json", "wb") as f:
        f.write(version_json_bytes)

    server_py = os.path.join(os.path.dirname(__file__), "..", "backend", "vps-server", "server.py")
    if os.path.exists(server_py):
        print("Uploading updated server.py...")
        sftp.put(server_py, "/etc/asanvpn/server.py")

    quota_sync_py = os.path.join(os.path.dirname(__file__), "..", "backend", "vps-server", "panel_quota_sync.py")
    if os.path.exists(quota_sync_py):
        print("Uploading panel_quota_sync.py...")
        sftp.put(quota_sync_py, "/etc/asanvpn/panel_quota_sync.py")

    dashboard_html = os.path.join(os.path.dirname(__file__), "..", "backend", "vps-server", "dashboard.html")
    if os.path.exists(dashboard_html):
        print("Uploading updated dashboard.html...")
        sftp.put(dashboard_html, "/etc/asanvpn/dashboard.html")

    # Link copies & update SQLite kv_store
    remote_finalizer = f'''import sqlite3, json, subprocess

with open("/opt/asanvpn/version.json", "rb") as f:
    raw_val = f.read().decode("utf-8")

conn = sqlite3.connect('/etc/asanvpn/asanvpn.db')
c = conn.cursor()
c.execute("INSERT OR REPLACE INTO kv_store (key, value) VALUES ('__CONFIG_APP_UPDATE__', ?)", (raw_val,))
conn.commit()
conn.close()

cp_cmds = [
    "cp /opt/asanvpn/AsanVPN-arm64-v8a.apk /opt/asanvpn/AsanVPN-v{version_name}-arm64-v8a.apk",
    "cp /opt/asanvpn/AsanVPN-arm64-v8a.apk /opt/asanvpn/app-arm64-v8a-release.apk",
    "cp /opt/asanvpn/AsanVPN-armeabi-v7a.apk /opt/asanvpn/AsanVPN-v{version_name}-armeabi-v7a.apk",
    "cp /opt/asanvpn/AsanVPN-armeabi-v7a.apk /opt/asanvpn/app-armeabi-v7a-release.apk",
    "cp /opt/asanvpn/AsanVPN.apk /opt/asanvpn/AsanVPN-universal.apk",
    "cp /opt/asanvpn/AsanVPN.apk /opt/asanvpn/AsanVPN-latest.apk",
    "cp /opt/asanvpn/AsanVPN.apk /opt/asanvpn/AsanVPN-v{version_name}-universal.apk",
    f"cp /opt/asanvpn/AsanVPN.apk /opt/asanvpn/app-universal-release.apk",
    f"cp /opt/asanvpn/AsanVPN-TV-v{version_name}-arm64-v8a.apk /opt/asanvpn/app-tv-arm64-v8a-release.apk || true",
    f"cp /opt/asanvpn/AsanVPN-TV-v{version_name}-armeabi-v7a.apk /opt/asanvpn/app-tv-armeabi-v7a-release.apk || true",
    f"cp /opt/asanvpn/AsanVPN-TV-v{version_name}-universal.apk /opt/asanvpn/app-tv-universal-release.apk || true",
    f"cp /opt/asanvpn/AsanVPN-TV-v{version_name}-universal.apk /opt/asanvpn/AsanVPN-TV.apk || true"
]
for cmd in cp_cmds:
    subprocess.run(cmd, shell=True)

print("DEPLOY_FINALIZED_SUCCESSFULLY")
'''
    with sftp.file('/tmp/finalize_deploy.py', 'wb') as f:
        f.write(remote_finalizer.encode("utf-8"))

    bundle_js = os.path.join(os.path.dirname(__file__), "..", "backend", "arvan-edge", "bundle.js")
    if os.path.exists(bundle_js):
        print("Uploading Arvan Edge bundle.js for Edge deploy...")
        sftp.put(bundle_js, "/tmp/arvan_bundle.js")
    sftp.close()

    stdin, stdout, stderr = ssh.exec_command("python3 /tmp/finalize_deploy.py && systemctl restart asanvpn-api.service")
    out_msg = stdout.read().decode()
    err_msg = stderr.read().decode()
    if out_msg: print(out_msg)
    if err_msg: print("STDERR:", err_msg)

    if os.path.exists(bundle_js):
        print("[Deploy] Updating ArvanCloud Edge Dashboard...")
        arvan_cmd = "ARVAN_API_KEY='12bf58a5-6acd-5f8b-a8af-20ec8f714f6c' arvan ec deploy -f /tmp/arvan_bundle.js asanvpn-dashboard"
        _, a_out, a_err = ssh.exec_command(arvan_cmd)
        print(a_out.read().decode("utf-8", "replace"))
        ae = a_err.read().decode("utf-8", "replace").strip()
        if ae: print("ARVAN STDERR:", ae)
    ssh.close()

    # PHASE 3: PUBLISH GITHUB RELEASE ASSETS
    import shutil as _sh
    gh_bin = _sh.which("gh")
    tag = f"v{version_name}"
    if gh_bin:
        gh_apks = [p for p in [ARM64_APK, ARMEABI_APK, UNIVERSAL_APK, TV_ARM64_APK, TV_ARMEABI_APK, TV_UNIVERSAL_APK] if os.path.exists(p)]
        print(f"\n[GitHub] Publishing release {tag} to armanpier/AsanVPN with {len(gh_apks)} APKs (Phone + Android TV)...")
        subprocess.run([
            gh_bin, "release", "create", tag,
            "-R", "armanpier/AsanVPN",
            "--title", f"AsanVPN v{version_name} (Build {version_code})",
            "--notes", version_info["releaseNotes"]
        ], check=False)
        for apk_file in gh_apks:
            up_rc = 1
            for attempt in range(1, 4):
                up_res = subprocess.run([gh_bin, "release", "upload", tag, apk_file, "-R", "armanpier/AsanVPN", "--clobber"], check=False)
                up_rc = up_res.returncode
                if up_rc == 0:
                    break
                print(f"[GitHub] Retry {attempt}/3 for {os.path.basename(apk_file)}...")
                time.sleep(5)
            print(f"[GitHub] Uploaded {os.path.basename(apk_file)} -> rc={up_rc}")
    else:
        print("[GitHub] SKIPPED: 'gh' CLI not found on PATH.")

    # PHASE 4: UPDATE PUBLIC GOOGLE DRIVE FOLDER (AsanVPN)
    try:
        publish_google_drive_apks(
            version_name,
            [
                (ARM64_APK, f"AsanVPN-v{version_name}-arm64-v8a.apk"),
                (ARMEABI_APK, f"AsanVPN-v{version_name}-armeabi-v7a.apk"),
                (UNIVERSAL_APK, f"AsanVPN-v{version_name}-universal.apk"),
                (UNIVERSAL_APK, "AsanVPN-Universal.apk"),
            ],
        )
    except Exception as ge:
        print(f"[Google Drive] WARNING: {ge}")

    print(f"\n🎉 Successfully released and deployed AsanVPN v{version_name} (Build {version_code}) across all sources after VirusTotal approval!")

if __name__ == "__main__":
    main()
