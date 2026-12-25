import os
import sys
import tempfile
import types
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock

sys.path.insert(0, os.path.dirname(__file__))

try:
    import telegram  # noqa: F401
except ImportError:
    for mod_name in ("qrcode",):
        if mod_name not in sys.modules:
            sys.modules[mod_name] = types.ModuleType(mod_name)
    tg_mod = types.ModuleType("telegram")
    tg_mod.InlineKeyboardButton = lambda text, **kw: SimpleNamespace(text=text, **kw)
    tg_mod.InlineKeyboardMarkup = lambda inline_keyboard: SimpleNamespace(inline_keyboard=inline_keyboard)
    for attr in ("Update", "ReplyKeyboardMarkup", "ReplyKeyboardRemove", "KeyboardButton", "BotCommand",
                 "BotCommandScopeDefault", "BotCommandScopeChat", "MenuButtonCommands"):
        setattr(tg_mod, attr, type(attr, (), {"__init__": lambda self, *a, **kw: None}))
    tg_const = types.ModuleType("telegram.constants")
    tg_const.ParseMode = SimpleNamespace(HTML="HTML", MARKDOWN="Markdown")
    tg_err = types.ModuleType("telegram.error")
    tg_err.BadRequest = Exception
    tg_err.Forbidden = Exception
    tg_err.NetworkError = Exception
    tg_err.TimedOut = Exception
    tg_ext = types.ModuleType("telegram.ext")
    for attr in ("Application", "CommandHandler", "CallbackQueryHandler", "MessageHandler", "filters"):
        setattr(tg_ext, attr, object)
    tg_ext.ContextTypes = SimpleNamespace(DEFAULT_TYPE=object)
    sys.modules["telegram"] = tg_mod
    sys.modules["telegram.constants"] = tg_const
    sys.modules["telegram.error"] = tg_err
    sys.modules["telegram.ext"] = tg_ext

import database
import sub_reminders

GB = 1024 ** 3


class _FakeBot:
    def __init__(self):
        self.sent = []

    async def send_message(self, chat_id, text, **kw):
        self.sent.append({"chat_id": chat_id, "text": text, **kw})


class SubRemindersTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        self.tmp.close()
        self.db = database.BotDatabase(db_path=self.tmp.name)
        await self.db.init_db()
        self.worker = MagicMock()
        self.ctrl = sub_reminders.SubscriptionReminderController(db=self.db, worker=self.worker)
        self.bot = _FakeBot()

    async def asyncTearDown(self):
        try:
            os.unlink(self.tmp.name)
        except Exception:
            pass

    def test_evaluate_thresholds_and_exclusions(self):
        now = 1_800_000_000
        # 1. Expiring in 10 hours on normal 30-day plan -> BOTH expiring_1d and low_traffic_1g
        u1 = {
            "pin": "2089538804",
            "active": True,
            "created_at": now - 86400 * 29,
            "expires_at": now + 3600 * 10,
            "traffic_total_bytes": 10 * GB,
            "traffic_remaining_bytes": int(0.6 * GB),
            "subscription_tier": "normal",
        }
        res = sub_reminders.evaluate_user_reminders(u1, now_ts=now)
        self.assertEqual([x[0] for x in res], ["expiring_1d", "low_traffic_1g"])

        # 2. Unlimited tier with 0 total -> NEVER low_traffic_1g
        u_unlim = dict(u1, subscription_tier="unlimited", traffic_total_bytes=0, traffic_remaining_bytes=-1, expires_at=now + 86400 * 10)
        self.assertEqual(sub_reminders.evaluate_user_reminders(u_unlim, now_ts=now), [])

        # 3. Brand-new 1-day/1-GB free test plan -> skipped until 12h old & >1GB total
        u_test = {
            "pin": "1111222233",
            "active": True,
            "created_at": now - 300,
            "expires_at": now + 86100,
            "traffic_total_bytes": 1 * GB,
            "traffic_remaining_bytes": 1 * GB,
            "subscription_tier": "normal",
        }
        self.assertEqual(sub_reminders.evaluate_user_reminders(u_test, now_ts=now), [])

        # 4. Already expired / exhausted / inactive -> skipped
        u_exp = dict(u1, expires_at=now - 10, traffic_remaining_bytes=0)
        self.assertEqual(sub_reminders.evaluate_user_reminders(u_exp, now_ts=now), [])

    async def test_deduplication_and_auto_reset_after_renewal(self):
        now = 1_800_000_000
        u = {
            "pin": "2089538804",
            "telegram_id": 777888,
            "active": True,
            "created_at": now - 86400 * 29,
            "expires_at": now + 3600 * 12,
            "traffic_total_bytes": 10 * GB,
            "traffic_remaining_bytes": int(0.8 * GB),
            "subscription_tier": "normal",
        }
        self.worker.get_all_users = AsyncMock(return_value=[u])

        # First run sends BOTH (expiry + low traffic) once
        r1 = await self.ctrl.scan_and_send(self.bot, now_ts=now)
        self.assertEqual(r1["sent"], 2)

        # Second run in same cycle sends 0 (no spam!)
        r2 = await self.ctrl.scan_and_send(self.bot, now_ts=now + 1800)
        self.assertEqual(r2["sent"], 0)

        # After user renews (+30 days, +10 GB), next time they drop to <=1d / <=1GB it reminds again!
        u_next = dict(u, expires_at=now + 86400 * 30 + 3600 * 12, traffic_total_bytes=20 * GB)
        self.worker.get_all_users = AsyncMock(return_value=[u_next])
        r3 = await self.ctrl.scan_and_send(self.bot, now_ts=now + 86400 * 30)
        self.assertEqual(r3["sent"], 2)


if __name__ == "__main__":
    unittest.main()
