import os
import sys
import tempfile
import types
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock

sys.path.insert(0, os.path.dirname(__file__))

try:
    import telegram  # noqa: F401
except ImportError:
    tg_mod = types.ModuleType("telegram")
    tg_mod.InlineKeyboardButton = lambda text, **kw: SimpleNamespace(text=text, **kw)
    tg_mod.InlineKeyboardMarkup = lambda inline_keyboard: SimpleNamespace(inline_keyboard=inline_keyboard)
    tg_mod.Update = object
    tg_const = types.ModuleType("telegram.constants")
    tg_const.ParseMode = SimpleNamespace(HTML="HTML", MARKDOWN="Markdown")
    tg_ext = types.ModuleType("telegram.ext")
    tg_ext.ContextTypes = SimpleNamespace(DEFAULT_TYPE=object)
    sys.modules["telegram"] = tg_mod
    sys.modules["telegram.constants"] = tg_const
    sys.modules["telegram.ext"] = tg_ext

import database
import support_tickets


class _FakeBot:
    def __init__(self):
        self.messages = []
        self.photos = []

    async def send_message(self, chat_id, text, **kw):
        self.messages.append({"chat_id": chat_id, "text": text, **kw})

    async def send_photo(self, chat_id, photo, caption="", **kw):
        self.photos.append({"chat_id": chat_id, "photo": photo, "caption": caption, **kw})


class SupportTicketTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        self.tmp.close()
        self.db = database.BotDatabase(db_path=self.tmp.name)
        await self.db.init_db()
        self.ctrl = support_tickets.SupportTicketController(db=self.db)
        self.bot = _FakeBot()
        support_tickets.TICKET_USER_STATES.clear()
        support_tickets.TICKET_ADMIN_STATES.clear()

    async def asyncTearDown(self):
        try:
            os.unlink(self.tmp.name)
        except Exception:
            pass

    async def test_full_ticket_lifecycle_with_photos_and_legacy_bot_link(self):
        user_id = 555666
        admin_id = 93795023

        # 1. Support Hub includes Create Ticket + Legacy Support Bot URL
        hub_msg = {}
        upd_hub = SimpleNamespace(
            effective_user=SimpleNamespace(id=user_id),
            callback_query=None,
            message=SimpleNamespace(reply_text=AsyncMock(side_effect=lambda text, **kw: hub_msg.update({"text": text, **kw}))),
        )
        await self.ctrl.show_support_hub(upd_hub, SimpleNamespace(bot=self.bot))
        hub_btns = [b for row in hub_msg["reply_markup"].inline_keyboard for b in row]
        self.assertTrue(any(getattr(b, "callback_data", "") == "sup_new" for b in hub_btns))
        self.assertTrue(any("t.me/Asanvpnsupport_bot" in getattr(b, "url", "") for b in hub_btns))

        # 2. User selects 'shop' category -> title prompt -> submits title
        fq_cat = SimpleNamespace(
            data="sup_cat:shop",
            from_user=SimpleNamespace(id=user_id),
            answer=AsyncMock(),
            edit_message_text=AsyncMock(),
        )
        await self.ctrl.callback_router(SimpleNamespace(callback_query=fq_cat, effective_user=fq_cat.from_user), SimpleNamespace(bot=self.bot))
        self.assertEqual(support_tickets.TICKET_USER_STATES[user_id]["state"], "waiting_title")
        self.assertEqual(support_tickets.TICKET_USER_STATES[user_id]["category"], "shop")

        upd_title = SimpleNamespace(
            effective_user=SimpleNamespace(id=user_id),
            message=SimpleNamespace(text="مشکل در فعال‌سازی Canva", caption=None, photo=[], reply_text=AsyncMock()),
        )
        self.assertTrue(await self.ctrl.handle_message_input(upd_title, SimpleNamespace(bot=self.bot)))
        self.assertEqual(support_tickets.TICKET_USER_STATES[user_id]["state"], "waiting_desc")

        # 3. User sends photo + caption description -> creates TK-1001 & alerts admin with photo
        upd_desc = SimpleNamespace(
            effective_user=SimpleNamespace(id=user_id),
            message=SimpleNamespace(
                text=None,
                caption="این اسکرین‌شات پرداخت منه",
                photo=[SimpleNamespace(file_id="small_id"), SimpleNamespace(file_id="big_photo_user")],
                reply_text=AsyncMock(),
            ),
        )
        self.assertTrue(await self.ctrl.handle_message_input(upd_desc, SimpleNamespace(bot=self.bot)))
        self.assertEqual(len(self.bot.photos), 1)
        self.assertEqual(self.bot.photos[0]["chat_id"], admin_id)
        self.assertEqual(self.bot.photos[0]["photo"], "big_photo_user")
        self.assertIn("TK-1001", self.bot.photos[0]["caption"])
        self.assertEqual(await self.db.count_open_support_tickets(), 1)

        # 4. Admin replies with photo + caption -> delivered to user & status='answered'
        fq_reply = SimpleNamespace(
            data="sup_adm_reply:TK-1001",
            from_user=SimpleNamespace(id=admin_id),
            answer=AsyncMock(),
            edit_message_text=AsyncMock(),
        )
        await self.ctrl.callback_router(SimpleNamespace(callback_query=fq_reply, effective_user=fq_reply.from_user), SimpleNamespace(bot=self.bot))
        upd_admin = SimpleNamespace(
            effective_user=SimpleNamespace(id=admin_id),
            message=SimpleNamespace(
                text=None,
                caption="فعال شد، اینم اسکرین‌شات تایید",
                photo=[SimpleNamespace(file_id="admin_photo_1")],
                reply_text=AsyncMock(),
            ),
        )
        self.assertTrue(await self.ctrl.handle_message_input(upd_admin, SimpleNamespace(bot=self.bot)))
        self.assertEqual((await self.db.get_support_ticket("TK-1001"))["status"], "answered")
        self.assertEqual(self.bot.photos[-1]["chat_id"], user_id)
        self.assertEqual(self.bot.photos[-1]["photo"], "admin_photo_1")
        self.assertEqual(await self.db.count_open_support_tickets(), 0)

        # 5. User closes or follows up -> follow-up flips back to open
        fq_ur = SimpleNamespace(
            data="sup_reply:TK-1001",
            from_user=SimpleNamespace(id=user_id),
            answer=AsyncMock(),
            edit_message_text=AsyncMock(),
        )
        await self.ctrl.callback_router(SimpleNamespace(callback_query=fq_ur, effective_user=fq_ur.from_user), SimpleNamespace(bot=self.bot))
        upd_uf = SimpleNamespace(
            effective_user=SimpleNamespace(id=user_id),
            message=SimpleNamespace(text="مرسی حل شد", caption=None, photo=[], reply_text=AsyncMock()),
        )
        self.assertTrue(await self.ctrl.handle_message_input(upd_uf, SimpleNamespace(bot=self.bot)))
        self.assertEqual((await self.db.get_support_ticket("TK-1001"))["status"], "open")

        # 6. Admin closes ticket -> user notified & status='closed'
        fq_cl = SimpleNamespace(
            data="sup_adm_close:TK-1001",
            from_user=SimpleNamespace(id=admin_id),
            answer=AsyncMock(),
            edit_message_text=AsyncMock(),
        )
        await self.ctrl.callback_router(SimpleNamespace(callback_query=fq_cl, effective_user=fq_cl.from_user), SimpleNamespace(bot=self.bot))
        self.assertEqual((await self.db.get_support_ticket("TK-1001"))["status"], "closed")
        self.assertTrue(any("بسته شد" in m["text"] for m in self.bot.messages if m["chat_id"] == user_id))


if __name__ == "__main__":
    unittest.main()
