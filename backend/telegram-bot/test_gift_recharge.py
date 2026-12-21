import asyncio
import os
import sys
import tempfile
import types
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

try:
    import telegram  # noqa: F401
except ImportError:
    for mod_name in ("qrcode",):
        if mod_name not in sys.modules:
            sys.modules[mod_name] = types.ModuleType(mod_name)
    tg_mod = types.ModuleType("telegram")

    class _Btn:
        def __init__(self, text, callback_data=None, **kw):
            self.text = text
            self.callback_data = callback_data
            self.kw = kw

    class _Markup:
        def __init__(self, inline_keyboard):
            self.inline_keyboard = inline_keyboard

    for attr in ("Update", "ReplyKeyboardMarkup", "KeyboardButton", "BotCommand",
                 "BotCommandScopeDefault", "BotCommandScopeChat", "MenuButtonCommands"):
        setattr(tg_mod, attr, type(attr, (), {"__init__": lambda self, *a, **kw: None}))
    tg_mod.InlineKeyboardButton = _Btn
    tg_mod.InlineKeyboardMarkup = _Markup
    tg_const = types.ModuleType("telegram.constants")
    tg_const.ParseMode = SimpleNamespace(HTML="HTML", MARKDOWN="Markdown")
    tg_err = types.ModuleType("telegram.error")
    tg_err.BadRequest = type("BadRequest", (Exception,), {})
    tg_ext = types.ModuleType("telegram.ext")
    for attr in ("Application", "CommandHandler", "MessageHandler", "CallbackQueryHandler", "filters", "ContextTypes"):
        setattr(tg_ext, attr, type(attr, (), {"DEFAULT_TYPE": object}))
    sys.modules["telegram"] = tg_mod
    sys.modules["telegram.constants"] = tg_const
    sys.modules["telegram.error"] = tg_err
    sys.modules["telegram.ext"] = tg_ext

import database
import main as bot_main


class GiftRechargeTests(unittest.TestCase):
    def test_mask_account_name(self):
        self.assertEqual(bot_main._mask_account_name(""), "کاربر آسان وی‌پی‌ان")
        self.assertEqual(bot_main._mask_account_name("ab"), "a*")
        self.assertEqual(bot_main._mask_account_name("Ali1"), "A**1")
        self.assertEqual(bot_main._mask_account_name("tg_2089538804"), "tg***04")

    def test_gift_renew_does_not_hijack_payer_account_or_ownership(self):
        async def run():
            with tempfile.TemporaryDirectory() as d:
                db = database.BotDatabase(os.path.join(d, "test.db"))
                await db.init_db()

                owner_id = 111111
                payer_id = 222222
                owner_pin = "1234567890"
                payer_pin = "9876543210"

                await db.register_user(owner_id, "owner", "Owner")
                await db.register_user(payer_id, "payer", "Payer")

                # Owner buys their own subscription
                await db.create_order("ORD_OWNER", owner_id, "new", "plan_10g", 50000, "HP_OWNER", "https://pay/1")
                await db.mark_order_paid("HP_OWNER", "TRK1", assigned_pin=owner_pin)
                await db.link_pin_to_user(owner_id, owner_pin)

                # Payer buys their own subscription
                await db.create_order("ORD_PAYER", payer_id, "new", "plan_10g", 50000, "HP_PAYER", "https://pay/2")
                await db.mark_order_paid("HP_PAYER", "TRK2", assigned_pin=payer_pin)
                await db.link_pin_to_user(payer_id, payer_pin)

                # Payer charges owner's PIN via gift_renew
                await db.create_order("ORD_GIFT", payer_id, "gift_renew", "plan_20g", 100000, "HP_GIFT", "https://pay/3", target_pin=owner_pin)
                await db.mark_order_paid("HP_GIFT", "TRK3", assigned_pin=owner_pin)

                # Payer's own PIN must remain payer_pin, never owner_pin
                self.assertEqual(await db.get_user_latest_pin(payer_id), payer_pin)
                self.assertEqual(await db.get_user_all_pins(payer_id), [payer_pin])

                # Owner lookup must list only owner_id, NOT payer_id
                self.assertEqual(await db.get_linked_telegram_ids_by_pin(owner_pin), [owner_id])

                # Revenue stats must still include the gift_renew paid order
                stats = await db.get_stats()
                self.assertEqual(stats["paid_orders"], 3)
                self.assertEqual(stats["total_revenue"], 200000)

                # Revoking owner_pin clears assigned_pin on gift order too, keeps status='paid', returns only owner_id
                removed = await db.remove_subscription_by_pin(owner_pin)
                self.assertEqual(removed["linked_users"], [owner_id])
                gift_order = await db.get_order_by_uid("HP_GIFT")
                self.assertEqual(gift_order["status"], "paid")
                self.assertIsNone(gift_order["assigned_pin"])
                self.assertIsNotNone(gift_order["revoked_at"])

        asyncio.run(run())

    def test_fulfill_gift_renew_skips_linking_and_notifies_owner(self):
        async def run():
            with tempfile.TemporaryDirectory() as d:
                temp_db = database.BotDatabase(os.path.join(d, "test.db"))
                await temp_db.init_db()

                owner_id = 333333
                payer_id = 444444
                target_pin = "5555666677"

                await temp_db.register_user(owner_id, "owner", "Owner")
                await temp_db.register_user(payer_id, "payer", "Payer")
                await temp_db.link_pin_to_user(owner_id, target_pin)

                await temp_db.create_order(
                    "GIFT_1", payer_id, "gift_renew", "plan_10g", 50000,
                    "HP_GIFT_1", "https://pay/gift", target_pin=target_pin
                )
                order = await temp_db.get_order_by_uid("HP_GIFT_1")

                sent_messages = []
                fake_bot = SimpleNamespace(
                    send_message=AsyncMock(side_effect=lambda **kw: sent_messages.append(kw))
                )
                fake_ctx = SimpleNamespace(bot=fake_bot)

                with patch.object(bot_main, "db", temp_db), \
                     patch.object(bot_main.worker, "get_user_by_pin", AsyncMock(return_value={
                         "pin": target_pin, "name": "tg_333333", "subscription_tier": "normal", "telegram_id": owner_id
                     })), \
                     patch.object(bot_main.worker, "extend_user", AsyncMock(return_value={
                         "status": "success", "new_expires_at": 1900000000, "traffic_total_bytes": 20 * 1024**3
                     })), \
                     patch.object(bot_main, "notify_admins", AsyncMock()):
                    ok = await bot_main.fulfill_paid_order(fake_ctx, order, "TRK-GIFT-1")

                self.assertTrue(ok)
                # Payer MUST NOT have target_pin linked
                self.assertEqual(await temp_db.get_user_all_pins(payer_id), [])
                # Owner MUST still be the sole owner
                self.assertEqual(await temp_db.get_linked_telegram_ids_by_pin(target_pin), [owner_id])
                # Both payer and owner were notified
                chat_ids = [m["chat_id"] for m in sent_messages]
                self.assertIn(payer_id, chat_ids)
                self.assertIn(owner_id, chat_ids)
                # Owner notice must not leak payer's telegram_id
                owner_msgs = [m["text"] for m in sent_messages if m["chat_id"] == owner_id]
                self.assertTrue(any("توسط کاربر دیگری شارژ شد" in t and str(payer_id) not in t for t in owner_msgs))

        asyncio.run(run())

    def test_resolve_pin_ownership_auto_detects_third_party_on_renew(self):
        async def run():
            with tempfile.TemporaryDirectory() as d:
                temp_db = database.BotDatabase(os.path.join(d, "test.db"))
                await temp_db.init_db()
                await temp_db.link_pin_to_user(1001, "4444555566")

                with patch.object(bot_main, "db", temp_db):
                    # Third party typing owned PIN via normal renew flow -> auto-detected as gift
                    is_gift, owners = await bot_main._resolve_pin_ownership(2002, "4444555566", {"telegram_id": 1001}, force_gift=False)
                    self.assertTrue(is_gift)
                    self.assertEqual(owners, [1001])

                    # Owner typing own PIN -> not gift
                    is_gift, owners = await bot_main._resolve_pin_ownership(1001, "4444555566", {"telegram_id": 1001}, force_gift=False)
                    self.assertFalse(is_gift)
                    self.assertEqual(owners, [])

                    # Unowned PIN via explicit gift flow -> gift
                    is_gift, owners = await bot_main._resolve_pin_ownership(2002, "7777888899", {}, force_gift=True)
                    self.assertTrue(is_gift)
                    self.assertEqual(owners, [])

                    # Unowned PIN via regular renew flow -> keeps legacy self-renew linking
                    is_gift, owners = await bot_main._resolve_pin_ownership(2002, "7777888899", {}, force_gift=False)
                    self.assertFalse(is_gift)
                    self.assertEqual(owners, [])

        asyncio.run(run())


if __name__ == "__main__":
    unittest.main()
