import paramiko
import time
import subprocess
import os

VPS_IP = "95.182.87.115"
VPS_PORT = 22
VPS_USER = "root"
VPS_PASS = "Arman4237340"
ADB = "C:\\Users\\Arman\\AppData\\Local\\Android\\Sdk\\platform-tools\\adb.exe"

print(">>> Starting Live In-Flight Failover Test...")

# 1. Clear logcat
subprocess.run([ADB, "logcat", "-c"])

# 2. Block port 443 on VPS
ssh = paramiko.SSHClient()
ssh.set_missing_host_key_policy(paramiko.AutoAddPolicy())
ssh.connect(VPS_IP, VPS_PORT, VPS_USER, VPS_PASS, timeout=10)

print(">>> Dropping port 443 on VPS (killing index tunnel)...")
stdin, stdout, stderr = ssh.exec_command("iptables -I INPUT -p tcp --dport 443 -j DROP")
stdout.channel.recv_exit_status()

try:
    print(">>> Waiting 18 seconds for 5-second periodic health monitor to detect failure and failover...")
    for i in range(18):
        time.sleep(1)
        print(f"  t = {i+1}s...")

    # 3. Dump UI
    subprocess.run([ADB, "shell", "uiautomator", "dump", "/sdcard/uidump_switched.xml"], check=True)
    subprocess.run([ADB, "pull", "/sdcard/uidump_switched.xml", "uidump_switched.xml"], check=True)
    subprocess.run([ADB, "shell", "screencap", "-p", "/sdcard/screen.png"], check=True)
    subprocess.run([ADB, "pull", "/sdcard/screen.png", "screen_switched.png"], check=True)

finally:
    # 4. ALWAYS restore port 443
    print(">>> Restoring port 443 on VPS...")
    stdin, stdout, stderr = ssh.exec_command("iptables -D INPUT -p tcp --dport 443 -j DROP")
    stdout.channel.recv_exit_status()
    ssh.close()
    print(">>> VPS iptables restored.")

# 5. Check logcat
proc = subprocess.run([ADB, "logcat", "-d", "-s", "AsanVpnService:I", "PingTester:I"], capture_output=True, text=True)
print("=== LOGCAT EVIDENCE ===")
for line in proc.stdout.splitlines():
    if any(k in line for k in ["Failover", "Live Ping", "Switched", "switched", "unresponsive", "قطع"]):
        print(line)
