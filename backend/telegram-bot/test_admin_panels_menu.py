import asyncio
import importlib.util
import pathlib
import sys
import types
import unittest
from unittest import mock

BOT_DIR = pathlib.Path(__file__).resolve().parent
MAIN_PY = BOT_DIR / "main.py"


def _load_bot_main():
    sys.path.insert(0, str(BOT_DIR))
    # Stub telegram/external modules if running in a lightweight test env without python-telegram-bot
    try:
        import telegram  # noqa: F401
        import httpx  # noqa: F401
    except ImportError:
        for mod_name in ("dotenv", "aiosqlite", "qrcode", "httpx"):
            if mod_name not in sys.modules:
                m = types.ModuleType(mod_name)
                if mod_name == "dotenv":
                    m.load_dotenv = lambda *a, **kw: None
                sys.modules[mod_name] = m

        tg_mod = types.ModuleType("telegram")

        class _Btn:
            def __init__(self, text, callback_data=None, **kw):
                self.text = text
                self.callback_data = callback_data

        class _Markup:
            def __init__(self, inline_keyboard):
                self.inline_keyboard = inline_keyboard

        for attr in ("Update", "ReplyKeyboardMarkup", "KeyboardButton", "BotCommand",
                     "BotCommandScopeDefault", "BotCommandScopeChat", "MenuButtonCommands"):
            setattr(tg_mod, attr, type(attr, (), {}))
        tg_mod.InlineKeyboardButton = _Btn
        tg_mod.InlineKeyboardMarkup = _Markup

        tg_const = types.ModuleType("telegram.constants")
        tg_const.ParseMode = types.SimpleNamespace(HTML="HTML", MARKDOWN="Markdown")

        tg_err = types.ModuleType("telegram.error")
        tg_err.BadRequest = type("BadRequest", (Exception,), {})

        tg_ext = types.ModuleType("telegram.ext")
        for attr in ("Application", "CommandHandler", "MessageHandler", "CallbackQueryHandler", "filters"):
            setattr(tg_ext, attr, type(attr, (), {}))
        tg_ext.ContextTypes = types.SimpleNamespace(DEFAULT_TYPE=object)

        sys.modules["telegram"] = tg_mod
        sys.modules["telegram.constants"] = tg_const
        sys.modules["telegram.error"] = tg_err
        sys.modules["telegram.ext"] = tg_ext

    spec = importlib.util.spec_from_file_location("asanvpn_bot_main_test", str(MAIN_PY))
    mod = importlib.util.module_from_spec(spec)
    with mock.patch("dotenv.load_dotenv", lambda *a, **kw: None, create=True):
        spec.loader.exec_module(mod)
    return mod


class _FakeQuery:
    def __init__(self):
        self.answers = []
        self.edits = []

    async def answer(self, text=None, show_alert=False):
        self.answers.append((text, show_alert))

    async def edit_message_text(self, text, reply_markup=None, parse_mode=None):
        self.edits.append((text, reply_markup, parse_mode))


class _FakeUpdate:
    def __init__(self, user_id=1):
        self.effective_user = types.SimpleNamespace(id=user_id)
        self.callback_query = _FakeQuery()
        self.effective_message = None


class AdminPanelsMenuTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.bot = _load_bot_main()

    def _sample_panels(self):
        return [
            {
                "id": "panel_3xui_default",
                "name": "سرور ۳X-UI اصلی",
                "type": "3xui",
                "priority": 1,
                "url": "https://85.202.207.115:14393/eX6Vvc2csV2GKtzmPF",
                "normalEnabled": True,
                "vipEnabled": False,
                "unlimitedEnabled": True,
                "autoSync": True,
            },
            {
                "id": "panel_pasarguard_default",
                "name": "پاسارگاد (PasarGuard)",
                "type": "pasarguard",
                "priority": 1,  # intentional duplicate from live DB
                "url": "https://irtun.darklink.ir",
                "normalEnabled": True,
                "vipEnabled": True,
                "unlimitedEnabled": False,
                "autoSync": True,
            },
            {
                "id": "panel_goguard_default",
                "name": "سرور گوگارد (GoGuard Core)",
                "type": "goguard",
                "priority": 3,
                "url": "https://core.erfjab.com",
                "normalEnabled": True,
                "vipEnabled": True,
                "unlimitedEnabled": False,
                "autoSync": True,
            },
        ]

    def test_overview_renders_clean_text_full_width_buttons_and_duplicate_fix(self):
        panels = self._sample_panels()
        fake_upd = _FakeUpdate(user_id=999)
        fake_ctx = types.SimpleNamespace()

        async def _get_panels():
            return [dict(p) for p in panels]

        with (
            mock.patch.object(self.bot, "is_admin", return_value=True),
            mock.patch.object(self.bot.worker, "get_panels", side_effect=_get_panels),
        ):
            asyncio.run(self.bot.admin_panels_menu(fake_upd, fake_ctx))

        self.assertEqual(len(fake_upd.callback_query.edits), 1)
        text, markup, parse_mode = fake_upd.callback_query.edits[0]
        self.assertEqual(parse_mode, "HTML")
        # Secret 3X-UI path must NOT leak or wrap; only host shown
        self.assertNotIn("eX6Vvc2csV2GKtzmPF", text)
        self.assertIn("85.202.207.115:14393", text)
        self.assertIn("یکدست‌سازی", text)

        rows = markup.inline_keyboard
        # First 3 panel buttons are single-button rows (100% full width -> never truncated)
        for i in range(3):
            self.assertEqual(len(rows[i]), 1)
            self.assertLessEqual(len(rows[i][0].callback_data.encode("utf-8")), 64)
            self.assertLessEqual(len(rows[i][0].text), 40)

        # Duplicate normalize button present because priority=1 duplicated
        self.assertEqual(rows[3][0].callback_data, "pnl_normalize")

    def test_detail_view_and_atomic_priority_reorder(self):
        state = self._sample_panels()
        saved_calls = []

        async def _get_panels():
            return [dict(p) for p in state]

        async def _save_panel(p):
            saved_calls.append(dict(p))
            for idx, cur in enumerate(state):
                if cur["id"] == p["id"]:
                    state[idx] = dict(p)
            return p

        fake_upd = _FakeUpdate(user_id=999)
        fake_ctx = types.SimpleNamespace()

        with (
            mock.patch.object(self.bot, "is_admin", return_value=True),
            mock.patch.object(self.bot.worker, "get_panels", side_effect=_get_panels),
            mock.patch.object(self.bot.worker, "save_panel", side_effect=_save_panel),
        ):
            # Move GoGuard (position 3) directly to priority #1
            asyncio.run(self.bot.admin_set_panel_priority(fake_upd, fake_ctx, "panel_goguard_default", target_pos=1))

        # Order and priorities must now be strictly unique 1, 2, 3
        state.sort(key=lambda x: x["priority"])
        self.assertEqual([p["id"] for p in state], [
            "panel_goguard_default",
            "panel_3xui_default",
            "panel_pasarguard_default",
        ])
        self.assertEqual([p["priority"] for p in state], [1, 2, 3])
        # Callback data sizes stay <= 64 bytes
        _text, detail_markup, _ = fake_upd.callback_query.edits[-1]
        for row in detail_markup.inline_keyboard:
            for btn in row:
                self.assertLessEqual(len(btn.callback_data.encode("utf-8")), 64)

    def test_toggle_tier_and_ping_latency_key(self):
        state = self._sample_panels()

        async def _get_panels():
            return [dict(p) for p in state]

        async def _save_panel(p):
            for idx, cur in enumerate(state):
                if cur["id"] == p["id"]:
                    state[idx] = dict(p)
            return p

        async def _test_panel(p):
            return {"ok": True, "latency": 127, "message": "اتصال موفق (127ms)"}

        fake_upd = _FakeUpdate(user_id=999)
        fake_ctx = types.SimpleNamespace()

        with (
            mock.patch.object(self.bot, "is_admin", return_value=True),
            mock.patch.object(self.bot.worker, "get_panels", side_effect=_get_panels),
            mock.patch.object(self.bot.worker, "save_panel", side_effect=_save_panel),
            mock.patch.object(self.bot.worker, "test_panel", side_effect=_test_panel),
        ):
            asyncio.run(self.bot.admin_toggle_panel_flag(fake_upd, fake_ctx, "panel_3xui_default", "vip"))
            self.assertTrue(state[0]["vipEnabled"])
            asyncio.run(self.bot.admin_test_panel_handler(fake_upd, fake_ctx, "panel_3xui_default"))

        detail_text, _, _ = fake_upd.callback_query.edits[-1]
        self.assertIn("۱۲۷ms", detail_text)
        self.assertNotIn("نامشخص", detail_text)


if __name__ == "__main__":
    unittest.main()
