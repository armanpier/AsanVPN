import aiosqlite
import logging
import time
from config import (
    DB_PATH,
    ADMIN_IDS,
    SHOP_DEFAULT_USDT_TOMAN_RATE,
    SHOP_DEFAULT_MARKUP_PCT,
    SHOP_LOW_BALANCE_USD,
)

logger = logging.getLogger("Database")

# Initial Default Plans:
# Normal: 5,000 Toman per GB (10GB=50T, 20GB=100T, 30GB=150T, 40GB=200T)
# VIP:    7,000 Toman per GB (10GB=70T, 20GB=140T, 30GB=210T, 40GB=280T)
# Unlimited 2-User: 350,000 Toman / month (0 GB = Unlimited, 2 devices)
DEFAULT_NORMAL_PRICE_PER_GB = 5000
DEFAULT_VIP_PRICE_PER_GB = 7000
DEFAULT_UNLIMITED_2U_PRICE = 350000

DEFAULT_PLANS = [
    {
        "id": "plan_10g",
        "title": "۱۰ گیگابایت (۱ ماهه)",
        "days": 30,
        "traffic_gb": 10,
        "max_devices": 2,
        "price_toman": 50000,
        "is_active": 1,
        "sort_order": 1,
        "tier": "normal"
    },
    {
        "id": "plan_20g",
        "title": "۲۰ گیگابایت (۱ ماهه)",
        "days": 30,
        "traffic_gb": 20,
        "max_devices": 2,
        "price_toman": 100000,
        "is_active": 1,
        "sort_order": 2,
        "tier": "normal"
    },
    {
        "id": "plan_30g",
        "title": "۳۰ گیگابایت (۱ ماهه)",
        "days": 30,
        "traffic_gb": 30,
        "max_devices": 2,
        "price_toman": 150000,
        "is_active": 1,
        "sort_order": 3,
        "tier": "normal"
    },
    {
        "id": "plan_40g",
        "title": "۴۰ گیگابایت (۱ ماهه)",
        "days": 30,
        "traffic_gb": 40,
        "max_devices": 2,
        "price_toman": 200000,
        "is_active": 1,
        "sort_order": 4,
        "tier": "normal"
    },
    {
        "id": "plan_vip_10g",
        "title": "۱۰ گیگابایت VIP (۱ ماهه)",
        "days": 30,
        "traffic_gb": 10,
        "max_devices": 2,
        "price_toman": 70000,
        "is_active": 1,
        "sort_order": 11,
        "tier": "vip"
    },
    {
        "id": "plan_vip_20g",
        "title": "۲۰ گیگابایت VIP (۱ ماهه)",
        "days": 30,
        "traffic_gb": 20,
        "max_devices": 2,
        "price_toman": 140000,
        "is_active": 1,
        "sort_order": 12,
        "tier": "vip"
    },
    {
        "id": "plan_vip_30g",
        "title": "۳۰ گیگابایت VIP (۱ ماهه)",
        "days": 30,
        "traffic_gb": 30,
        "max_devices": 2,
        "price_toman": 210000,
        "is_active": 1,
        "sort_order": 13,
        "tier": "vip"
    },
    {
        "id": "plan_vip_40g",
        "title": "۴۰ گیگابایت VIP (۱ ماهه)",
        "days": 30,
        "traffic_gb": 40,
        "max_devices": 2,
        "price_toman": 280000,
        "is_active": 1,
        "sort_order": 14,
        "tier": "vip"
    },
    {
        "id": "plan_unlimited_2u",
        "title": "نامحدود دو کاربره (۱ ماهه)",
        "days": 30,
        "traffic_gb": 0,
        "max_devices": 2,
        "price_toman": DEFAULT_UNLIMITED_2U_PRICE,
        "is_active": 1,
        "sort_order": 20,
        "tier": "unlimited"
    }
]

DEFAULT_SETTINGS = {
    "welcome_message": (
        "سلام <b>{name}</b> عزیز، به ربات رسمی <b>آسان وی‌پی‌ان (AsanVPN)</b> خوش آمدید! 🛡️⚡\n\n"
        "🚀 <b>ویژگی‌های آسان وی‌پی‌ان:</b>\n"
        "• اتصال فوق‌سریع با فناوری هوشمند بدون افت سرعت\n"
        "• دور زدن تمام محدودیت‌ها و اختلالات اینترنت\n"
        "• اتصال با کد اختصاصی ۸ رقمی بدون نیاز به تنظیمات دستی\n"
        "• پشتیبانی ۲۴ ساعته و سرورهای اختصاصی پایدار\n\n"
        "لطفاً یکی از گزینه‌های زیر را انتخاب کنید:"
    ),
    "support_username": "@Asanvpnsupport_bot",
    "app_download_url": "https://github.com/armanpier/AsanVPN/releases/download/v1.2.0/AsanVPN-v1.2.0-universal.apk",
    "backup_channel_id": "-1004389472709",
    "auto_backup_enabled": "1",
    "auto_backup_interval_hours": "24",
    "last_backup_time": "0",
    "notify_admin_on_sale": "1",
    "notify_admin_on_renew": "1",
    "notify_user_on_sale": "1",
    "maintenance_mode": "0",
    "admin_bypass_payment": "1",
    "normal_price_per_gb": str(DEFAULT_NORMAL_PRICE_PER_GB),
    "vip_price_per_gb": str(DEFAULT_VIP_PRICE_PER_GB),
    "shop_enabled": "1",
    "shop_usdt_toman_rate": str(SHOP_DEFAULT_USDT_TOMAN_RATE),
    "shop_default_markup_pct": str(int(SHOP_DEFAULT_MARKUP_PCT) if float(SHOP_DEFAULT_MARKUP_PCT).is_integer() else SHOP_DEFAULT_MARKUP_PCT),
    "shop_round_to_toman": "1000",
    "shop_min_profit_toman": "0",
    "shop_low_balance_usd": str(SHOP_LOW_BALANCE_USD),
    "ui_menu_style": "inline",  # 'inline' (ProdSeller-style) or 'classic' (persistent reply keyboard)
}

class BotDatabase:
    def __init__(self, db_path: str = DB_PATH):
        self.db_path = db_path
        self.admin_ids_cache: set[int] = {93795023}

    async def init_db(self):
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("PRAGMA journal_mode=WAL;")
            await db.execute("PRAGMA synchronous=NORMAL;")
            await db.execute("PRAGMA busy_timeout=15000;")
            # Users table
            await db.execute("""
                CREATE TABLE IF NOT EXISTS users (
                    telegram_id INTEGER PRIMARY KEY,
                    username TEXT,
                    first_name TEXT,
                    created_at INTEGER
                )
            """)

            # Bot Admins table
            await db.execute("""
                CREATE TABLE IF NOT EXISTS bot_admins (
                    telegram_id INTEGER PRIMARY KEY,
                    username TEXT,
                    first_name TEXT,
                    added_by INTEGER,
                    created_at INTEGER
                )
            """)

            # Orders table
            await db.execute("""
                CREATE TABLE IF NOT EXISTS orders (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    order_id TEXT UNIQUE,
                    telegram_id INTEGER,
                    order_type TEXT, -- 'new' or 'renew'
                    target_pin TEXT, -- for renew
                    plan_id TEXT,
                    amount_toman INTEGER,
                    hooshpay_uid TEXT UNIQUE,
                    payment_url TEXT,
                    status TEXT DEFAULT 'pending', -- 'pending', 'paid', 'expired', 'failed'
                    tracking_code TEXT,
                    assigned_pin TEXT,
                    created_at INTEGER,
                    paid_at INTEGER,
                    revoked_at INTEGER
                )
            """)
            try:
                await db.execute("ALTER TABLE orders ADD COLUMN revoked_at INTEGER")
            except Exception:
                pass

            # Plans table (Dynamic)
            await db.execute("""
                CREATE TABLE IF NOT EXISTS plans (
                    id TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    days INTEGER NOT NULL DEFAULT 30,
                    traffic_gb INTEGER NOT NULL DEFAULT 10,
                    max_devices INTEGER NOT NULL DEFAULT 2,
                    price_toman INTEGER NOT NULL,
                    is_active INTEGER NOT NULL DEFAULT 1,
                    sort_order INTEGER NOT NULL DEFAULT 0,
                    tier TEXT NOT NULL DEFAULT 'normal'
                )
            """)

            # Safe schema migration for existing DBs without 'tier' column
            async with db.execute("PRAGMA table_info(plans)") as cur:
                cols = {r[1] for r in await cur.fetchall()}
            if "tier" not in cols:
                await db.execute("ALTER TABLE plans ADD COLUMN tier TEXT NOT NULL DEFAULT 'normal'")

            # Settings table (Key-Value)
            await db.execute("""
                CREATE TABLE IF NOT EXISTS settings (
                    key TEXT PRIMARY KEY,
                    value TEXT
                )
            """)

            # Free test claims table (1 per Telegram ID)
            await db.execute("""
                CREATE TABLE IF NOT EXISTS test_claims (
                    telegram_id INTEGER PRIMARY KEY,
                    pin TEXT NOT NULL,
                    claimed_at INTEGER NOT NULL
                )
            """)

            # Pinned / Associated accounts for users
            await db.execute("""
                CREATE TABLE IF NOT EXISTS user_pinned_accounts (
                    telegram_id INTEGER NOT NULL,
                    pin TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    PRIMARY KEY (telegram_id, pin)
                )
            """)

            # Digital product shop catalog (curated opt-in allowlist from ProdSeller)
            await db.execute("""
                CREATE TABLE IF NOT EXISTS shop_products (
                    product_id TEXT PRIMARY KEY,
                    enabled INTEGER NOT NULL DEFAULT 0,
                    upstream_name TEXT NOT NULL,
                    upstream_description TEXT DEFAULT '',
                    upstream_price_usd REAL NOT NULL DEFAULT 0,
                    public_price_usd REAL NOT NULL DEFAULT 0,
                    in_stock INTEGER NOT NULL DEFAULT 0,
                    requires_email_activation INTEGER NOT NULL DEFAULT 0,
                    activation_prompt TEXT DEFAULT '',
                    delivery_type TEXT DEFAULT 'instant',
                    sold_count INTEGER NOT NULL DEFAULT 0,
                    image_url TEXT DEFAULT '',
                    display_title TEXT DEFAULT '',
                    display_description TEXT DEFAULT '',
                    category TEXT DEFAULT '',
                    custom_price_toman INTEGER,
                    markup_pct_override REAL,
                    sort_order INTEGER NOT NULL DEFAULT 100,
                    last_synced_at INTEGER NOT NULL DEFAULT 0
                )
            """)

            # Digital product shop orders
            await db.execute("""
                CREATE TABLE IF NOT EXISTS shop_orders (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    order_id TEXT UNIQUE NOT NULL,
                    telegram_id INTEGER NOT NULL,
                    product_id TEXT NOT NULL,
                    product_title TEXT NOT NULL,
                    quantity INTEGER NOT NULL DEFAULT 1,
                    customer_email TEXT DEFAULT '',
                    amount_toman INTEGER NOT NULL,
                    cost_usd REAL NOT NULL DEFAULT 0,
                    hooshpay_uid TEXT UNIQUE,
                    payment_url TEXT DEFAULT '',
                    hooshpay_status TEXT NOT NULL DEFAULT 'pending',
                    prodseller_order_id TEXT DEFAULT '',
                    prodseller_status TEXT NOT NULL DEFAULT 'none',
                    idempotency_key TEXT UNIQUE NOT NULL,
                    delivered_keys_json TEXT DEFAULT '[]',
                    activation_instructions_json TEXT DEFAULT '[]',
                    error_message TEXT DEFAULT '',
                    created_at INTEGER NOT NULL,
                    paid_at INTEGER,
                    updated_at INTEGER NOT NULL
                )
            """)

            # Support tickets & threaded messages (supports text + photo file_id)
            await db.execute("""
                CREATE TABLE IF NOT EXISTS support_tickets (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ticket_code TEXT UNIQUE NOT NULL,
                    telegram_id INTEGER NOT NULL,
                    category TEXT NOT NULL, -- 'vpn' or 'shop'
                    title TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'open', -- 'open', 'answered', 'closed'
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """)

            await db.execute("""
                CREATE TABLE IF NOT EXISTS support_messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ticket_code TEXT NOT NULL,
                    sender_id INTEGER NOT NULL,
                    sender_role TEXT NOT NULL, -- 'user' or 'admin'
                    message_text TEXT DEFAULT '',
                    photo_file_id TEXT DEFAULT '',
                    created_at INTEGER NOT NULL
                )
            """)

            # Deduplicated low-time (<=1d) / low-traffic (<=1GB) renewal reminders
            await db.execute("""
                CREATE TABLE IF NOT EXISTS subscription_reminders (
                    pin TEXT NOT NULL,
                    reminder_type TEXT NOT NULL, -- 'expiring_1d' or 'low_traffic_1g'
                    sent_for_value INTEGER NOT NULL, -- expires_at or traffic_total_bytes for auto-reset on renew
                    sent_at INTEGER NOT NULL,
                    PRIMARY KEY (pin, reminder_type)
                )
            """)

            await db.commit()

            # Seed default settings if missing
            for k, v in DEFAULT_SETTINGS.items():
                async with db.execute("SELECT value FROM settings WHERE key = ?", (k,)) as cur:
                    if await cur.fetchone() is None:
                        await db.execute("INSERT INTO settings (key, value) VALUES (?, ?)", (k, v))

            # Seed default plans if empty, or perform one-time migration to Normal (5T/GB) + VIP (7T/GB)
            async with db.execute("SELECT COUNT(*) FROM plans") as cur:
                count_row = await cur.fetchone()
                is_empty = not count_row or count_row[0] == 0

            async with db.execute("SELECT value FROM settings WHERE key = 'tier_pricing_seeded_v1'") as cur:
                seeded_row = await cur.fetchone()
                tier_seeded = (seeded_row is not None and seeded_row[0] == "1")

            if is_empty:
                for p in DEFAULT_PLANS:
                    await db.execute("""
                        INSERT INTO plans (id, title, days, traffic_gb, max_devices, price_toman, is_active, sort_order, tier)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, (
                        p["id"], p["title"], p["days"], p["traffic_gb"],
                        p["max_devices"], p["price_toman"], p["is_active"], p["sort_order"], p["tier"]
                    ))
                await db.execute(
                    "INSERT OR REPLACE INTO settings (key, value) VALUES ('tier_pricing_seeded_v1', '1')"
                )
            elif not tier_seeded:
                # Update standard plan prices to 5,000 Toman/GB & ensure VIP plans exist at 7,000 Toman/GB once
                for p in DEFAULT_PLANS:
                    if p["tier"] == "normal":
                        await db.execute("""
                            UPDATE plans
                            SET price_toman = ?, tier = 'normal'
                            WHERE id = ?
                        """, (p["price_toman"], p["id"]))
                    else:
                        await db.execute("""
                            INSERT OR IGNORE INTO plans (id, title, days, traffic_gb, max_devices, price_toman, is_active, sort_order, tier)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, (
                            p["id"], p["title"], p["days"], p["traffic_gb"],
                            p["max_devices"], p["price_toman"], p["is_active"], p["sort_order"], p["tier"]
                        ))
                await db.execute(
                    "INSERT OR REPLACE INTO settings (key, value) VALUES ('normal_price_per_gb', ?)",
                    (str(DEFAULT_NORMAL_PRICE_PER_GB),)
                )
                await db.execute(
                    "INSERT OR REPLACE INTO settings (key, value) VALUES ('vip_price_per_gb', ?)",
                    (str(DEFAULT_VIP_PRICE_PER_GB),)
                )
                await db.execute(
                    "INSERT OR REPLACE INTO settings (key, value) VALUES ('tier_pricing_seeded_v1', '1')"
                )

            # One-time seed for Unlimited 2-user plan (350,000 Toman/month)
            async with db.execute("SELECT value FROM settings WHERE key = 'unlimited_plan_seeded_v1'") as cur:
                unl_row = await cur.fetchone()
                unl_seeded = (unl_row is not None and unl_row[0] == "1")
            if not unl_seeded:
                unl_plan = next((p for p in DEFAULT_PLANS if p["id"] == "plan_unlimited_2u"), None)
                if unl_plan:
                    await db.execute("""
                        INSERT OR IGNORE INTO plans (id, title, days, traffic_gb, max_devices, price_toman, is_active, sort_order, tier)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, (
                        unl_plan["id"], unl_plan["title"], unl_plan["days"], unl_plan["traffic_gb"],
                        unl_plan["max_devices"], unl_plan["price_toman"], unl_plan["is_active"],
                        unl_plan["sort_order"], unl_plan["tier"]
                    ))
                await db.execute(
                    "INSERT OR REPLACE INTO settings (key, value) VALUES ('unlimited_plan_seeded_v1', '1')"
                )

            # Repair plan_unlimited_2u tier if an earlier price edit coerced 'unlimited' to 'normal'
            await db.execute(
                "UPDATE plans SET tier = 'unlimited' WHERE id = 'plan_unlimited_2u' AND COALESCE(tier, '') != 'unlimited'"
            )
            await db.commit()

            # Seed default bot admins ONLY IF bot_admins table is completely empty (initial bootstrap)
            async with db.execute("SELECT COUNT(*) FROM bot_admins") as cur:
                count_row = await cur.fetchone()
                if count_row and count_row[0] == 0:
                    now = int(time.time())
                    initial_admins = [93795023] + [aid for aid in ADMIN_IDS if aid != 93795023]
                    for aid in initial_admins:
                        async with db.execute("SELECT username, first_name FROM users WHERE telegram_id = ?", (aid,)) as cur:
                            urow = await cur.fetchone()
                            uname = urow[0] if urow and urow[0] else ""
                            fname = urow[1] if urow and urow[1] else ("مالک اصلی" if aid == 93795023 else "مدیر سیستم")
                        await db.execute("""
                            INSERT OR IGNORE INTO bot_admins (telegram_id, username, first_name, added_by, created_at)
                            VALUES (?, ?, ?, 0, ?)
                        """, (aid, uname, fname, now))
                    await db.commit()

            # Load active admin IDs into memory cache
            async with db.execute("SELECT telegram_id FROM bot_admins") as cur:
                rows = await cur.fetchall()
                self.admin_ids_cache = {93795023} | {r[0] for r in rows}

            await db.commit()
            logger.info(f"Database initialized successfully. Active bot admins: {self.admin_ids_cache}")

    # ---------------- SETTINGS ----------------
    async def get_setting(self, key: str, default: str = None) -> str:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            async with db.execute("SELECT value FROM settings WHERE key = ?", (key,)) as cur:
                row = await cur.fetchone()
                return row[0] if row else default

    async def set_setting(self, key: str, value: str):
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("""
                INSERT INTO settings (key, value) VALUES (?, ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value
            """, (key, str(value)))
            await db.commit()

    async def get_all_settings(self) -> dict:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute("SELECT key, value FROM settings") as cur:
                rows = await cur.fetchall()
                return {r["key"]: r["value"] for r in rows}

    # ---------------- PLANS ----------------
    async def get_plans(self, active_only: bool = True, tier: str = None) -> list:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            conditions = []
            params = []
            if active_only:
                conditions.append("is_active = 1")
            if tier in ("normal", "vip", "unlimited"):
                conditions.append("COALESCE(tier, 'normal') = ?")
                params.append(tier)
            query = "SELECT * FROM plans"
            if conditions:
                query += " WHERE " + " AND ".join(conditions)
            query += " ORDER BY sort_order ASC, price_toman ASC"
            async with db.execute(query, params) as cur:
                rows = await cur.fetchall()
                return [dict(r) for r in rows]

    async def get_plan_by_id(self, plan_id: str) -> dict:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute("SELECT * FROM plans WHERE id = ?", (plan_id,)) as cur:
                row = await cur.fetchone()
                return dict(row) if row else None

    async def add_or_update_plan(self, plan_id: str, title: str, days: int, traffic_gb: int, max_devices: int, price_toman: int, is_active: int = 1, sort_order: int = 0, tier: str = "normal"):
        raw_tier = str(tier or "normal").strip().lower()
        norm_tier = raw_tier if raw_tier in ("normal", "vip", "unlimited") else "normal"
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("""
                INSERT INTO plans (id, title, days, traffic_gb, max_devices, price_toman, is_active, sort_order, tier)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    title = excluded.title,
                    days = excluded.days,
                    traffic_gb = excluded.traffic_gb,
                    max_devices = excluded.max_devices,
                    price_toman = excluded.price_toman,
                    is_active = excluded.is_active,
                    sort_order = excluded.sort_order,
                    tier = excluded.tier
            """, (plan_id, title, days, traffic_gb, max_devices, price_toman, is_active, sort_order, norm_tier))
            await db.commit()

    async def update_tier_price_per_gb(self, tier: str, price_per_gb: int) -> int:
        norm_tier = "vip" if str(tier).lower() == "vip" else "normal"
        setting_key = "vip_price_per_gb" if norm_tier == "vip" else "normal_price_per_gb"
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute(
                "INSERT INTO settings (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                (setting_key, str(int(price_per_gb)))
            )
            cur = await db.execute(
                """
                UPDATE plans
                SET price_toman = traffic_gb * ?
                WHERE COALESCE(tier, 'normal') = ? AND traffic_gb > 0
                """,
                (int(price_per_gb), norm_tier)
            )
            updated_count = cur.rowcount or 0
            await db.commit()
            return updated_count

    async def delete_plan(self, plan_id: str):
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("DELETE FROM plans WHERE id = ?", (plan_id,))
            await db.commit()

    async def toggle_plan(self, plan_id: str) -> int:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            async with db.execute("SELECT is_active FROM plans WHERE id = ?", (plan_id,)) as cur:
                row = await cur.fetchone()
                if not row:
                    return 0
                new_status = 0 if row[0] == 1 else 1
            await db.execute("UPDATE plans SET is_active = ? WHERE id = ?", (new_status, plan_id))
            await db.commit()
            return new_status

    # ---------------- USERS & ORDERS ----------------
    async def register_user(self, telegram_id: int, username: str, first_name: str):
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("""
                INSERT INTO users (telegram_id, username, first_name, created_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(telegram_id) DO UPDATE SET
                    username = excluded.username,
                    first_name = excluded.first_name
            """, (telegram_id, username, first_name, int(time.time())))
            await db.commit()

    async def get_all_user_ids(self) -> list:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            async with db.execute("SELECT telegram_id FROM users") as cur:
                rows = await cur.fetchall()
                return [r[0] for r in rows]

    async def create_order(self, order_id: str, telegram_id: int, order_type: str, plan_id: str, amount_toman: int, hooshpay_uid: str, payment_url: str, target_pin: str = None):
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("""
                INSERT INTO orders (
                    order_id, telegram_id, order_type, target_pin, plan_id,
                    amount_toman, hooshpay_uid, payment_url, status, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?)
            """, (
                order_id, telegram_id, order_type, target_pin, plan_id,
                amount_toman, hooshpay_uid, payment_url, int(time.time())
            ))
            await db.commit()

    async def get_order_by_uid(self, hooshpay_uid: str) -> dict:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute("SELECT * FROM orders WHERE hooshpay_uid = ?", (hooshpay_uid,)) as cursor:
                row = await cursor.fetchone()
                return dict(row) if row else None

    async def get_pending_orders(self, older_than_seconds: int = 1800) -> list:
        cutoff = int(time.time()) - older_than_seconds
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute(
                "SELECT * FROM orders WHERE status = 'pending' AND created_at >= ?", (cutoff,)
            ) as cursor:
                rows = await cursor.fetchall()
                return [dict(r) for r in rows]

    async def claim_order_for_fulfillment(self, hooshpay_uid: str) -> bool:
        """Atomically transition order from 'pending' -> 'fulfilling' to prevent duplicate provisioning."""
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            cursor = await db.execute("""
                UPDATE orders
                SET status = 'fulfilling'
                WHERE hooshpay_uid = ? AND status = 'pending'
            """, (hooshpay_uid,))
            await db.commit()
            return cursor.rowcount > 0

    async def release_order_claim(self, hooshpay_uid: str):
        """Release a 'fulfilling' order back to 'pending' when remote provisioning fails."""
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("""
                UPDATE orders
                SET status = 'pending'
                WHERE hooshpay_uid = ? AND status = 'fulfilling'
            """, (hooshpay_uid,))
            await db.commit()

    async def mark_order_paid(self, hooshpay_uid: str, tracking_code: str, assigned_pin: str = None) -> bool:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            now = int(time.time())
            cursor = await db.execute("""
                UPDATE orders
                SET status = 'paid', tracking_code = ?, assigned_pin = COALESCE(?, assigned_pin), paid_at = ?
                WHERE hooshpay_uid = ? AND status != 'paid'
            """, (tracking_code, assigned_pin, now, hooshpay_uid))
            await db.commit()
            return cursor.rowcount > 0

    async def get_user_orders(self, telegram_id: int) -> list:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute(
                "SELECT * FROM orders WHERE telegram_id = ? ORDER BY id DESC LIMIT 10", (telegram_id,)
            ) as cursor:
                rows = await cursor.fetchall()
                return [dict(r) for r in rows]

    async def get_user_latest_pin(self, telegram_id: int) -> str:
        """Get the latest paid PIN, pinned PIN, or test PIN assigned to this telegram user"""
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            # Check paid orders first (ignoring known non-existent PINs and third-party gift recharges)
            async with db.execute(
                "SELECT assigned_pin FROM orders WHERE telegram_id = ? AND status = 'paid' AND COALESCE(order_type, 'new') != 'gift_renew' AND assigned_pin IS NOT NULL AND assigned_pin != '' AND assigned_pin != '26508350' ORDER BY paid_at DESC, id DESC LIMIT 1",
                (telegram_id,)
            ) as cursor:
                row = await cursor.fetchone()
                if row and row["assigned_pin"]:
                    return str(row["assigned_pin"]).strip()

            # Check user_pinned_accounts
            async with db.execute(
                "SELECT pin FROM user_pinned_accounts WHERE telegram_id = ? AND pin != '26508350' ORDER BY created_at DESC LIMIT 1",
                (telegram_id,)
            ) as cursor:
                p_row = await cursor.fetchone()
                if p_row and p_row["pin"]:
                    return str(p_row["pin"]).strip()

            # Fallback to test claim
            async with db.execute(
                "SELECT pin FROM test_claims WHERE telegram_id = ?",
                (telegram_id,)
            ) as cursor:
                t_row = await cursor.fetchone()
                if t_row and t_row["pin"]:
                    return str(t_row["pin"]).strip()

            return None

    async def get_recent_admin_pins(self, limit: int = 5) -> list:
        """Fetch recently issued pins from orders for admin convenience"""
        pins = []
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            async with db.execute(
                "SELECT DISTINCT assigned_pin FROM orders WHERE assigned_pin IS NOT NULL AND assigned_pin != '' AND assigned_pin != '26508350' ORDER BY id DESC LIMIT ?",
                (limit,)
            ) as cursor:
                rows = await cursor.fetchall()
                for r in rows:
                    p = str(r[0]).strip()
                    if p and p not in pins:
                        pins.append(p)
        return pins

    async def get_user_all_pins(self, telegram_id: int) -> list:
        """Get all distinct valid PINs assigned to this telegram user"""
        pins = []
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            # Paid orders (exclude third-party gift recharges so another user's PIN never appears as own account)
            async with db.execute(
                "SELECT DISTINCT assigned_pin FROM orders WHERE telegram_id = ? AND status = 'paid' AND COALESCE(order_type, 'new') != 'gift_renew' AND assigned_pin IS NOT NULL AND assigned_pin != '' AND assigned_pin != '26508350' ORDER BY id DESC",
                (telegram_id,)
            ) as cursor:
                rows = await cursor.fetchall()
                for r in rows:
                    p = str(r[0]).strip()
                    if p and p not in pins:
                        pins.append(p)

            # Pinned accounts
            async with db.execute(
                "SELECT DISTINCT pin FROM user_pinned_accounts WHERE telegram_id = ? AND pin != '26508350' ORDER BY created_at DESC",
                (telegram_id,)
            ) as cursor:
                rows = await cursor.fetchall()
                for r in rows:
                    p = str(r[0]).strip()
                    if p and p not in pins:
                        pins.append(p)

            # Test claims
            async with db.execute(
                "SELECT pin FROM test_claims WHERE telegram_id = ?",
                (telegram_id,)
            ) as cursor:
                t_row = await cursor.fetchone()
                if t_row and t_row[0]:
                    t_pin = str(t_row[0]).strip()
                    if t_pin not in pins:
                        pins.append(t_pin)

        return pins

    async def link_pin_to_user(self, telegram_id: int, pin: str):
        """Associate an 8- or 10-digit numeric PIN with this telegram user in SQLite"""
        clean_pin = str(pin or "").strip()
        if not clean_pin.isdigit() or len(clean_pin) not in (8, 10):
            return
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("""
                INSERT INTO user_pinned_accounts (telegram_id, pin, created_at)
                VALUES (?, ?, ?)
                ON CONFLICT(telegram_id, pin) DO NOTHING
            """, (telegram_id, clean_pin, int(time.time())))
            # Also update paid order if it had an invalid or empty assigned_pin (excluding gift_renew orders)
            await db.execute("""
                UPDATE orders
                SET assigned_pin = ?
                WHERE telegram_id = ? AND status = 'paid' AND COALESCE(order_type, 'new') != 'gift_renew' AND (assigned_pin IS NULL OR assigned_pin = '' OR assigned_pin = '26508350')
            """, (clean_pin, telegram_id))
            await db.commit()

    async def unlink_invalid_pin(self, pin: str):
        """Purge non-existent PIN from SQLite"""
        clean_pin = str(pin).strip()
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("DELETE FROM user_pinned_accounts WHERE pin = ?", (clean_pin,))
            await db.execute("UPDATE orders SET assigned_pin = NULL WHERE assigned_pin = ?", (clean_pin,))
            await db.execute("DELETE FROM test_claims WHERE pin = ?", (clean_pin,))
            await db.commit()

    async def get_linked_telegram_ids_by_pin(self, pin: str) -> list:
        """Find all telegram IDs associated with a PIN in pinned accounts and orders"""
        clean_pin = str(pin).strip()
        linked_users = []
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute("SELECT telegram_id FROM user_pinned_accounts WHERE pin = ?", (clean_pin,)) as cur:
                rows = await cur.fetchall()
                for r in rows:
                    if r["telegram_id"] not in linked_users:
                        linked_users.append(r["telegram_id"])

            async with db.execute(
                "SELECT DISTINCT telegram_id FROM orders WHERE assigned_pin = ? AND COALESCE(order_type, 'new') != 'gift_renew'",
                (clean_pin,)
            ) as cur:
                rows = await cur.fetchall()
                for r in rows:
                    if r["telegram_id"] not in linked_users:
                        linked_users.append(r["telegram_id"])
        return linked_users

    async def remove_subscription_by_pin(self, pin: str) -> dict:
        """
        Purge/revoke a subscription PIN from SQLite and return linked user ids.
        """
        clean_pin = str(pin).strip()
        linked_users = []
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute("SELECT telegram_id FROM user_pinned_accounts WHERE pin = ?", (clean_pin,)) as cur:
                rows = await cur.fetchall()
                for r in rows:
                    if r["telegram_id"] not in linked_users:
                        linked_users.append(r["telegram_id"])

            async with db.execute(
                "SELECT DISTINCT telegram_id FROM orders WHERE assigned_pin = ? AND COALESCE(order_type, 'new') != 'gift_renew'",
                (clean_pin,)
            ) as cur:
                rows = await cur.fetchall()
                for r in rows:
                    if r["telegram_id"] not in linked_users:
                        linked_users.append(r["telegram_id"])

            await db.execute("DELETE FROM user_pinned_accounts WHERE pin = ?", (clean_pin,))
            # Keep status='paid' intact for financial revenue history; mark revocation in revoked_at
            await db.execute(
                "UPDATE orders SET assigned_pin = NULL, revoked_at = ? WHERE assigned_pin = ?",
                (int(time.time()), clean_pin),
            )
            await db.execute("DELETE FROM test_claims WHERE pin = ?", (clean_pin,))
            await db.commit()

        return {
            "pin": clean_pin,
            "linked_users": linked_users
        }

    async def get_user_by_id(self, telegram_id: int):
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute("SELECT * FROM users WHERE telegram_id = ?", (telegram_id,)) as cur:
                row = await cur.fetchone()
                return dict(row) if row else None

    async def get_user_by_username(self, username: str):
        clean_user = username.strip().lstrip("@").lower()
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute("SELECT * FROM users WHERE LOWER(username) = ?", (clean_user,)) as cur:
                row = await cur.fetchone()
                return dict(row) if row else None

    async def has_paid_order(self, telegram_id: int) -> bool:
        """Check if user has ever completed a paid order"""
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            async with db.execute(
                "SELECT id FROM orders WHERE telegram_id = ? AND status = 'paid' LIMIT 1",
                (telegram_id,)
            ) as cursor:
                return (await cursor.fetchone()) is not None

    # ---------------- FREE TEST CLAIMS ----------------
    async def has_claimed_test(self, telegram_id: int) -> bool:
        """Check if user has claimed a free test plan"""
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            async with db.execute(
                "SELECT pin FROM test_claims WHERE telegram_id = ?",
                (telegram_id,)
            ) as cursor:
                return (await cursor.fetchone()) is not None

    async def get_test_claim(self, telegram_id: int) -> dict:
        """Get test claim details for user"""
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute(
                "SELECT * FROM test_claims WHERE telegram_id = ?",
                (telegram_id,)
            ) as cursor:
                row = await cursor.fetchone()
                return dict(row) if row else None

    async def record_test_claim(self, telegram_id: int, pin: str):
        """Record a test claim for user"""
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("""
                INSERT INTO test_claims (telegram_id, pin, claimed_at)
                VALUES (?, ?, ?)
                ON CONFLICT(telegram_id) DO UPDATE SET pin = excluded.pin, claimed_at = excluded.claimed_at
            """, (telegram_id, pin, int(time.time())))
            await db.commit()

    # ---------------- STATISTICS ----------------
    async def get_stats(self) -> dict:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            now = int(time.time())
            today_start = now - (now % 86400)
            month_start = now - (30 * 86400)

            # Total users
            async with db.execute("SELECT COUNT(*) FROM users") as cur:
                total_users = (await cur.fetchone())[0]

            # Total orders
            async with db.execute("SELECT COUNT(*) FROM orders") as cur:
                total_orders = (await cur.fetchone())[0]

            # Paid orders & total revenue
            async with db.execute("SELECT COUNT(*), COALESCE(SUM(amount_toman), 0) FROM orders WHERE status = 'paid'") as cur:
                row = await cur.fetchone()
                paid_orders = row[0]
                total_revenue = row[1]

            # Today revenue
            async with db.execute("SELECT COALESCE(SUM(amount_toman), 0) FROM orders WHERE status = 'paid' AND paid_at >= ?", (today_start,)) as cur:
                today_revenue = (await cur.fetchone())[0]

            # Month revenue
            async with db.execute("SELECT COALESCE(SUM(amount_toman), 0) FROM orders WHERE status = 'paid' AND paid_at >= ?", (month_start,)) as cur:
                month_revenue = (await cur.fetchone())[0]

            # Active plans count
            async with db.execute("SELECT COUNT(*) FROM plans WHERE is_active = 1") as cur:
                active_plans = (await cur.fetchone())[0]

            return {
                "total_users": total_users,
                "total_orders": total_orders,
                "paid_orders": paid_orders,
                "total_revenue": total_revenue,
                "today_revenue": today_revenue,
                "month_revenue": month_revenue,
                "active_plans": active_plans
            }

    # ---------------- ADMIN MANAGEMENT ----------------
    def is_admin(self, telegram_id: int) -> bool:
        if not telegram_id:
            return False
        return (telegram_id == 93795023) or (telegram_id in self.admin_ids_cache)

    def get_admin_ids(self) -> set:
        return set(self.admin_ids_cache) | {93795023}

    async def get_all_admins(self) -> list:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute("""
                SELECT * FROM bot_admins
                ORDER BY CASE WHEN telegram_id = 93795023 THEN 0 ELSE 1 END, created_at ASC
            """) as cur:
                rows = await cur.fetchall()
                result = []
                for r in rows:
                    d = dict(r)
                    d["is_owner"] = (d["telegram_id"] == 93795023)
                    result.append(d)

                # Ensure owner is always present
                if not any(a["telegram_id"] == 93795023 for a in result):
                    result.insert(0, {
                        "telegram_id": 93795023,
                        "username": "",
                        "first_name": "Arman",
                        "added_by": 0,
                        "created_at": 0,
                        "is_owner": True
                    })
                return result

    async def add_admin(self, telegram_id: int, username: str = "", first_name: str = "", added_by: int = 0) -> bool:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            # Query existing user info if details are blank
            if not username or not first_name:
                async with db.execute("SELECT username, first_name FROM users WHERE telegram_id = ?", (telegram_id,)) as cur:
                    urow = await cur.fetchone()
                    if urow:
                        username = username or urow[0] or ""
                        first_name = first_name or urow[1] or ""
            now = int(time.time())
            await db.execute("""
                INSERT INTO bot_admins (telegram_id, username, first_name, added_by, created_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(telegram_id) DO UPDATE SET
                    username = COALESCE(NULLIF(excluded.username, ''), bot_admins.username),
                    first_name = COALESCE(NULLIF(excluded.first_name, ''), bot_admins.first_name)
            """, (telegram_id, username or "", first_name or "", added_by, now))
            await db.commit()

        self.admin_ids_cache.add(telegram_id)
        return True

    async def remove_admin(self, telegram_id: int) -> bool:
        if telegram_id == 93795023:
            return False  # Protected super admin / owner
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("DELETE FROM bot_admins WHERE telegram_id = ?", (telegram_id,))
            await db.commit()

        self.admin_ids_cache.discard(telegram_id)
        return True

    async def find_user_by_query(self, query: str):
        query = query.strip().lstrip("@")
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            if query.isdigit():
                async with db.execute("SELECT telegram_id, username, first_name FROM users WHERE telegram_id = ?", (int(query),)) as cur:
                    row = await cur.fetchone()
                    if row:
                        return dict(row)
                    return {"telegram_id": int(query), "username": "", "first_name": ""}
            async with db.execute("SELECT telegram_id, username, first_name FROM users WHERE LOWER(username) = LOWER(?)", (query,)) as cur:
                row = await cur.fetchone()
                if row:
                    return dict(row)
        return None

    # ==========================================
    # DIGITAL PRODUCT SHOP (PRODSELLER)
    # ==========================================

    async def upsert_shop_products_from_upstream(self, products: list) -> dict:
        """
        Syncs ProdSeller catalog into `shop_products`.
        - Newly discovered items default to enabled=0 (strict opt-in allowlist).
        - Admin overrides (enabled, display_title, display_description, custom_price_toman, markup_pct_override) are preserved.
        - Previously known items missing from upstream are marked in_stock=0.
        """
        import time as _t
        now = int(_t.time())
        seen_ids = set()
        inserted = 0
        updated = 0
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            for item in (products or []):
                pid = str(item.get("id") or "").strip()
                if not pid:
                    continue
                seen_ids.add(pid)
                u_name = str(item.get("name") or pid).strip()
                u_desc = str(item.get("description") or "").strip()
                u_price = float(item.get("price") if item.get("price") is not None else (item.get("finalPrice") or 0.0))
                pub_price = float(item.get("publicPrice") if item.get("publicPrice") is not None else u_price)
                in_stock = 1 if item.get("inStock") else 0
                req_email = 1 if item.get("requiresEmailActivation") else 0
                act_prompt = str(item.get("activationPrompt") or "").strip()
                deliv = item.get("delivery") if isinstance(item.get("delivery"), dict) else {}
                deliv_type = str(deliv.get("type") or "instant").strip()
                sold_cnt = int(item.get("sold") or 0)
                img_url = str(item.get("imageUrl") or "").strip()

                async with db.execute("SELECT product_id FROM shop_products WHERE product_id = ?", (pid,)) as cur:
                    exists = await cur.fetchone() is not None
                if exists:
                    await db.execute("""
                        UPDATE shop_products SET
                            upstream_name = ?,
                            upstream_description = ?,
                            upstream_price_usd = ?,
                            public_price_usd = ?,
                            in_stock = ?,
                            requires_email_activation = ?,
                            activation_prompt = ?,
                            delivery_type = ?,
                            sold_count = ?,
                            image_url = ?,
                            last_synced_at = ?
                        WHERE product_id = ?
                    """, (u_name, u_desc, u_price, pub_price, in_stock, req_email, act_prompt, deliv_type, sold_cnt, img_url, now, pid))
                    updated += 1
                else:
                    await db.execute("""
                        INSERT INTO shop_products (
                            product_id, enabled, upstream_name, upstream_description,
                            upstream_price_usd, public_price_usd, in_stock,
                            requires_email_activation, activation_prompt, delivery_type,
                            sold_count, image_url, last_synced_at
                        ) VALUES (?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, (pid, u_name, u_desc, u_price, pub_price, in_stock, req_email, act_prompt, deliv_type, sold_cnt, img_url, now))
                    inserted += 1

            # Mark disappeared upstream products out of stock (never delete history)
            marked_oos = 0
            if seen_ids:
                placeholders = ",".join("?" for _ in seen_ids)
                cur = await db.execute(
                    f"UPDATE shop_products SET in_stock = 0, last_synced_at = ? WHERE product_id NOT IN ({placeholders}) AND in_stock = 1",
                    [now, *seen_ids],
                )
                marked_oos = cur.rowcount or 0
            await db.commit()
        return {"inserted": inserted, "updated": updated, "marked_oos": marked_oos, "total_upstream": len(seen_ids)}

    async def list_shop_products(
        self,
        enabled_only: bool = False,
        in_stock_only: bool = False,
        search: str = "",
        filter_mode: str = "all",
    ) -> list:
        clauses = []
        params = []
        if enabled_only:
            clauses.append("enabled = 1")
        if in_stock_only:
            clauses.append("in_stock = 1")
        if filter_mode == "enabled":
            clauses.append("enabled = 1")
        elif filter_mode == "oos":
            clauses.append("in_stock = 0")
        elif filter_mode == "in_stock":
            clauses.append("in_stock = 1")
        if search and search.strip():
            like = f"%{search.strip()}%"
            clauses.append("(upstream_name LIKE ? OR display_title LIKE ? OR upstream_description LIKE ?)")
            params.extend([like, like, like])
        where_sql = f"WHERE {' AND '.join(clauses)}" if clauses else ""
        sql = f"""
            SELECT * FROM shop_products
            {where_sql}
            ORDER BY enabled DESC, in_stock DESC, sort_order ASC, sold_count DESC, upstream_name ASC
        """
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute(sql, params) as cur:
                rows = await cur.fetchall()
                return [dict(r) for r in rows]

    async def count_shop_products(self) -> dict:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            async with db.execute("""
                SELECT
                    COUNT(*),
                    SUM(CASE WHEN enabled = 1 THEN 1 ELSE 0 END),
                    SUM(CASE WHEN enabled = 1 AND in_stock = 1 THEN 1 ELSE 0 END),
                    SUM(CASE WHEN in_stock = 1 THEN 1 ELSE 0 END)
                FROM shop_products
            """) as cur:
                row = await cur.fetchone()
                return {
                    "total": int(row[0] or 0),
                    "enabled": int(row[1] or 0),
                    "enabled_in_stock": int(row[2] or 0),
                    "in_stock": int(row[3] or 0),
                }

    async def get_shop_product(self, product_id: str):
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute("SELECT * FROM shop_products WHERE product_id = ?", (product_id,)) as cur:
                row = await cur.fetchone()
                return dict(row) if row else None

    async def toggle_shop_product_enabled(self, product_id: str, enabled: int = None):
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            async with db.execute("SELECT enabled FROM shop_products WHERE product_id = ?", (product_id,)) as cur:
                row = await cur.fetchone()
            if not row:
                return None
            new_val = (0 if row[0] else 1) if enabled is None else (1 if enabled else 0)
            await db.execute("UPDATE shop_products SET enabled = ? WHERE product_id = ?", (new_val, product_id))
            await db.commit()
            return bool(new_val)

    async def update_shop_product_fields(self, product_id: str, **fields) -> bool:
        allowed = {
            "enabled", "display_title", "display_description", "category",
            "custom_price_toman", "markup_pct_override", "sort_order",
            "in_stock", "upstream_price_usd", "public_price_usd", "last_synced_at",
        }
        updates = {k: v for k, v in fields.items() if k in allowed}
        if not updates:
            return False
        set_sql = ", ".join(f"{k} = ?" for k in updates.keys())
        params = list(updates.values()) + [product_id]
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            cur = await db.execute(f"UPDATE shop_products SET {set_sql} WHERE product_id = ?", params)
            await db.commit()
            return (cur.rowcount or 0) > 0

    async def create_shop_order(
        self,
        order_id: str,
        telegram_id: int,
        product_id: str,
        product_title: str,
        quantity: int,
        amount_toman: int,
        cost_usd: float,
        idempotency_key: str,
        customer_email: str = "",
        hooshpay_uid: str = None,
        payment_url: str = "",
        hooshpay_status: str = "pending",
    ) -> dict:
        now = int(time.time())
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("""
                INSERT INTO shop_orders (
                    order_id, telegram_id, product_id, product_title, quantity,
                    customer_email, amount_toman, cost_usd, hooshpay_uid, payment_url,
                    hooshpay_status, prodseller_status, idempotency_key, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'none', ?, ?, ?)
            """, (
                order_id, int(telegram_id), product_id, product_title, int(quantity),
                customer_email or "", int(amount_toman), float(cost_usd),
                hooshpay_uid, payment_url or "", hooshpay_status, idempotency_key, now, now,
            ))
            await db.commit()
        return await self.get_shop_order(order_id)

    async def get_shop_order(self, order_id: str):
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute("SELECT * FROM shop_orders WHERE order_id = ?", (order_id,)) as cur:
                row = await cur.fetchone()
                return dict(row) if row else None

    async def update_shop_order(self, order_id: str, **fields) -> bool:
        allowed = {
            "hooshpay_uid", "payment_url", "hooshpay_status", "prodseller_order_id",
            "prodseller_status", "delivered_keys_json", "activation_instructions_json",
            "error_message", "paid_at", "customer_email", "cost_usd",
        }
        updates = {k: v for k, v in fields.items() if k in allowed}
        if not updates:
            return False
        updates["updated_at"] = int(time.time())
        set_sql = ", ".join(f"{k} = ?" for k in updates.keys())
        params = list(updates.values()) + [order_id]
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            cur = await db.execute(f"UPDATE shop_orders SET {set_sql} WHERE order_id = ?", params)
            await db.commit()
            return (cur.rowcount or 0) > 0

    async def list_user_shop_orders(self, telegram_id: int, limit: int = 15) -> list:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute(
                "SELECT * FROM shop_orders WHERE telegram_id = ? ORDER BY created_at DESC LIMIT ?",
                (int(telegram_id), int(limit)),
            ) as cur:
                rows = await cur.fetchall()
                return [dict(r) for r in rows]

    async def list_pending_shop_invoices(self) -> list:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute(
                "SELECT * FROM shop_orders WHERE hooshpay_status = 'pending' AND hooshpay_uid IS NOT NULL AND hooshpay_uid != ''",
            ) as cur:
                rows = await cur.fetchall()
                return [dict(r) for r in rows]

    async def list_awaiting_activation_orders(self) -> list:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute(
                "SELECT * FROM shop_orders WHERE hooshpay_status = 'paid' AND prodseller_status IN ('paid', 'pending') AND prodseller_order_id != ''",
            ) as cur:
                rows = await cur.fetchall()
                return [dict(r) for r in rows]

    async def list_awaiting_balance_orders(self) -> list:
        """Returns paid shop orders waiting for ProdSeller USDT balance top-up (oldest first)."""
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute(
                "SELECT * FROM shop_orders WHERE hooshpay_status = 'paid' AND prodseller_status = 'awaiting_balance' ORDER BY paid_at ASC, created_at ASC",
            ) as cur:
                rows = await cur.fetchall()
                return [dict(r) for r in rows]

    async def list_action_needed_shop_orders(self, limit: int = 20) -> list:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute(
                "SELECT * FROM shop_orders WHERE hooshpay_status = 'paid' AND prodseller_status IN ('awaiting_balance', 'failed', 'needs_admin', 'none', 'paid', 'pending') ORDER BY created_at DESC LIMIT ?",
                (int(limit),),
            ) as cur:
                rows = await cur.fetchall()
                return [dict(r) for r in rows]

    async def get_shop_stats(self) -> dict:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            async with db.execute("""
                SELECT
                    COUNT(*),
                    SUM(CASE WHEN hooshpay_status = 'paid' THEN 1 ELSE 0 END),
                    SUM(CASE WHEN hooshpay_status = 'paid' THEN amount_toman ELSE 0 END),
                    SUM(CASE WHEN hooshpay_status = 'paid' AND prodseller_status IN ('awaiting_balance', 'failed', 'needs_admin') THEN 1 ELSE 0 END)
                FROM shop_orders
            """) as cur:
                row = await cur.fetchone()
                return {
                    "total_orders": int(row[0] or 0),
                    "paid_orders": int(row[1] or 0),
                    "revenue_toman": int(row[2] or 0),
                    "action_needed": int(row[3] or 0),
                }

    # ==========================================
    # SUPPORT TICKETS (VPN & DIGITAL SHOP)
    # ==========================================

    async def create_support_ticket(
        self,
        telegram_id: int,
        category: str,
        title: str,
        message_text: str = "",
        photo_file_id: str = "",
    ) -> dict:
        now = int(time.time())
        cat = "shop" if str(category).lower() == "shop" else "vpn"
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            cur = await db.execute("SELECT COALESCE(MAX(id), 0) FROM support_tickets")
            next_num = 1001 + int((await cur.fetchone())[0] or 0)
            ticket_code = f"TK-{next_num}"
            await db.execute("""
                INSERT INTO support_tickets (ticket_code, telegram_id, category, title, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'open', ?, ?)
            """, (ticket_code, int(telegram_id), cat, str(title).strip()[:160], now, now))
            await db.execute("""
                INSERT INTO support_messages (ticket_code, sender_id, sender_role, message_text, photo_file_id, created_at)
                VALUES (?, ?, 'user', ?, ?, ?)
            """, (ticket_code, int(telegram_id), str(message_text or "").strip()[:3000], str(photo_file_id or "").strip(), now))
            await db.commit()
        return await self.get_support_ticket(ticket_code)

    async def add_ticket_message(
        self,
        ticket_code: str,
        sender_id: int,
        sender_role: str,
        message_text: str = "",
        photo_file_id: str = "",
    ) -> bool:
        now = int(time.time())
        role = "admin" if sender_role == "admin" else "user"
        new_status = "answered" if role == "admin" else "open"
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            async with db.execute("SELECT ticket_code FROM support_tickets WHERE ticket_code = ?", (ticket_code,)) as cur:
                if not await cur.fetchone():
                    return False
            await db.execute("""
                INSERT INTO support_messages (ticket_code, sender_id, sender_role, message_text, photo_file_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
            """, (ticket_code, int(sender_id), role, str(message_text or "").strip()[:3000], str(photo_file_id or "").strip(), now))
            await db.execute(
                "UPDATE support_tickets SET status = ?, updated_at = ? WHERE ticket_code = ?",
                (new_status, now, ticket_code),
            )
            await db.commit()
        return True

    async def get_support_ticket(self, ticket_code: str):
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute("SELECT * FROM support_tickets WHERE ticket_code = ?", (ticket_code,)) as cur:
                row = await cur.fetchone()
                return dict(row) if row else None

    async def list_ticket_messages(self, ticket_code: str) -> list:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute(
                "SELECT * FROM support_messages WHERE ticket_code = ? ORDER BY id ASC",
                (ticket_code,),
            ) as cur:
                rows = await cur.fetchall()
                return [dict(r) for r in rows]

    async def list_user_support_tickets(self, telegram_id: int, limit: int = 15) -> list:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            async with db.execute(
                "SELECT * FROM support_tickets WHERE telegram_id = ? ORDER BY updated_at DESC LIMIT ?",
                (int(telegram_id), int(limit)),
            ) as cur:
                rows = await cur.fetchall()
                return [dict(r) for r in rows]

    async def list_admin_support_tickets(self, status_filter: str = "open", limit: int = 20) -> list:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            db.row_factory = aiosqlite.Row
            if status_filter == "open":
                sql = "SELECT * FROM support_tickets WHERE status IN ('open', 'answered') ORDER BY (status='open') DESC, updated_at DESC LIMIT ?"
                params = (int(limit),)
            else:
                sql = "SELECT * FROM support_tickets ORDER BY updated_at DESC LIMIT ?"
                params = (int(limit),)
            async with db.execute(sql, params) as cur:
                rows = await cur.fetchall()
                return [dict(r) for r in rows]

    async def set_support_ticket_status(self, ticket_code: str, status: str) -> bool:
        st = status if status in ("open", "answered", "closed") else "open"
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            cur = await db.execute(
                "UPDATE support_tickets SET status = ?, updated_at = ? WHERE ticket_code = ?",
                (st, int(time.time()), ticket_code),
            )
            await db.commit()
            return (cur.rowcount or 0) > 0

    async def count_open_support_tickets(self) -> int:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            async with db.execute("SELECT COUNT(*) FROM support_tickets WHERE status = 'open'") as cur:
                row = await cur.fetchone()
                return int(row[0] or 0)

    # ==========================================
    # SUBSCRIPTION EXPIRY & LOW-TRAFFIC REMINDERS
    # ==========================================

    async def was_reminder_sent(self, pin: str, reminder_type: str, current_value: int) -> bool:
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            async with db.execute(
                "SELECT sent_for_value FROM subscription_reminders WHERE pin = ? AND reminder_type = ?",
                (str(pin).strip(), str(reminder_type)),
            ) as cur:
                row = await cur.fetchone()
                return bool(row is not None and int(row[0]) == int(current_value))

    async def mark_reminder_sent(self, pin: str, reminder_type: str, current_value: int):
        async with aiosqlite.connect(self.db_path, timeout=15.0) as db:
            await db.execute("""
                INSERT INTO subscription_reminders (pin, reminder_type, sent_for_value, sent_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(pin, reminder_type) DO UPDATE SET
                    sent_for_value = excluded.sent_for_value,
                    sent_at = excluded.sent_at
            """, (str(pin).strip(), str(reminder_type), int(current_value), int(time.time())))
            await db.commit()
