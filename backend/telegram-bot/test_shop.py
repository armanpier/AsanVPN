import asyncio
import json
import os
import sys
import tempfile
import types
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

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
import prodseller
import shop_handlers


class _FakeBot:
    def __init__(self):
        self.sent = []

    async def send_message(self, chat_id, text, **kwargs):
        self.sent.append({"chat_id": chat_id, "text": text, "kwargs": kwargs})


class ShopTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        self.tmp.close()
        self.db = database.BotDatabase(db_path=self.tmp.name)
        await self.db.init_db()
        self.hooshpay = MagicMock()
        self.ps = MagicMock(spec=prodseller.ProdSellerClient)
        self.ps.is_configured = True
        self.ctrl = shop_handlers.ShopController(db=self.db, hooshpay=self.hooshpay, prodseller=self.ps)
        self.bot = _FakeBot()

    async def asyncTearDown(self):
        try:
            os.unlink(self.tmp.name)
        except Exception:
            pass

    def test_pricing_formula_default_100pct_and_overrides(self):
        res = prodseller.compute_sell_price_toman(1.0, 290500, markup_pct=100, round_to=1000)
        self.assertEqual(res["cost_toman"], 290500)
        self.assertEqual(res["sell_toman"], 581000)
        self.assertEqual(res["profit_toman"], 290500)

        # Rounding up to 1,000
        res2 = prodseller.compute_sell_price_toman(0.25, 290500, markup_pct=100, round_to=1000)
        self.assertEqual(res2["sell_toman"], 146000)

        # Fixed price override
        res3 = prodseller.compute_sell_price_toman(1.0, 290500, markup_pct=100, custom_price_toman=500000)
        self.assertEqual(res3["sell_toman"], 500000)

    def test_parse_arzdigital_persian_digits(self):
        sample_html = '<span data-irt-symbol class="pulser-toman-tether"><span class="arz-irt-price" dir="rtl"><span dir="auto">۲۹۰,۴۸۹</span></span></span>'
        self.assertEqual(prodseller._parse_arzdigital_toman_html(sample_html), 290489)
        self.assertIsNone(prodseller._parse_arzdigital_toman_html("<html>no price</html>"))

    async def test_opt_in_sync_preserves_overrides_and_marks_missing_oos(self):
        items_v1 = [
            {"id": "p1", "name": "Claude API", "price": 1.35, "publicPrice": 1.45, "inStock": True, "requiresEmailActivation": False},
            {"id": "p2", "name": "NordVPN", "price": 1.15, "publicPrice": 1.2, "inStock": True, "requiresEmailActivation": False},
        ]
        r1 = await self.db.upsert_shop_products_from_upstream(items_v1)
        self.assertEqual(r1["inserted"], 2)
        # Newly synced products MUST default to disabled (enabled=0)
        self.assertEqual(await self.db.list_shop_products(enabled_only=True), [])

        # Admin enables p1 and sets custom Persian title
        await self.db.toggle_shop_product_enabled("p1", enabled=1)
        await self.db.update_shop_product_fields("p1", display_title="کلود API اختصاصی", custom_price_toman=900000)

        # Second sync: p1 price updated, p2 disappeared
        items_v2 = [
            {"id": "p1", "name": "Claude API", "price": 1.50, "publicPrice": 1.60, "inStock": True, "requiresEmailActivation": False},
        ]
        r2 = await self.db.upsert_shop_products_from_upstream(items_v2)
        self.assertEqual(r2["marked_oos"], 1)
        p1 = await self.db.get_shop_product("p1")
        self.assertEqual(p1["enabled"], 1)
        self.assertEqual(p1["display_title"], "کلود API اختصاصی")
        self.assertEqual(p1["custom_price_toman"], 900000)
        self.assertAlmostEqual(p1["upstream_price_usd"], 1.50)
        p2 = await self.db.get_shop_product("p2")
        self.assertEqual(p2["in_stock"], 0)

        # Storefront shows only enabled & in-stock
        visible = await self.db.list_shop_products(enabled_only=True, in_stock_only=True)
        self.assertEqual([p["product_id"] for p in visible], ["p1"])

    async def test_live_availability_blocks_oos_low_balance_and_loss(self):
        await self.db.upsert_shop_products_from_upstream([
            {"id": "p1", "name": "Claude API", "price": 1.0, "inStock": True}
        ])
        await self.db.toggle_shop_product_enabled("p1", enabled=1)
        prod = await self.db.get_shop_product("p1")

        # Case 1: Out of stock upstream
        self.ps.get_product = AsyncMock(return_value={"id": "p1", "price": 1.0, "stock": 0})
        chk1 = await self.ctrl.check_live_availability(prod, quantity=1, bot=self.bot)
        self.assertFalse(chk1["ok"])
        self.assertEqual((await self.db.get_shop_product("p1"))["in_stock"], 0)

        # Case 2: In stock, insufficient USDT balance -> ALLOWED to issue invoice, flagged low_balance=True, admin alerted!
        self.ps.get_product = AsyncMock(return_value={"id": "p1", "price": 1.0, "stock": 10})
        self.ps.get_balance = AsyncMock(return_value={"balance": 0.5})
        chk2 = await self.ctrl.check_live_availability(prod, quantity=1, bot=self.bot)
        self.assertTrue(chk2["ok"])
        self.assertTrue(chk2["low_balance"])
        self.assertTrue(len(self.bot.sent) >= 1)

        # Case 3: Price drift causes loss against fixed price override
        await self.db.update_shop_product_fields("p1", custom_price_toman=300000)
        prod_fixed = await self.db.get_shop_product("p1")
        self.ps.get_product = AsyncMock(return_value={"id": "p1", "price": 2.0, "stock": 10})
        self.ps.get_balance = AsyncMock(return_value={"balance": 50.0})
        chk3 = await self.ctrl.check_live_availability(prod_fixed, quantity=1, bot=self.bot)
        self.assertFalse(chk3["ok"])

        # Case 4: Healthy
        await self.db.update_shop_product_fields("p1", custom_price_toman=None)
        prod_ok = await self.db.get_shop_product("p1")
        chk4 = await self.ctrl.check_live_availability(prod_ok, quantity=1, bot=self.bot)
        self.assertTrue(chk4["ok"])

    async def test_fulfillment_instant_idempotent_activation_and_402(self):
        # 1. Instant delivery with Idempotency-Key & private instructions
        await self.db.create_shop_order(
            order_id="SHP1",
            telegram_id=12345,
            product_id="p1",
            product_title="Claude API",
            quantity=1,
            amount_toman=600000,
            cost_usd=1.0,
            idempotency_key="asan_shop_SHP1",
            hooshpay_uid="HP1",
            hooshpay_status="paid",
        )
        self.ps.create_order = AsyncMock(return_value={
            "orderId": "PS1",
            "status": "delivered",
            "deliveredKey": "sk-secret-key-123",
            "activationInstructions": ["Use proxy US"],
        })
        res1 = await self.ctrl.fulfill_paid_shop_order(self.bot, "SHP1")
        self.assertTrue(res1["ok"])
        self.ps.create_order.assert_awaited_once_with(
            product_id="p1", quantity=1, email=None, idempotency_key="asan_shop_SHP1"
        )
        o1 = await self.db.get_shop_order("SHP1")
        self.assertEqual(o1["prodseller_status"], "delivered")
        buyer_msgs = [m for m in self.bot.sent if m["chat_id"] == 12345]
        self.assertTrue(any("sk-secret-key-123" in m["text"] and "Use proxy US" in m["text"] for m in buyer_msgs))

        # 2. Email activation: paid -> polled delivered
        await self.db.create_shop_order(
            order_id="SHP2",
            telegram_id=12345,
            product_id="p_canva",
            product_title="Canva Pro",
            quantity=1,
            customer_email="buyer@gmail.com",
            amount_toman=400000,
            cost_usd=0.6,
            idempotency_key="asan_shop_SHP2",
            hooshpay_uid="HP2",
            hooshpay_status="paid",
        )
        self.ps.create_order = AsyncMock(return_value={"orderId": "PS2", "status": "paid"})
        res2 = await self.ctrl.fulfill_paid_shop_order(self.bot, "SHP2")
        self.assertEqual(res2["status"], "paid")
        self.ps.get_order = AsyncMock(return_value={"orderId": "PS2", "status": "delivered", "deliveredKey": "INVITE-OK"})
        res2b = await self.ctrl.poll_activation_order(self.bot, "SHP2")
        self.assertEqual(res2b["status"], "delivered")
        self.assertEqual((await self.db.get_shop_order("SHP2"))["prodseller_status"], "delivered")

        # 3. 402 Insufficient Balance -> awaiting_balance + exact 30m-2h message + auto-fulfill on top-up!
        self.bot.sent.clear()
        await self.db.create_shop_order(
            order_id="SHP3",
            telegram_id=12345,
            product_id="p1",
            product_title="Claude API",
            quantity=1,
            amount_toman=600000,
            cost_usd=1.0,
            idempotency_key="asan_shop_SHP3",
            hooshpay_uid="HP3",
            hooshpay_status="paid",
        )
        self.ps.create_order = AsyncMock(
            side_effect=prodseller.ProdSellerInsufficientBalanceError("no balance", 402, "موجودی کافی نیست")
        )
        res3 = await self.ctrl.fulfill_paid_shop_order(self.bot, "SHP3")
        self.assertFalse(res3["ok"])
        self.assertEqual(res3["status"], "awaiting_balance")
        self.assertEqual((await self.db.get_shop_order("SHP3"))["prodseller_status"], "awaiting_balance")
        buyer_msgs3 = [m for m in self.bot.sent if m["chat_id"] == 12345]
        self.assertTrue(any("۳۰ دقیقه الی ۲ ساعت" in m["text"] and "تیکت پشتیبانی" in m["text"] for m in buyer_msgs3))
        admin_msgs = [m for m in self.bot.sent if m["chat_id"] == 93795023]
        self.assertTrue(len(admin_msgs) >= 1)

        # Now admin tops up to $5 -> auto_retry_awaiting_balance fulfills SHP3 automatically!
        self.bot.sent.clear()
        self.ps.get_balance = AsyncMock(return_value={"balance": 5.0})
        self.ps.create_order = AsyncMock(return_value={"orderId": "PS3", "status": "delivered", "deliveredKey": "KEY-AFTER-TOPUP"})
        await self.ctrl.auto_retry_awaiting_balance(SimpleNamespace(bot=self.bot))
        self.assertEqual((await self.db.get_shop_order("SHP3"))["prodseller_status"], "delivered")
        self.assertTrue(any("KEY-AFTER-TOPUP" in m["text"] for m in self.bot.sent if m["chat_id"] == 12345))

    async def test_prodseller_client_headers_and_errors(self):
        client = prodseller.ProdSellerClient(api_key="psk_unit_test", base_url="https://prodseller.com/v1")
        captured = {}

        class _FakeResp:
            def __init__(self, status_code, payload):
                self.status_code = status_code
                self._payload = payload
                self.text = json.dumps(payload)

            def json(self):
                return self._payload

        class _FakeAsyncClient:
            def __init__(self, *a, **kw):
                pass

            async def __aenter__(self):
                return self

            async def __aexit__(self, *a):
                return False

            async def request(self, method, url, headers=None, json=None, params=None):
                captured["method"] = method
                captured["url"] = url
                captured["headers"] = headers
                captured["json"] = json
                return _FakeResp(200, {"orderId": "ORD1", "status": "delivered", "deliveredKey": "K1"})

        with patch.object(prodseller.httpx, "AsyncClient", _FakeAsyncClient):
            out = await client.create_order("p1", quantity=1, idempotency_key="idem_99")
            self.assertEqual(out["deliveredKey"], "K1")
            self.assertEqual(captured["headers"]["X-API-Key"], "psk_unit_test")
            self.assertEqual(captured["headers"]["Idempotency-Key"], "idem_99")

        # 409 error mapping
        fake_409 = _FakeResp(409, {"error": "out of stock"})
        with self.assertRaises(prodseller.ProdSellerOutOfStockError):
            client._raise_for_status(fake_409)

    def test_esc_rich_unescapes_html_entities_safely(self):
        self.assertEqual(
            shop_handlers._esc_rich("Setup &amp; Usage Guide <script>"),
            "Setup &amp; Usage Guide &lt;script&gt;",
        )
        # Verify double-escape is gone (&amp; -> & -> escaped once as &amp;, NOT &amp;amp;)
        self.assertNotIn("&amp;amp;", shop_handlers._esc_rich("Web Search &amp; Deep Research"))

    async def test_email_activation_confirmation_and_full_description(self):
        long_desc = ("Line 1: Setup &amp; Guide\n" + ("X" * 900) + "\nEND_WARNING_NO_REFUND")
        await self.db.upsert_shop_products_from_upstream([
            {
                "id": "p_canva",
                "name": "Canva Pro 2 yrs",
                "description": long_desc,
                "price": 0.6,
                "inStock": True,
                "requiresEmailActivation": True,
            }
        ])
        await self.db.toggle_shop_product_enabled("p_canva", enabled=1)

        # 1. Detail view must NOT truncate at 500 chars and must not double-escape &amp;
        detail_msg = {}
        fake_q = SimpleNamespace(
            data="shop_item:p_canva",
            from_user=SimpleNamespace(id=777),
            answer=AsyncMock(),
            edit_message_text=AsyncMock(side_effect=lambda text, **kw: detail_msg.update({"text": text, **kw})),
        )
        upd = SimpleNamespace(callback_query=fake_q, effective_user=fake_q.from_user)
        await self.ctrl.show_product_detail(upd, SimpleNamespace(bot=self.bot), "p_canva")
        self.assertIn("END_WARNING_NO_REFUND", detail_msg["text"])
        self.assertNotIn("&amp;amp;", detail_msg["text"])

        # 2. Email input must pause for confirmation instead of creating invoice immediately
        shop_handlers.SHOP_USER_STATES[777] = {"state": "waiting_email", "product_id": "p_canva"}
        reply_mock = AsyncMock()
        upd_txt = SimpleNamespace(
            effective_user=SimpleNamespace(id=777),
            message=SimpleNamespace(text="user@example.com", reply_text=reply_mock),
        )
        consumed = await self.ctrl.handle_text_input(upd_txt, SimpleNamespace(bot=self.bot))
        self.assertTrue(consumed)
        self.assertEqual(shop_handlers.SHOP_USER_STATES[777]["state"], "confirming_email")
        self.assertEqual(shop_handlers.SHOP_USER_STATES[777]["email"], "user@example.com")
        self.assertIn("user@example.com", reply_mock.await_args.args[0])

        # 3. Delivered message includes guide button
        order = await self.db.create_shop_order(
            order_id="SHP_G",
            telegram_id=777,
            product_id="p_canva",
            product_title="Canva Pro",
            quantity=1,
            amount_toman=350000,
            cost_usd=0.6,
            idempotency_key="idem_g",
            hooshpay_status="paid",
        )
        await self.ctrl._send_delivered_message(self.bot, 777, order)
        kb = self.bot.sent[-1]["kwargs"]["reply_markup"]
        callbacks = [btn.callback_data for row in kb.inline_keyboard for btn in row if hasattr(btn, "callback_data")]
        self.assertIn("shop_guide:p_canva", callbacks)

    async def test_grouped_inline_shop_vs_classic_toggle(self):
        await self.db.upsert_shop_products_from_upstream([
            {"id": "c1", "name": "API CLAUDE 10M", "price": 0.65, "inStock": True},
            {"id": "c2", "name": "API CLAUDE 50M", "price": 2.20, "inStock": True},
            {"id": "s1", "name": "Zoom Pro 14D", "price": 0.60, "inStock": True},
        ])
        for pid in ("c1", "c2", "s1"):
            await self.db.toggle_shop_product_enabled(pid, enabled=1)

        # Inline mode: groups Claude (2 plans) into blue folder, Zoom as direct green button
        await self.db.set_setting("ui_menu_style", "inline")
        cap_inline = {}
        fq = SimpleNamespace(
            data="shop_home:0",
            from_user=SimpleNamespace(id=777),
            answer=AsyncMock(),
            edit_message_text=AsyncMock(side_effect=lambda text, **kw: cap_inline.update({"text": text, **kw})),
        )
        await self.ctrl.show_shop_home(SimpleNamespace(callback_query=fq, effective_user=fq.from_user), SimpleNamespace(bot=self.bot))
        cbs_inline = [b.callback_data for row in cap_inline["reply_markup"].inline_keyboard for b in row if hasattr(b, "callback_data")]
        self.assertIn("shop_grp:claude", cbs_inline)
        self.assertIn("shop_item:s1", cbs_inline)
        self.assertNotIn("shop_item:c1", cbs_inline)

        # Classic mode: flat direct buttons (reversible!)
        await self.db.set_setting("ui_menu_style", "classic")
        cap_classic = {}
        fq2 = SimpleNamespace(
            data="shop_home:0",
            from_user=SimpleNamespace(id=777),
            answer=AsyncMock(),
            edit_message_text=AsyncMock(side_effect=lambda text, **kw: cap_classic.update({"text": text, **kw})),
        )
        await self.ctrl.show_shop_home(SimpleNamespace(callback_query=fq2, effective_user=fq2.from_user), SimpleNamespace(bot=self.bot))
        cbs_classic = [b.callback_data for row in cap_classic["reply_markup"].inline_keyboard for b in row if hasattr(b, "callback_data")]
        self.assertIn("shop_item:c1", cbs_classic)
        self.assertNotIn("shop_grp:claude", cbs_classic)


if __name__ == "__main__":
    unittest.main()
