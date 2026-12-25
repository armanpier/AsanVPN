import logging
import time
from typing import Optional

from telegram import InlineKeyboardButton, InlineKeyboardMarkup
from telegram.constants import ParseMode
from telegram.ext import ContextTypes

logger = logging.getLogger("SubReminders")

ONE_DAY_SEC = 86400
ONE_GB_BYTES = 1024 ** 3
MIN_AGE_FOR_EXPIRY_REMINDER_SEC = 12 * 3600  # Avoid warning right after claiming a 1-day test plan


def evaluate_user_reminders(user: dict, now_ts: Optional[int] = None) -> list:
    """
    Pure evaluator returning list of (reminder_type, sent_for_value, detail_dict) for an active VPN user:
    - 'expiring_1d': 0 < (expires_at - now) <= 24h (and account older than 12h)
    - 'low_traffic_1g': finite quota > 1GB, 0 < remaining <= 1GB (never triggers for unlimited accounts)
    """
    now = int(now_ts if now_ts is not None else time.time())
    if not isinstance(user, dict):
        return []
    pin = str(user.get("pin") or "").strip()
    if not (pin.isdigit() and len(pin) in (8, 10)):
        return []
    if user.get("active", True) is False:
        return []

    triggers = []
    expires_at = int(user.get("expires_at") or 0)
    created_at = int(user.get("created_at") or 0)
    if expires_at > 1_000_000_000:
        rem_sec = expires_at - now
        if 0 < rem_sec <= ONE_DAY_SEC and (created_at <= 0 or (now - created_at) >= MIN_AGE_FOR_EXPIRY_REMINDER_SEC):
            hours_left = max(1, (rem_sec + 3599) // 3600)
            triggers.append(("expiring_1d", expires_at, {"hours_left": hours_left}))

    tier = str(user.get("subscription_tier") or "normal").strip().lower()
    total_b = int(user.get("traffic_total_bytes") or 0)
    rem_raw = user.get("traffic_remaining_bytes")
    is_unlimited = (tier == "unlimited") or (total_b <= 0) or (rem_raw is not None and int(rem_raw) < 0)
    if not is_unlimited and total_b > ONE_GB_BYTES and rem_raw is not None:
        rem_b = int(rem_raw)
        if 0 < rem_b <= ONE_GB_BYTES:
            rem_mb = max(1, rem_b // (1024 * 1024))
            triggers.append(("low_traffic_1g", total_b, {"remaining_mb": rem_mb}))

    return triggers


class SubscriptionReminderController:
    def __init__(self, db, worker):
        self.db = db
        self.worker = worker

    async def _collect_recipient_ids(self, pin: str, user: dict) -> list:
        ids = []
        raw_tid = str(user.get("telegram_id") or "").strip()
        if raw_tid.isdigit() and int(raw_tid) > 0:
            ids.append(int(raw_tid))
        for linked_tid in await self.db.get_linked_telegram_ids_by_pin(pin):
            if linked_tid > 0 and linked_tid not in ids:
                ids.append(linked_tid)
        return ids

    async def scan_and_send(self, bot, dry_run: bool = False, now_ts: Optional[int] = None) -> dict:
        now = int(now_ts if now_ts is not None else time.time())
        users = await self.worker.get_all_users()
        checked = 0
        matched = []
        sent = 0

        for u in users:
            checked += 1
            pin = str(u.get("pin") or "").strip()
            triggers = evaluate_user_reminders(u, now_ts=now)
            if not triggers:
                continue
            recipients = await self._collect_recipient_ids(pin, u)
            if not recipients:
                continue
            for r_type, sent_val, detail in triggers:
                if await self.db.was_reminder_sent(pin, r_type, sent_val):
                    continue
                matched.append({"pin": pin, "type": r_type, "recipients": recipients, "detail": detail})
                if dry_run:
                    continue
                if r_type == "expiring_1d":
                    hrs = detail["hours_left"]
                    text = (
                        "⏰ <b>یادآوری پایان اعتبار اشتراک</b>\n"
                        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
                        f"تنها حدود <b>{hrs} ساعت</b> (کمتر از ۱ روز) از اعتبار اشتراک شما باقی مانده است.\n"
                        f"🔑 کد اشتراک: <code>{pin}</code>\n\n"
                        "💡 با تمدید پیش از پایان اعتبار، حجم و روزهای باقی‌مانده شما به‌صورت <b>تجمعی</b> حفظ می‌شوند و قطعی نخواهید داشت."
                    )
                else:
                    rem_mb = detail["remaining_mb"]
                    text = (
                        "⚠️ <b>هشدار اتمام حجم اشتراک</b>\n"
                        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
                        f"حجم باقی‌مانده اشتراک شما کمتر از ۱ گیگابایت (حدود <b>{rem_mb:,} مگابایت</b>) است.\n"
                        f"🔑 کد اشتراک: <code>{pin}</code>\n\n"
                        "💡 برای جلوگیری از قطع اتصال، هم‌اکنون اشتراک خود را به‌صورت <b>تجمعی</b> شارژ یا تمدید کنید."
                    )
                kb = InlineKeyboardMarkup([
                    [InlineKeyboardButton("🔄 تمدید و شارژ فوری", callback_data=f"renew_pin_direct:{pin}", style="success")],
                    [InlineKeyboardButton("📊 مشاهده وضعیت اشتراک", callback_data=f"status_view_pin:{pin}")],
                ])
                delivered_any = False
                for chat_id in recipients:
                    try:
                        await bot.send_message(
                            chat_id=chat_id,
                            text=text,
                            parse_mode=ParseMode.HTML,
                            reply_markup=kb,
                        )
                        delivered_any = True
                        sent += 1
                    except Exception as e:
                        logger.warning(f"[Reminders] Failed sending {r_type} for {pin} to {chat_id}: {e}")
                if delivered_any:
                    await self.db.mark_reminder_sent(pin, r_type, sent_val)

        return {"checked": checked, "matched": matched, "sent": sent}

    async def check_and_send_reminders(self, context: ContextTypes.DEFAULT_TYPE):
        try:
            res = await self.scan_and_send(context.bot, dry_run=False)
            if res["sent"] > 0:
                logger.info(f"[Reminders] Sent {res['sent']} renewal reminders (checked {res['checked']} users).")
        except Exception as e:
            logger.warning(f"[Reminders] Scheduled check failed: {e}")
