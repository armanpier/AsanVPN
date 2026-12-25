import asyncio
import html
import json
import logging
import re
import secrets
import time
from typing import Optional

from telegram import InlineKeyboardButton, InlineKeyboardMarkup, Update
from telegram.constants import ParseMode
from telegram.ext import CallbackQueryHandler, ContextTypes

from prodseller import (
    ProdSellerClient,
    ProdSellerError,
    ProdSellerInsufficientBalanceError,
    ProdSellerOutOfStockError,
    compute_sell_price_toman,
    fetch_arzdigital_usdt_toman,
)

logger = logging.getLogger("ShopHandlers")

PAGE_SIZE = 8
EMAIL_RE = re.compile(r"^[^@\s]+@[^@\s]+\.[^@\s]+$")
PERSIAN_DIGITS = str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789")

# Smart category grouping rules matching ProdSeller's clean folder-style inline UI
SHOP_GROUP_RULES = [
    ("claude", "Claude AI", "🧠", ("api claude",)),
    ("codex", "ChatGPT Codex", "🤖", ("codex",)),
    ("chatgpt", "ChatGPT", "🤖", ("chatgpt",)),
    ("elevenlabs", "ElevenLabs API", "🎙", ("elevenlabs",)),
    ("notion", "Notion", "📝", ("notion",)),
    ("autodesk", "Autodesk", "📐", ("autodesk",)),
    ("capcut", "CapCut Pro", "🎬", ("capcut",)),
    ("muse", "Muse AI", "✨", ("muse",)),
    ("vidiq", "vidIQ", "📊", ("vidiq",)),
    ("canva", "Canva", "🎨", ("canva",)),
    ("adobe_pdf", "Adobe & PDF", "📄", ("adobe acrobat", "ilovepdf", "pdf2go")),
]


def _classify_shop_group(prod: dict) -> Optional[tuple]:
    name_l = str(prod.get("upstream_name") or "").lower()
    for key, label, icon, keywords in SHOP_GROUP_RULES:
        if any(k in name_l for k in keywords):
            return (key, label, icon)
    return None


def _short_price_toman(amount: int) -> str:
    if amount >= 1_000_000:
        val = amount / 1_000_000
        return f"{val:.2f}".rstrip("0").rstrip(".") + "M ت"
    if amount >= 1_000:
        return f"{amount // 1_000:,}k ت"
    return f"{amount:,} ت"

# In-memory wizard states for shop flows (keyed by telegram user_id)
SHOP_USER_STATES: dict = {}
SHOP_ADMIN_STATES: dict = {}
SHOP_ADMIN_FILTERS: dict = {}  # user_id -> {"filter": "all"|"enabled"|"oos", "search": "", "page": 0}
_FULFILL_LOCKS: dict = {}  # order_id -> asyncio.Lock
_LAST_LOW_BALANCE_ALERT_AT = 0


def _esc(val) -> str:
    return html.escape(str(val or ""))


def _esc_rich(val) -> str:
    """Unescapes upstream HTML entities (e.g. &amp; -> &) before escaping safely for Telegram HTML mode."""
    return html.escape(html.unescape(str(val or "")))


def _parse_int_input(raw: str) -> Optional[int]:
    cleaned = re.sub(r"[,٬_\s]", "", str(raw or "").translate(PERSIAN_DIGITS))
    if cleaned.isdigit():
        return int(cleaned)
    return None


def _parse_float_input(raw: str) -> Optional[float]:
    cleaned = re.sub(r"[,٬_\s%]", "", str(raw or "").translate(PERSIAN_DIGITS))
    try:
        return float(cleaned)
    except Exception:
        return None


def _product_title(prod: dict) -> str:
    custom = str(prod.get("display_title") or "").strip()
    return custom if custom else str(prod.get("upstream_name") or prod.get("product_id") or "")


def _short_label(text: str, max_len: int = 34) -> str:
    t = " ".join(str(text or "").split())
    return t if len(t) <= max_len else t[: max_len - 1] + "…"


def _extract_delivered_keys(order_resp: dict) -> list:
    keys = []
    d_keys = order_resp.get("deliveredKeys")
    if isinstance(d_keys, list):
        keys.extend(str(k) for k in d_keys if k is not None and str(k).strip())
    single = order_resp.get("deliveredKey")
    if single is not None and str(single).strip() and str(single) not in keys:
        keys.append(str(single))
    return keys


def _extract_activation_instructions(order_resp: dict) -> list:
    inst = order_resp.get("activationInstructions")
    if isinstance(inst, list):
        return [str(x).strip() for x in inst if x is not None and str(x).strip()]
    if isinstance(inst, str) and inst.strip():
        return [inst.strip()]
    return []


class ShopController:
    def __init__(self, db, hooshpay, prodseller: Optional[ProdSellerClient] = None):
        self.db = db
        self.hooshpay = hooshpay
        self.ps = prodseller or ProdSellerClient()

    def _is_admin(self, user_id: int) -> bool:
        return self.db.is_admin(user_id)

    async def get_pricing_settings(self) -> dict:
        enabled = (await self.db.get_setting("shop_enabled", "1")) == "1"
        rate = int(float(await self.db.get_setting("shop_usdt_toman_rate", "290500") or 290500))
        markup = float(await self.db.get_setting("shop_default_markup_pct", "100") or 100)
        round_to = int(float(await self.db.get_setting("shop_round_to_toman", "1000") or 1000))
        min_profit = int(float(await self.db.get_setting("shop_min_profit_toman", "0") or 0))
        low_bal = float(await self.db.get_setting("shop_low_balance_usd", "5") or 5)
        return {
            "enabled": enabled,
            "usdt_rate": max(1, rate),
            "default_markup_pct": markup,
            "round_to": max(1, round_to),
            "min_profit_toman": max(0, min_profit),
            "low_balance_usd": max(0.0, low_bal),
        }

    def price_for_product(self, prod: dict, settings: dict, override_usd: Optional[float] = None) -> dict:
        cost_usd = float(override_usd if override_usd is not None else (prod.get("upstream_price_usd") or 0.0))
        markup = (
            float(prod["markup_pct_override"])
            if prod.get("markup_pct_override") is not None
            else float(settings["default_markup_pct"])
        )
        custom_price = prod.get("custom_price_toman")
        return compute_sell_price_toman(
            cost_usd=cost_usd,
            usdt_rate=settings["usdt_rate"],
            markup_pct=markup,
            round_to=settings["round_to"],
            min_profit_toman=settings["min_profit_toman"],
            custom_price_toman=int(custom_price) if custom_price else None,
        )

    async def notify_admins(self, bot, text: str, reply_markup: Optional[InlineKeyboardMarkup] = None):
        for aid in self.db.get_admin_ids():
            try:
                await bot.send_message(
                    chat_id=aid,
                    text=text,
                    parse_mode=ParseMode.HTML,
                    reply_markup=reply_markup,
                    disable_web_page_preview=True,
                )
            except Exception as e:
                logger.warning(f"[Shop] Failed notifying admin {aid}: {e}")

    async def check_live_availability(self, prod: dict, quantity: int = 1, bot=None) -> dict:
        """
        Live pre-enable / pre-checkout availability & balance guard.
        Returns {"ok": bool, "reason": str, "live_price_usd": float, "in_stock": bool, "balance_usd": float|None}.
        """
        pid = prod["product_id"]
        settings = await self.get_pricing_settings()
        try:
            live = await self.ps.get_product(pid)
        except ProdSellerError as e:
            return {"ok": False, "reason": e.user_message_fa, "live_price_usd": float(prod.get("upstream_price_usd") or 0), "in_stock": False, "balance_usd": None}
        except Exception as e:
            logger.warning(f"[Shop] Live product check error {pid}: {e}")
            return {"ok": False, "reason": "خطا در بررسی لحظه‌ای موجودی محصول.", "live_price_usd": float(prod.get("upstream_price_usd") or 0), "in_stock": False, "balance_usd": None}

        # ProdSeller /products/:id returns "stock" (int or None for custom) or "inStock"
        raw_stock = live.get("stock")
        if "inStock" in live:
            in_stock = bool(live.get("inStock"))
        elif raw_stock is None:
            in_stock = True
        else:
            in_stock = int(raw_stock or 0) >= int(quantity)

        if raw_stock is not None and isinstance(raw_stock, (int, float)) and int(raw_stock) < int(quantity):
            in_stock = False

        live_price = float(
            live.get("price") if live.get("price") is not None else (live.get("finalPrice") or prod.get("upstream_price_usd") or 0.0)
        )
        await self.db.update_shop_product_fields(
            pid,
            in_stock=1 if in_stock else 0,
            upstream_price_usd=live_price,
            public_price_usd=float(live.get("publicPrice") if live.get("publicPrice") is not None else live_price),
            last_synced_at=int(time.time()),
        )

        if not in_stock:
            return {
                "ok": False,
                "reason": "این محصول در حال حاضر ناموجود است.",
                "live_price_usd": live_price,
                "in_stock": False,
                "stock": raw_stock,
                "balance_usd": None,
            }

        # Check live USDT balance (warn admins on low balance, DO NOT block checkout — paid orders queue safely!)
        low_balance = False
        bal_usd = None
        try:
            bal_info = await self.ps.get_balance()
            bal_usd = float(bal_info.get("balance") or 0.0)
        except Exception as e:
            logger.warning(f"[Shop] Live balance check warning: {e}")

        total_cost_usd = round(live_price * int(quantity), 4)
        if bal_usd is not None and bal_usd < total_cost_usd:
            low_balance = True
            global _LAST_LOW_BALANCE_ALERT_AT
            if bot and (time.time() - _LAST_LOW_BALANCE_ALERT_AT) > 1800:
                _LAST_LOW_BALANCE_ALERT_AT = time.time()
                await self.notify_admins(
                    bot,
                    "⚠️ <b>هشدار موجودی کم فروشگاه دیجیتال (ProdSeller)</b>\n\n"
                    f"کاربری در حال ثبت سفارش <b>{_esc_rich(_product_title(prod))}</b> است اما موجودی کافی نیست.\n"
                    f"💰 موجودی فعلی: <b>${bal_usd:.2f}</b>\n"
                    f"💵 هزینه مورد نیاز: <b>${total_cost_usd:.2f}</b>\n"
                    "پس از پرداخت مشتری، سفارش در صف انتظار می‌ماند و با شارژ حساب به‌صورت خودکار تکمیل می‌شود.",
                )

        # Price-drift guard: prevent selling below live upstream cost
        pricing = self.price_for_product(prod, settings, override_usd=live_price)
        if pricing["sell_toman"] <= pricing["cost_toman"]:
            if bot:
                await self.notify_admins(
                    bot,
                    "⚠️ <b>تغییر قیمت تامین‌کننده (توقف فروش جهت جلوگیری از ضرر)</b>\n\n"
                    f"محصول: <b>{_esc_rich(_product_title(prod))}</b>\n"
                    f"قیمت خرید فعلی: <b>${live_price:.2f}</b> ({pricing['cost_toman']:,} تومان)\n"
                    f"قیمت فروش ثبت‌شده: <b>{pricing['sell_toman']:,} تومان</b>\n"
                    "لطفاً قیمت یا درصد سود را در پنل مدیریت فروشگاه اصلاح کنید.",
                )
            return {
                "ok": False,
                "reason": "قیمت این محصول در حال به‌روزرسانی است. لطفاً کمی بعد دوباره بررسی فرمایید.",
                "live_price_usd": live_price,
                "in_stock": True,
                "stock": raw_stock,
                "balance_usd": bal_usd,
                "low_balance": low_balance,
            }

        return {
            "ok": True,
            "reason": "",
            "live_price_usd": live_price,
            "in_stock": True,
            "stock": raw_stock,
            "balance_usd": bal_usd,
            "low_balance": low_balance,
            "pricing": pricing,
        }

    # ---------------- CUSTOMER UI ----------------

    async def show_shop_home(self, update: Update, context: ContextTypes.DEFAULT_TYPE, page: int = 0):
        user_id = update.effective_user.id
        SHOP_USER_STATES.pop(user_id, None)
        settings = await self.get_pricing_settings()

        if not settings["enabled"] and not self._is_admin(user_id):
            msg = "🛍 فروشگاه محصولات دیجیتال موقتاً غیرفعال است. لطفاً کمی بعد دوباره سر بزنید."
            kb = InlineKeyboardMarkup([[InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home")]])
            if update.callback_query:
                await update.callback_query.edit_message_text(msg, reply_markup=kb)
            else:
                await update.message.reply_text(msg, reply_markup=kb)
            return

        # Only show enabled AND currently in-stock products to customers!
        products = await self.db.list_shop_products(enabled_only=True, in_stock_only=True)
        if not products:
            text = (
                "🛍 <b>فروشگاه اکانت، لایسنس و API</b>\n"
                "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
                "در حال حاضر محصول موجودی برای فروش فعال نیست. به‌زودی محصولات جدید اضافه خواهد شد."
            )
            kb_rows = [
                [InlineKeyboardButton("📦 سفارش‌های دیجیتال من", callback_data="shop_my_orders")],
                [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home")],
            ]
            if self._is_admin(user_id):
                kb_rows.insert(0, [InlineKeyboardButton("⚙️ مدیریت و انتخاب محصولات (ادمین)", callback_data="shop_admin")])
            kb = InlineKeyboardMarkup(kb_rows)
            if update.callback_query:
                await update.callback_query.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
            else:
                await update.message.reply_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
            return

        ui_style = await self.db.get_setting("ui_menu_style", "inline")
        if ui_style == "inline":
            await self._show_grouped_shop_home(update, products, settings)
            return

        total_pages = max(1, (len(products) + PAGE_SIZE - 1) // PAGE_SIZE)
        page = max(0, min(page, total_pages - 1))
        chunk = products[page * PAGE_SIZE : (page + 1) * PAGE_SIZE]

        text = (
            "🛍 <b>فروشگاه اکانت، لایسنس و API</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            "⚡️ تحویل خودکار و آنی بلافاصله پس از پرداخت آنلاین (کلیه کارت‌های شتاب).\n"
            f"📦 تعداد محصولات موجود: <b>{len(products)} مورد</b>"
            + (f"  •  صفحه {page + 1} از {total_pages}" if total_pages > 1 else "")
            + "\n\n👇 محصول مورد نظر را انتخاب کنید:"
        )

        rows = []
        for p in chunk:
            pricing = self.price_for_product(p, settings)
            tag = "📧" if p.get("requires_email_activation") else "⚡️"
            label = f"{tag} {_short_label(_product_title(p), 28)} — {pricing['sell_toman']:,} ت"
            rows.append([InlineKeyboardButton(label, callback_data=f"shop_item:{p['product_id']}", style="success")])

        if total_pages > 1:
            nav = []
            if page > 0:
                nav.append(InlineKeyboardButton("▶️ قبلی", callback_data=f"shop_home:{page - 1}"))
            if page < total_pages - 1:
                nav.append(InlineKeyboardButton("بعدی ◀️", callback_data=f"shop_home:{page + 1}"))
            rows.append(nav)

        rows.append([InlineKeyboardButton("📦 سفارش‌های دیجیتال من", callback_data="shop_my_orders")])
        rows.append([InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home")])

        kb = InlineKeyboardMarkup(rows)
        if update.callback_query:
            await update.callback_query.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        else:
            await update.message.reply_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)

    async def _show_grouped_shop_home(self, update: Update, products: list, settings: dict):
        """ProdSeller-inspired clean grouped inline storefront: blue folders for multi-plan families, green direct buttons for single items."""
        groups: dict = {}
        group_meta: dict = {}
        singles: list = []

        for p in products:
            g = _classify_shop_group(p)
            if g:
                g_key, g_label, g_icon = g
                groups.setdefault(g_key, []).append(p)
                group_meta[g_key] = (g_label, g_icon)
            else:
                singles.append(p)

        # Any group with only 1 available item promotes cleanly as a direct green button
        for g_key in list(groups.keys()):
            if len(groups[g_key]) == 1:
                singles.append(groups.pop(g_key)[0])

        rows = []
        for g_key, g_items in sorted(groups.items(), key=lambda kv: (-len(kv[1]), group_meta[kv[0]][0])):
            g_label, g_icon = group_meta[g_key]
            min_price = min(self.price_for_product(x, settings)["sell_toman"] for x in g_items)
            rows.append([InlineKeyboardButton(
                f"{g_icon} {g_label} ▸ {len(g_items)} پلن (از {_short_price_toman(min_price)}) »",
                callback_data=f"shop_grp:{g_key}",
                style="primary",
            )])

        for p in sorted(singles, key=lambda x: self.price_for_product(x, settings)["sell_toman"]):
            pricing = self.price_for_product(p, settings)
            tag = "📧" if p.get("requires_email_activation") else "🟢"
            rows.append([InlineKeyboardButton(
                f"{tag} {_short_label(_product_title(p), 28)} | {_short_price_toman(pricing['sell_toman'])}",
                callback_data=f"shop_item:{p['product_id']}",
                style="success",
            )])

        rows.append([
            InlineKeyboardButton("📦 سفارش‌های من", callback_data="shop_my_orders"),
            InlineKeyboardButton("🎫 پشتیبانی", callback_data="sup_new:shop"),
        ])
        rows.append([
            InlineKeyboardButton("« بازگشت", callback_data="back_to_home"),
            InlineKeyboardButton("🔄 بروزرسانی", callback_data="shop_refresh", style="success"),
        ])

        text = (
            "🛍 <b>محصولات موجود فروشگاه دیجیتال</b>\n"
            f"📦 <b>{len(products)}</b> محصول موجود  •  🔵 دسته‌بندی‌ها  •  🟢 خرید مستقیم\n\n"
            "👇 محصول یا دسته‌بندی مورد نظر را انتخاب کنید:"
        )
        kb = InlineKeyboardMarkup(rows)
        if update.callback_query:
            await update.callback_query.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        else:
            await update.message.reply_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)

    async def show_group_products(self, update: Update, context: ContextTypes.DEFAULT_TYPE, group_key: str):
        q = update.callback_query
        await q.answer()
        settings = await self.get_pricing_settings()
        products = await self.db.list_shop_products(enabled_only=True, in_stock_only=True)
        matched = []
        g_label, g_icon = group_key, "📦"
        for p in products:
            g = _classify_shop_group(p)
            if g and g[0] == group_key:
                matched.append(p)
                g_label, g_icon = g[1], g[2]
        if not matched:
            await q.edit_message_text(
                "❌ محصول موجودی در این دسته‌بندی یافت نشد.",
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("« بازگشت به فروشگاه", callback_data="shop_home:0")]]),
            )
            return
        matched.sort(key=lambda x: self.price_for_product(x, settings)["sell_toman"])
        rows = []
        for p in matched:
            pricing = self.price_for_product(p, settings)
            tag = "📧" if p.get("requires_email_activation") else "🟢"
            rows.append([InlineKeyboardButton(
                f"{tag} {_short_label(_product_title(p), 30)} | {_short_price_toman(pricing['sell_toman'])}",
                callback_data=f"shop_item:{p['product_id']}",
                style="success",
            )])
        rows.append([
            InlineKeyboardButton("« بازگشت به دسته‌ها", callback_data="shop_home:0"),
            InlineKeyboardButton("🔄 بروزرسانی", callback_data=f"shop_grp:{group_key}", style="success"),
        ])
        text = (
            f"{g_icon} <b>{g_label}</b> — {len(matched)} پلن موجود\n\n"
            "👇 پلن مورد نظر را انتخاب کنید:"
        )
        await q.edit_message_text(text, reply_markup=InlineKeyboardMarkup(rows), parse_mode=ParseMode.HTML)

    async def show_product_detail(self, update: Update, context: ContextTypes.DEFAULT_TYPE, product_id: str):
        q = update.callback_query
        await q.answer()
        prod = await self.db.get_shop_product(product_id)
        if not prod or not prod.get("enabled") or not prod.get("in_stock"):
            await q.edit_message_text(
                "❌ این محصول در حال حاضر موجود یا فعال نیست.",
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("🔙 بازگشت به فروشگاه", callback_data="shop_home:0")]]),
            )
            return

        settings = await self.get_pricing_settings()
        pricing = self.price_for_product(prod, settings)
        desc = str(prod.get("display_description") or prod.get("upstream_description") or "").strip()
        if len(desc) > 3500:
            desc = desc[:3497] + "..."
        deliv_txt = "📧 فعال‌سازی روی ایمیل شما (تحویل دستی پس از ثبت سفارش)" if prod.get("requires_email_activation") else "⚡️ تحویل آنی کلید / اکانت بلافاصله پس از پرداخت"

        text = (
            f"🛍 <b>{_esc_rich(_product_title(prod))}</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            + (f"{_esc_rich(desc)}\n\n" if desc else "")
            + f"📦 <b>نحوه تحویل:</b> {deliv_txt}\n"
            f"📊 <b>وضعیت موجودی:</b> 🟢 موجود\n"
            f"💰 <b>قیمت نهایی:</b> <b>{pricing['sell_toman']:,} تومان</b>\n"
        )
        kb = InlineKeyboardMarkup([
            [InlineKeyboardButton("💳 خرید و پرداخت آنلاین", callback_data=f"shop_buy:{product_id}", style="success")],
            [InlineKeyboardButton("🔙 بازگشت به فروشگاه", callback_data="shop_home:0")],
        ])
        await q.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)

    async def start_product_checkout(self, update: Update, context: ContextTypes.DEFAULT_TYPE, product_id: str, customer_email: str = ""):
        user = update.effective_user
        is_query = update.callback_query is not None
        if is_query:
            await update.callback_query.answer()
            status_msg = await update.callback_query.edit_message_text("🔍 در حال بررسی لحظه‌ای موجودی و قیمت محصول...")
        else:
            status_msg = await update.message.reply_text("🔍 در حال بررسی لحظه‌ای موجودی و قیمت محصول...")

        prod = await self.db.get_shop_product(product_id)
        if not prod or not prod.get("enabled"):
            await status_msg.edit_text(
                "❌ این محصول در حال حاضر در فروشگاه فعال نیست.",
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("🔙 بازگشت به فروشگاه", callback_data="shop_home:0")]]),
            )
            return

        # Strict live availability & balance check BEFORE creating invoice or asking for email
        check = await self.check_live_availability(prod, quantity=1, bot=context.bot)
        if not check["ok"]:
            await status_msg.edit_text(
                f"⚠️ {_esc(check['reason'])}",
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("🔙 بازگشت به فروشگاه", callback_data="shop_home:0")]]),
            )
            return

        if prod.get("requires_email_activation") and not customer_email:
            SHOP_USER_STATES[user.id] = {"state": "waiting_email", "product_id": product_id}
            prompt = str(prod.get("activation_prompt") or "").strip()
            text = (
                f"📧 <b>فعال‌سازی روی ایمیل — {_esc(_product_title(prod))}</b>\n\n"
                "این محصول مستقیماً روی ایمیل شما فعال می‌شود.\n"
                + (f"ℹ️ <i>{_esc(prompt)}</i>\n\n" if prompt else "\n")
                + "👇 لطفاً آدرس <b>ایمیل معتبر</b> خود را ارسال کنید:"
            )
            await status_msg.edit_text(
                text,
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("❌ انصراف", callback_data=f"shop_item:{product_id}")]]),
            )
            return

        pricing = check["pricing"]
        amount_toman = int(pricing["sell_toman"])
        cost_usd = float(check["live_price_usd"])
        title = _product_title(prod)
        order_id = f"SHP{int(time.time())}{secrets.token_hex(2).upper()}"
        idem_key = f"asan_shop_{order_id}"

        admin_bypass = self._is_admin(user.id) and (await self.db.get_setting("admin_bypass_payment", "1")) == "1"
        if admin_bypass:
            await self.db.create_shop_order(
                order_id=order_id,
                telegram_id=user.id,
                product_id=product_id,
                product_title=title,
                quantity=1,
                amount_toman=amount_toman,
                cost_usd=cost_usd,
                idempotency_key=idem_key,
                customer_email=customer_email,
                hooshpay_uid=f"ADMIN_{order_id}",
                hooshpay_status="paid",
            )
            await self.db.update_shop_order(order_id, paid_at=int(time.time()))
            await status_msg.edit_text("👑 پرداخت ادمین بایپس شد؛ در حال ثبت و تحویل سفارش از ProdSeller...")
            await self.fulfill_paid_shop_order(context.bot, order_id, chat_id=user.id)
            return

        inv = await self.hooshpay.create_invoice(
            amount_toman=amount_toman,
            order_id=order_id,
            description=f"AsanShop: {title[:60]}",
        )
        if not inv or not inv.get("uid") or not inv.get("payment_url"):
            await status_msg.edit_text(
                "❌ خطا در ایجاد فاکتور درگاه پرداخت. لطفاً دقایقی دیگر مجدداً تلاش کنید.",
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("🔙 بازگشت به فروشگاه", callback_data="shop_home:0")]]),
            )
            return

        await self.db.create_shop_order(
            order_id=order_id,
            telegram_id=user.id,
            product_id=product_id,
            product_title=title,
            quantity=1,
            amount_toman=amount_toman,
            cost_usd=cost_usd,
            idempotency_key=idem_key,
            customer_email=customer_email,
            hooshpay_uid=inv["uid"],
            payment_url=inv["payment_url"],
            hooshpay_status="pending",
        )

        text = (
            "🧾 <b>فاکتور خرید محصول دیجیتال صادر شد</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            f"📦 <b>محصول:</b> {_esc(title)}\n"
            + (f"📧 <b>ایمیل فعال‌سازی:</b> <code>{_esc(customer_email)}</code>\n" if customer_email else "")
            + f"💵 <b>مبلغ قابل پرداخت:</b> <b>{amount_toman:,} تومان</b>\n"
            f"🔖 <b>شماره سفارش:</b> <code>{order_id}</code>\n\n"
            "پس از پرداخت، روی دکمه «بررسی و تحویل آنی» بزنید (یا چند لحظه صبر کنید تا خودکار تحویل شود)."
        )
        kb = InlineKeyboardMarkup([
            [InlineKeyboardButton("💳 پرداخت آنلاین (کلیه کارت‌های شتاب)", url=inv["payment_url"], style="success")],
            [InlineKeyboardButton("✅ پرداخت کردم — بررسی و تحویل آنی", callback_data=f"shop_verify:{order_id}")],
            [InlineKeyboardButton("🔙 بازگشت به فروشگاه", callback_data="shop_home:0")],
        ])
        await status_msg.edit_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)

    async def verify_shop_invoice_callback(self, update: Update, context: ContextTypes.DEFAULT_TYPE, order_id: str):
        q = update.callback_query
        await q.answer("در حال بررسی پرداخت...")
        order = await self.db.get_shop_order(order_id)
        if not order:
            await q.edit_message_text("❌ سفارش یافت نشد.")
            return
        if order["hooshpay_status"] == "paid":
            if order["prodseller_status"] == "delivered":
                await self._send_delivered_message(context.bot, order["telegram_id"], order)
                return
            await self.fulfill_paid_shop_order(context.bot, order_id, chat_id=order["telegram_id"])
            return

        res = await self.hooshpay.verify_invoice(order["hooshpay_uid"])
        if res.get("paid") or str(res.get("status") or "").lower() == "paid":
            await self.db.update_shop_order(order_id, hooshpay_status="paid", paid_at=int(time.time()))
            await q.edit_message_text("✅ پرداخت شما تایید شد! در حال آماده‌سازی و تحویل سفارش...")
            await self.fulfill_paid_shop_order(context.bot, order_id, chat_id=order["telegram_id"])
        else:
            await q.answer("هنوز پرداختی برای این فاکتور تایید نشده است. لطفاً پس از پرداخت دوباره بررسی کنید.", show_alert=True)

    async def fulfill_paid_shop_order(self, bot, order_id: str, chat_id: Optional[int] = None) -> dict:
        """Idempotently submits a paid shop order to ProdSeller and delivers keys or queues activation polling."""
        lock = _FULFILL_LOCKS.setdefault(order_id, asyncio.Lock())
        async with lock:
            order = await self.db.get_shop_order(order_id)
            if not order or order["hooshpay_status"] != "paid":
                return {"ok": False, "error": "order_not_paid"}
            if order["prodseller_status"] == "delivered":
                return {"ok": True, "status": "delivered"}
            if order["prodseller_status"] in ("paid", "pending") and order.get("prodseller_order_id"):
                # Already placed on ProdSeller; just poll status
                return await self.poll_activation_order(bot, order_id)

            target_chat = chat_id or order["telegram_id"]
            was_awaiting_balance = order.get("prodseller_status") == "awaiting_balance"
            try:
                resp = await self.ps.create_order(
                    product_id=order["product_id"],
                    quantity=int(order.get("quantity") or 1),
                    email=order.get("customer_email") or None,
                    idempotency_key=order["idempotency_key"],
                )
            except ProdSellerInsufficientBalanceError as e:
                err_txt = f"HTTP {e.status_code}: {e}"
                await self.db.update_shop_order(order_id, prodseller_status="awaiting_balance", error_message=err_txt[:300])
                if not was_awaiting_balance:
                    try:
                        await bot.send_message(
                            chat_id=target_chat,
                            text=(
                                "با تشکر از خرید شما، فعال‌سازی شما بین <b>۳۰ دقیقه الی ۲ ساعت</b> در ساعات کاری طول خواهد کشید "
                                "و سپس اکانت شما از سمت ربات برای شما ارسال می‌شود.\n\n"
                                "اگر بیشتر از این زمان طول کشید از طریق ربات تیکت پشتیبانی ایجاد کنید.\n\n"
                                f"🔖 شماره سفارش: <code>{order_id}</code>"
                            ),
                            parse_mode=ParseMode.HTML,
                            reply_markup=InlineKeyboardMarkup([
                                [InlineKeyboardButton("🎫 ایجاد تیکت پشتیبانی", callback_data="sup_new:shop")],
                                [InlineKeyboardButton("📦 سفارش‌های دیجیتال من", callback_data="shop_my_orders")],
                            ]),
                        )
                    except Exception:
                        pass
                await self.notify_admins(
                    bot,
                    "🚨 <b>سفارش پرداخت‌شده منتظر شارژ موجودی ProdSeller!</b>\n\n"
                    f"🔖 سفارش: <code>{order_id}</code>\n"
                    f"👤 خریدار: <code>{order['telegram_id']}</code>\n"
                    f"📦 محصول: <b>{_esc_rich(order['product_title'])}</b>\n"
                    f"💵 هزینه دلاری: <b>${float(order.get('cost_usd') or 0):.2f}</b>\n"
                    f"💰 مبلغ پرداختی: <b>{order['amount_toman']:,} تومان</b>\n\n"
                    "💡 پس از شارژ کردن موجودی ProdSeller، ربات به‌صورت خودکار خرید را انجام و برای مشتری ارسال می‌کند (یا روی دکمه زیر بزنید):",
                    reply_markup=InlineKeyboardMarkup([
                        [InlineKeyboardButton("🔁 تلاش مجدد / تکمیل سفارش (امن)", callback_data=f"shop_admin_retry:{order_id}", style="success")],
                    ]),
                )
                return {"ok": False, "status": "awaiting_balance", "error": err_txt}
            except (ProdSellerOutOfStockError, ProdSellerError) as e:
                err_txt = f"HTTP {e.status_code}: {e}"
                await self.db.update_shop_order(order_id, prodseller_status="needs_admin", error_message=err_txt[:300])
                if isinstance(e, ProdSellerOutOfStockError):
                    await self.db.update_shop_product_fields(order["product_id"], in_stock=0, last_synced_at=int(time.time()))
                try:
                    await bot.send_message(
                        chat_id=target_chat,
                        text=(
                            f"⏳ پرداخت سفارش <code>{order_id}</code> با موفقیت ثبت شد، "
                            f"اما در تحویل خودکار اختلال رخ داد:\n\n<i>{_esc(e.user_message_fa)}</i>\n\n"
                            "مبلغ شما محفوظ است و تیم پشتیبانی در اسرع وقت سفارش را تکمیل یا عودت می‌دهد."
                        ),
                        parse_mode=ParseMode.HTML,
                        reply_markup=InlineKeyboardMarkup([
                            [InlineKeyboardButton("🎫 ایجاد تیکت پشتیبانی", callback_data="sup_new:shop")],
                        ]),
                    )
                except Exception:
                    pass
                await self.notify_admins(
                    bot,
                    "🚨 <b>سفارش پرداخت‌شده نیازمند اقدام ادمین!</b>\n\n"
                    f"🔖 سفارش: <code>{order_id}</code>\n"
                    f"👤 خریدار: <code>{order['telegram_id']}</code>\n"
                    f"📦 محصول: <b>{_esc_rich(order['product_title'])}</b>\n"
                    f"💰 مبلغ: <b>{order['amount_toman']:,} تومان</b>\n"
                    f"❌ خطا: <code>{_esc(err_txt[:220])}</code>",
                    reply_markup=InlineKeyboardMarkup([
                        [InlineKeyboardButton("🔁 تلاش مجدد سفارش (امن / Idempotent)", callback_data=f"shop_admin_retry:{order_id}")],
                    ]),
                )
                return {"ok": False, "error": err_txt}
            except Exception as e:
                err_txt = str(e)[:250]
                await self.db.update_shop_order(order_id, prodseller_status="needs_admin", error_message=err_txt)
                await self.notify_admins(
                    bot,
                    f"🚨 خطای غیرمنتظره در تحویل سفارش <code>{order_id}</code>:\n<code>{_esc(err_txt)}</code>",
                    reply_markup=InlineKeyboardMarkup([
                        [InlineKeyboardButton("🔁 تلاش مجدد", callback_data=f"shop_admin_retry:{order_id}")],
                    ]),
                )
                return {"ok": False, "error": err_txt}

            ps_id = str(resp.get("orderId") or "")
            ps_status = str(resp.get("status") or "paid").lower()
            keys = _extract_delivered_keys(resp)
            instructions = _extract_activation_instructions(resp)

            if ps_status == "delivered" or keys:
                await self.db.update_shop_order(
                    order_id,
                    prodseller_order_id=ps_id,
                    prodseller_status="delivered",
                    delivered_keys_json=json.dumps(keys, ensure_ascii=False),
                    activation_instructions_json=json.dumps(instructions, ensure_ascii=False),
                    error_message="",
                )
                fresh = await self.db.get_shop_order(order_id)
                await self._send_delivered_message(bot, target_chat, fresh)
                await self.notify_admins(
                    bot,
                    f"💰 <b>فروش موفق محصول دیجیتال!</b>\n"
                    f"📦 {_esc(order['product_title'])}\n"
                    f"💵 مبلغ: <b>{order['amount_toman']:,} تومان</b>\n"
                    f"🔖 سفارش: <code>{order_id}</code>",
                )
                return {"ok": True, "status": "delivered"}

            # Email activation pending manual fulfillment
            await self.db.update_shop_order(
                order_id,
                prodseller_order_id=ps_id,
                prodseller_status=ps_status,
                activation_instructions_json=json.dumps(instructions, ensure_ascii=False),
                error_message="",
            )
            try:
                await bot.send_message(
                    chat_id=target_chat,
                    text=(
                        f"✅ سفارش <code>{order_id}</code> ثبت و در صف فعال‌سازی قرار گرفت!\n\n"
                        f"📦 محصول: <b>{_esc(order['product_title'])}</b>\n"
                        f"📧 ایمیل: <code>{_esc(order.get('customer_email') or '')}</code>\n\n"
                        "به‌محض تکمیل فعال‌سازی، جزئیات به‌صورت خودکار برای شما ارسال خواهد شد."
                    ),
                    parse_mode=ParseMode.HTML,
                )
            except Exception:
                pass
            return {"ok": True, "status": ps_status}

    async def poll_activation_order(self, bot, order_id: str) -> dict:
        order = await self.db.get_shop_order(order_id)
        if not order or not order.get("prodseller_order_id"):
            return {"ok": False}
        try:
            resp = await self.ps.get_order(order["prodseller_order_id"])
        except Exception as e:
            logger.warning(f"[Shop] Activation poll failed for {order_id}: {e}")
            return {"ok": False, "error": str(e)}

        ps_status = str(resp.get("status") or "").lower()
        keys = _extract_delivered_keys(resp)
        instructions = _extract_activation_instructions(resp)
        if ps_status == "delivered" or keys:
            await self.db.update_shop_order(
                order_id,
                prodseller_status="delivered",
                delivered_keys_json=json.dumps(keys, ensure_ascii=False),
                activation_instructions_json=json.dumps(instructions, ensure_ascii=False),
            )
            fresh = await self.db.get_shop_order(order_id)
            await self._send_delivered_message(bot, order["telegram_id"], fresh)
            return {"ok": True, "status": "delivered"}
        if ps_status == "failed":
            await self.db.update_shop_order(order_id, prodseller_status="needs_admin", error_message="ProdSeller returned failed")
            await self.notify_admins(bot, f"🚨 سفارش فعال‌سازی <code>{order_id}</code> از سمت ProdSeller ناموفق شد.")
            return {"ok": False, "status": "failed"}
        return {"ok": True, "status": ps_status}

    async def _send_delivered_message(self, bot, chat_id: int, order: dict):
        try:
            keys = json.loads(order.get("delivered_keys_json") or "[]")
        except Exception:
            keys = []
        try:
            instructions = json.loads(order.get("activation_instructions_json") or "[]")
        except Exception:
            instructions = []

        lines = [
            "🎉 <b>سفارش شما با موفقیت تحویل داده شد!</b>",
            "✦ ━━━━━━━━━━━━━━━━━ ✦",
            f"📦 <b>محصول:</b> {_esc(order.get('product_title'))}",
            f"🔖 <b>شماره سفارش:</b> <code>{_esc(order.get('order_id'))}</code>",
        ]
        if order.get("customer_email"):
            lines.append(f"📧 <b>ایمیل:</b> <code>{_esc(order['customer_email'])}</code>")
        if keys:
            lines.append("\n🔑 <b>اطلاعات / کلید تحویلی:</b>")
            for k in keys:
                lines.append(f"<code>{_esc(k)}</code>")
        if instructions:
            lines.append("\nℹ️ <b>راهنمای فعال‌سازی (اختصاصی شما):</b>")
            for ins in instructions:
                lines.append(_esc(ins))
        lines.append("\n💡 برای مشاهده مجدد هر زمان به بخش «سفارش‌های دیجیتال من» در فروشگاه مراجعه کنید.")
        kb_rows = []
        order_pid = str(order.get("product_id") or "").strip()
        if order_pid:
            prod = await self.db.get_shop_product(order_pid)
            if prod and (prod.get("display_description") or prod.get("upstream_description")):
                kb_rows.append([InlineKeyboardButton("📋 راهنمای استفاده و شرایط محصول", callback_data=f"shop_guide:{order_pid}")])
        kb_rows.append([InlineKeyboardButton("🛍 بازگشت به فروشگاه", callback_data="shop_home:0")])
        try:
            await bot.send_message(
                chat_id=chat_id,
                text="\n".join(lines),
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup(kb_rows),
            )
        except Exception as e:
            logger.warning(f"[Shop] Failed sending delivered message to {chat_id}: {e}")

    async def show_product_guide(self, update: Update, context: ContextTypes.DEFAULT_TYPE, product_id: str):
        q = update.callback_query
        await q.answer()
        prod = await self.db.get_shop_product(product_id)
        if not prod:
            await q.answer("اطلاعات محصول یافت نشد.", show_alert=True)
            return
        desc = str(prod.get("display_description") or prod.get("upstream_description") or "").strip()
        if not desc:
            await q.answer("راهنمای اضافی ثبت نشده است.", show_alert=True)
            return
        if len(desc) > 3800:
            desc = desc[:3797] + "..."
        await context.bot.send_message(
            chat_id=q.from_user.id,
            text=f"📋 <b>راهنمای استفاده — {_esc_rich(_product_title(prod))}</b>\n✦ ━━━━━━━━━━━━━━━━━ ✦\n\n{_esc_rich(desc)}",
            parse_mode=ParseMode.HTML,
            disable_web_page_preview=True,
        )

    async def show_my_orders(self, update: Update, context: ContextTypes.DEFAULT_TYPE):
        q = update.callback_query
        if q:
            await q.answer()
        user_id = update.effective_user.id
        orders = await self.db.list_user_shop_orders(user_id, limit=10)
        if not orders:
            kb = InlineKeyboardMarkup([[InlineKeyboardButton("🛍 رفتن به فروشگاه", callback_data="shop_home:0")]])
            text = "📦 شما هنوز سفارشی از فروشگاه دیجیتال ثبت نکرده‌اید."
            if q:
                await q.edit_message_text(text, reply_markup=kb)
            else:
                await update.message.reply_text(text, reply_markup=kb)
            return

        status_map = {
            "delivered": "🟢 تحویل شده",
            "awaiting_balance": "⏳ در صف فعال‌سازی (۳۰ دقیقه تا ۲ ساعت)",
            "paid": "⏳ در حال فعال‌سازی",
            "pending": "⏳ در حال پردازش",
            "needs_admin": "🟡 در حال بررسی پشتیبانی",
            "none": "⌛️ منتظر پرداخت",
        }
        rows = []
        lines = ["📦 <b>سفارش‌های دیجیتال اخیر شما:</b>\n"]
        for o in orders:
            st_lbl = status_map.get(o.get("prodseller_status"), o.get("prodseller_status"))
            if o.get("hooshpay_status") != "paid":
                st_lbl = "⌛️ منتظر پرداخت"
            lines.append(f"• <b>{_esc(_short_label(o['product_title'], 28))}</b> — {o['amount_toman']:,} ت | {st_lbl}")
            if o.get("hooshpay_status") == "paid" and o.get("prodseller_status") == "delivered":
                rows.append([InlineKeyboardButton(f"🔑 مشاهده {_short_label(o['product_title'], 22)}", callback_data=f"shop_view_order:{o['order_id']}")])
        rows.append([InlineKeyboardButton("🛍 بازگشت به فروشگاه", callback_data="shop_home:0")])
        kb = InlineKeyboardMarkup(rows)
        if q:
            await q.edit_message_text("\n".join(lines), reply_markup=kb, parse_mode=ParseMode.HTML)
        else:
            await update.message.reply_text("\n".join(lines), reply_markup=kb, parse_mode=ParseMode.HTML)

    # ---------------- ADMIN PANEL ----------------

    async def show_admin_home(self, update: Update, context: ContextTypes.DEFAULT_TYPE):
        user_id = update.effective_user.id
        if not self._is_admin(user_id):
            return
        SHOP_ADMIN_STATES.pop(user_id, None)
        settings = await self.get_pricing_settings()
        counts = await self.db.count_shop_products()
        stats = await self.db.get_shop_stats()

        bal_str = "نامشخص / متصل نیست"
        if self.ps.is_configured:
            try:
                bal = await self.ps.get_balance()
                bal_str = f"${float(bal.get('balance') or 0.0):.2f} ({_esc(bal.get('membership') or '')})"
            except Exception as e:
                bal_str = f"خطا: {_esc(str(e)[:40])}"

        text = (
            "🛍 <b>مدیریت فروشگاه محصولات دیجیتال (ProdSeller)</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            f"🔘 <b>وضعیت فروشگاه:</b> {'🟢 روشن' if settings['enabled'] else '🔴 خاموش'}\n"
            f"💰 <b>موجودی تتر ProdSeller:</b> <b>{bal_str}</b>\n"
            f"💱 <b>نرخ تتر:</b> {settings['usdt_rate']:,} تومان\n"
            f"📈 <b>سود پیش‌فرض:</b> +{settings['default_markup_pct']:g}%\n"
            f"📦 <b>محصولات:</b> {counts['enabled_in_stock']} فعال و موجود | {counts['enabled']} فعال | {counts['in_stock']} موجود | {counts['total']} کل\n"
            f"🧾 <b>فروش:</b> {stats['paid_orders']} سفارش | {stats['revenue_toman']:,} تومان"
            + (f"\n🚨 <b>نیازمند اقدام:</b> {stats['action_needed']} سفارش" if stats["action_needed"] > 0 else "")
        )
        kb = InlineKeyboardMarkup([
            [InlineKeyboardButton("📦 انتخاب و مدیریت محصولات", callback_data="shop_adm_list:0", style="success")],
            [
                InlineKeyboardButton("🔄 همگام‌سازی کاتالوگ", callback_data="shop_adm_sync"),
                InlineKeyboardButton("💱 نرخ و تنظیمات قیمت", callback_data="shop_adm_settings"),
            ],
            [
                InlineKeyboardButton(f"🚨 سفارشات نیازمند بررسی ({stats['action_needed']})", callback_data="shop_adm_orders"),
            ],
            [InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")],
        ])
        if update.callback_query:
            await update.callback_query.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        else:
            await update.message.reply_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)

    async def admin_sync_catalog(self, update: Update, context: ContextTypes.DEFAULT_TYPE):
        q = update.callback_query
        if not self._is_admin(q.from_user.id):
            return
        await q.answer("در حال دریافت لیست محصولات از ProdSeller...")
        try:
            items = await self.ps.list_products(force_refresh=True)
            res = await self.db.upsert_shop_products_from_upstream(items)
            await q.edit_message_text(
                "✅ <b>همگام‌سازی کاتالوگ انجام شد!</b>\n\n"
                f"• کل محصولات دریافت‌شده: <b>{res['total_upstream']}</b>\n"
                f"• جدید (پیش‌فرض غیرفعال): <b>{res['inserted']}</b>\n"
                f"• به‌روزرسانی‌شده: <b>{res['updated']}</b>\n"
                f"• ناموجودشده (حذف‌شده از سورس): <b>{res['marked_oos']}</b>",
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([
                    [InlineKeyboardButton("📦 انتخاب و فعال‌سازی محصولات", callback_data="shop_adm_list:0", style="success")],
                    [InlineKeyboardButton("🔙 بازگشت به مدیریت فروشگاه", callback_data="shop_admin")],
                ]),
            )
        except ProdSellerError as e:
            await q.edit_message_text(
                f"❌ {_esc(e.user_message_fa)}\n<code>{_esc(str(e)[:150])}</code>",
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("🔙 بازگشت", callback_data="shop_admin")]]),
            )

    async def show_admin_products_list(self, update: Update, context: ContextTypes.DEFAULT_TYPE, page: int = 0):
        user_id = update.effective_user.id
        if not self._is_admin(user_id):
            return
        q = update.callback_query
        if q:
            await q.answer()
        fstate = SHOP_ADMIN_FILTERS.setdefault(user_id, {"filter": "all", "search": "", "page": 0})
        fstate["page"] = page
        products = await self.db.list_shop_products(
            enabled_only=False,
            search=fstate.get("search") or "",
            filter_mode=fstate.get("filter") or "all",
        )
        settings = await self.get_pricing_settings()

        total_pages = max(1, (len(products) + PAGE_SIZE - 1) // PAGE_SIZE)
        page = max(0, min(page, total_pages - 1))
        fstate["page"] = page
        chunk = products[page * PAGE_SIZE : (page + 1) * PAGE_SIZE]

        filter_lbl = {"all": "همه", "enabled": "فعال", "in_stock": "موجود", "oos": "ناموجود"}.get(fstate["filter"], "همه")
        search_txt = fstate.get("search") or ""
        text = (
            "📦 <b>انتخاب و مدیریت محصولات فروشگاه</b>\n"
            f"فیلتر: <b>{filter_lbl}</b>"
            + (f" | جست‌وجو: <code>{_esc(search_txt)}</code>" if search_txt else "")
            + f" | {len(products)} محصول | صفحه {page + 1}/{total_pages}\n\n"
            "• دکمه سمت راست: روشن/خاموش (با چک لحظه‌ای موجودی)\n"
            "• دکمه سمت چپ: ویرایش نام فارسی، توضیحات و قیمت"
        )

        rows = [
            [
                InlineKeyboardButton("همه" if fstate["filter"] != "all" else "• همه", callback_data="shop_adm_flt:all"),
                InlineKeyboardButton("فعال" if fstate["filter"] != "enabled" else "• فعال", callback_data="shop_adm_flt:enabled"),
                InlineKeyboardButton("موجود" if fstate["filter"] != "in_stock" else "• موجود", callback_data="shop_adm_flt:in_stock"),
                InlineKeyboardButton("ناموجود" if fstate["filter"] != "oos" else "• ناموجود", callback_data="shop_adm_flt:oos"),
            ],
            [
                InlineKeyboardButton("🔍 جست‌وجو", callback_data="shop_adm_search"),
                InlineKeyboardButton("✖️ پاک‌سازی جست‌وجو", callback_data="shop_adm_clear_search"),
            ],
        ]

        for p in chunk:
            pricing = self.price_for_product(p, settings)
            on_icon = "✅" if p.get("enabled") else "⬜"
            stock_icon = "🟢" if p.get("in_stock") else "🔴"
            rows.append([
                InlineKeyboardButton(
                    f"{on_icon}{stock_icon} {_short_label(_product_title(p), 22)}",
                    callback_data=f"shop_adm_tog:{p['product_id']}:{page}",
                ),
                InlineKeyboardButton(
                    f"✏️ ${p['upstream_price_usd']:g} → {pricing['sell_toman']//1000:,}k",
                    callback_data=f"shop_adm_prod:{p['product_id']}",
                ),
            ])

        nav = []
        if page > 0:
            nav.append(InlineKeyboardButton("▶️ قبلی", callback_data=f"shop_adm_list:{page - 1}"))
        if page < total_pages - 1:
            nav.append(InlineKeyboardButton("بعدی ◀️", callback_data=f"shop_adm_list:{page + 1}"))
        if nav:
            rows.append(nav)
        rows.append([InlineKeyboardButton("🔙 بازگشت به مدیریت فروشگاه", callback_data="shop_admin")])

        kb = InlineKeyboardMarkup(rows)
        if q:
            await q.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        else:
            await update.message.reply_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)

    async def admin_toggle_product(self, update: Update, context: ContextTypes.DEFAULT_TYPE, product_id: str, page: int):
        q = update.callback_query
        if not self._is_admin(q.from_user.id):
            return
        prod = await self.db.get_shop_product(product_id)
        if not prod:
            await q.answer("محصول یافت نشد.", show_alert=True)
            return
        # When enabling, ALWAYS verify live stock availability first!
        if not prod.get("enabled"):
            try:
                live = await self.ps.get_product(product_id)
                raw_stock = live.get("stock")
                in_stock = bool(live.get("inStock")) if "inStock" in live else (True if raw_stock is None else int(raw_stock or 0) > 0)
                live_price = float(live.get("price") if live.get("price") is not None else prod.get("upstream_price_usd") or 0)
                await self.db.update_shop_product_fields(
                    product_id,
                    in_stock=1 if in_stock else 0,
                    upstream_price_usd=live_price,
                    last_synced_at=int(time.time()),
                )
                if not in_stock:
                    await q.answer("⛔️ این محصول در حال حاضر ناموجود است و نمی‌توان آن را فعال کرد.", show_alert=True)
                    await self.show_admin_products_list(update, context, page=page)
                    return
            except Exception as e:
                await q.answer(f"خطا در بررسی موجودی: {str(e)[:80]}", show_alert=True)
                return
            await self.db.toggle_shop_product_enabled(product_id, enabled=1)
            await q.answer("✅ فعال شد (موجودی تایید شد)")
        else:
            await self.db.toggle_shop_product_enabled(product_id, enabled=0)
            await q.answer("⬜ غیرفعال شد")
        await self.show_admin_products_list(update, context, page=page)

    async def show_admin_product_detail(self, update: Update, context: ContextTypes.DEFAULT_TYPE, product_id: str):
        user_id = update.effective_user.id
        if not self._is_admin(user_id):
            return
        q = update.callback_query
        if q:
            await q.answer()
        prod = await self.db.get_shop_product(product_id)
        if not prod:
            if q:
                await q.edit_message_text("محصول یافت نشد.")
            return
        settings = await self.get_pricing_settings()
        pricing = self.price_for_product(prod, settings)
        eff_markup = prod.get("markup_pct_override")
        markup_lbl = f"+{eff_markup:g}% (اختصاصی)" if eff_markup is not None else f"+{settings['default_markup_pct']:g}% (پیش‌فرض)"
        fixed_lbl = f"{int(prod['custom_price_toman']):,} تومان" if prod.get("custom_price_toman") else "خاموش (محاسبه خودکار)"

        text = (
            f"✏️ <b>ویرایش محصول</b>\n"
            f"نام اصلی: <code>{_esc(prod['upstream_name'])}</code>\n"
            f"نام نمایشی: <b>{_esc(_product_title(prod))}</b>\n"
            f"وضعیت فروشگاه: {'✅ فعال' if prod.get('enabled') else '⬜ غیرفعال'}\n"
            f"موجودی تامین‌کننده: {'🟢 موجود' if prod.get('in_stock') else '🔴 ناموجود'}\n"
            f"فعال‌سازی ایمیلی: {'بله 📧' if prod.get('requires_email_activation') else 'خیر (آنی ⚡️)'}\n\n"
            f"💵 قیمت خرید: <b>${pricing['cost_usd']:.2f}</b> ({pricing['cost_toman']:,} تومان)\n"
            f"📈 درصد سود: <b>{markup_lbl}</b>\n"
            f"🏷 قیمت ثابت: <b>{fixed_lbl}</b>\n"
            f"💰 قیمت فروش نهایی: <b>{pricing['sell_toman']:,} تومان</b> (سود: {pricing['profit_toman']:,} ت)"
        )
        page = SHOP_ADMIN_FILTERS.get(user_id, {}).get("page", 0)
        kb = InlineKeyboardMarkup([
            [
                InlineKeyboardButton(
                    "⬜ غیرفعال کردن" if prod.get("enabled") else "✅ فعال کردن (با چک موجودی)",
                    callback_data=f"shop_adm_ptog:{product_id}",
                ),
                InlineKeyboardButton("🔍 بررسی لحظه‌ای موجودی", callback_data=f"shop_adm_chk:{product_id}"),
            ],
            [
                InlineKeyboardButton("📝 تغییر نام فارسی", callback_data=f"shop_adm_edit:title:{product_id}"),
                InlineKeyboardButton("📄 تغییر توضیحات", callback_data=f"shop_adm_edit:desc:{product_id}"),
            ],
            [
                InlineKeyboardButton("📈 درصد سود اختصاصی", callback_data=f"shop_adm_edit:markup:{product_id}"),
                InlineKeyboardButton("🏷 قیمت ثابت تومانی", callback_data=f"shop_adm_edit:price:{product_id}"),
            ],
            [InlineKeyboardButton("♻️ حذف قیمت/سود اختصاصی (بازگشت به پیش‌فرض)", callback_data=f"shop_adm_resetp:{product_id}")],
            [InlineKeyboardButton("🔙 بازگشت به لیست محصولات", callback_data=f"shop_adm_list:{page}")],
        ])
        if q:
            await q.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        else:
            await update.message.reply_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)

    async def show_admin_settings(self, update: Update, context: ContextTypes.DEFAULT_TYPE):
        user_id = update.effective_user.id
        if not self._is_admin(user_id):
            return
        q = update.callback_query
        if q:
            await q.answer()
        settings = await self.get_pricing_settings()
        text = (
            "💱 <b>تنظیمات قیمت‌گذاری و فروشگاه دیجیتال</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            f"🔘 وضعیت کلی فروشگاه: <b>{'🟢 روشن' if settings['enabled'] else '🔴 خاموش'}</b>\n"
            f"💱 نرخ دلار/تتر: <b>{settings['usdt_rate']:,} تومان</b>\n"
            f"📈 درصد سود پیش‌فرض: <b>+{settings['default_markup_pct']:g}%</b>\n"
            f"🔢 گام رند کردن قیمت: <b>{settings['round_to']:,} تومان</b>\n"
            f"🔔 آستانه هشدار موجودی کم: <b>${settings['low_balance_usd']:g}</b>"
        )
        kb = InlineKeyboardMarkup([
            [InlineKeyboardButton("🔄 نرخ لحظه‌ای تتر از ارزدیجیتال (ArzDigital)", callback_data="shop_adm_fetch_rate", style="success")],
            [
                InlineKeyboardButton("💱 تغییر دستی نرخ تتر", callback_data="shop_adm_set:shop_usdt_toman_rate"),
                InlineKeyboardButton("📈 تغییر درصد سود پیش‌فرض", callback_data="shop_adm_set:shop_default_markup_pct"),
            ],
            [
                InlineKeyboardButton("🔢 گام رند کردن", callback_data="shop_adm_set:shop_round_to_toman"),
                InlineKeyboardButton("🔔 آستانه هشدار ($)", callback_data="shop_adm_set:shop_low_balance_usd"),
            ],
            [InlineKeyboardButton("🔴 خاموش کردن فروشگاه" if settings["enabled"] else "🟢 روشن کردن فروشگاه", callback_data="shop_adm_master_tog")],
            [InlineKeyboardButton("🔙 بازگشت به مدیریت فروشگاه", callback_data="shop_admin")],
        ])
        if q:
            await q.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        else:
            await update.message.reply_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)

    async def show_admin_orders(self, update: Update, context: ContextTypes.DEFAULT_TYPE):
        q = update.callback_query
        if not self._is_admin(q.from_user.id):
            return
        await q.answer()
        orders = await self.db.list_action_needed_shop_orders(limit=15)
        if not orders:
            await q.edit_message_text(
                "✅ هیچ سفارش پرداخت‌شده‌ای در انتظار بررسی یا اقدام وجود ندارد.",
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("🔙 بازگشت", callback_data="shop_admin")]]),
            )
            return
        lines = ["🚨 <b>سفارشات پرداخت‌شده در انتظار تکمیل / بررسی:</b>\n"]
        rows = []
        for o in orders:
            lines.append(
                f"• <code>{o['order_id']}</code> | {_esc(_short_label(o['product_title'], 20))} | "
                f"{o['prodseller_status']} | {_esc((o.get('error_message') or '')[:45])}"
            )
            rows.append([InlineKeyboardButton(f"🔁 تلاش مجدد {o['order_id'][-6:]}", callback_data=f"shop_admin_retry:{o['order_id']}")])
        rows.append([InlineKeyboardButton("🔙 بازگشت به مدیریت فروشگاه", callback_data="shop_admin")])
        await q.edit_message_text("\n".join(lines), reply_markup=InlineKeyboardMarkup(rows), parse_mode=ParseMode.HTML)

    # ---------------- ROUTERS ----------------

    async def callback_router(self, update: Update, context: ContextTypes.DEFAULT_TYPE):
        q = update.callback_query
        data = q.data or ""
        user_id = q.from_user.id

        if data == "shop_home" or data.startswith("shop_home:"):
            page = int(data.split(":")[1]) if ":" in data and data.split(":")[1].isdigit() else 0
            await q.answer()
            await self.show_shop_home(update, context, page=page)
        elif data == "shop_refresh":
            await q.answer("در حال بروزرسانی موجودی...")
            if self.ps.is_configured:
                try:
                    items = await self.ps.list_products(force_refresh=True)
                    await self.db.upsert_shop_products_from_upstream(items)
                except Exception as e:
                    logger.warning(f"[Shop] Refresh failed: {e}")
            await self.show_shop_home(update, context, page=0)
        elif data.startswith("shop_grp:"):
            await self.show_group_products(update, context, data.split(":", 1)[1])
        elif data.startswith("shop_item:"):
            await self.show_product_detail(update, context, data.split(":", 1)[1])
        elif data.startswith("shop_buy:"):
            await self.start_product_checkout(update, context, data.split(":", 1)[1])
        elif data.startswith("shop_guide:"):
            await self.show_product_guide(update, context, data.split(":", 1)[1])
        elif data.startswith("shop_email_ok:"):
            pid = data.split(":", 1)[1]
            ust = SHOP_USER_STATES.get(user_id)
            if not ust or ust.get("state") != "confirming_email" or ust.get("product_id") != pid:
                await q.answer("نشست وارد کردن ایمیل منقضی شده است. لطفاً دوباره امتحان کنید.", show_alert=True)
                await self.show_product_detail(update, context, pid)
                return
            confirmed_email = str(ust.get("email") or "").strip()
            SHOP_USER_STATES.pop(user_id, None)
            await self.start_product_checkout(update, context, pid, customer_email=confirmed_email)
        elif data.startswith("shop_email_edit:"):
            await q.answer()
            pid = data.split(":", 1)[1]
            SHOP_USER_STATES[user_id] = {"state": "waiting_email", "product_id": pid}
            await q.edit_message_text(
                "✏️ لطفاً آدرس <b>ایمیل صحیح</b> خود را دوباره ارسال کنید:",
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("❌ انصراف", callback_data=f"shop_item:{pid}")]]),
            )
        elif data.startswith("shop_verify:"):
            await self.verify_shop_invoice_callback(update, context, data.split(":", 1)[1])
        elif data == "shop_my_orders":
            await self.show_my_orders(update, context)
        elif data.startswith("shop_view_order:"):
            await q.answer()
            order = await self.db.get_shop_order(data.split(":", 1)[1])
            if order and order["telegram_id"] == user_id:
                await self._send_delivered_message(context.bot, user_id, order)
        elif data == "shop_admin":
            await q.answer()
            await self.show_admin_home(update, context)
        elif data == "shop_adm_sync":
            await self.admin_sync_catalog(update, context)
        elif data.startswith("shop_adm_list:"):
            page = int(data.split(":")[1]) if data.split(":")[1].isdigit() else 0
            await self.show_admin_products_list(update, context, page=page)
        elif data.startswith("shop_adm_flt:"):
            if not self._is_admin(user_id):
                return
            flt = data.split(":", 1)[1]
            SHOP_ADMIN_FILTERS.setdefault(user_id, {"filter": "all", "search": "", "page": 0})["filter"] = flt
            await self.show_admin_products_list(update, context, page=0)
        elif data == "shop_adm_search":
            if not self._is_admin(user_id):
                return
            await q.answer()
            SHOP_ADMIN_STATES[user_id] = {"state": "search"}
            await q.edit_message_text(
                "🔍 عبارت مورد نظر برای جست‌وجو در نام یا توضیحات محصول را ارسال کنید (مثلاً `Claude` یا `Canva`):",
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("🔙 انصراف", callback_data="shop_adm_list:0")]]),
            )
        elif data == "shop_adm_clear_search":
            if not self._is_admin(user_id):
                return
            SHOP_ADMIN_FILTERS.setdefault(user_id, {"filter": "all", "search": "", "page": 0})["search"] = ""
            await self.show_admin_products_list(update, context, page=0)
        elif data.startswith("shop_adm_tog:"):
            parts = data.split(":")
            await self.admin_toggle_product(update, context, parts[1], int(parts[2]) if len(parts) > 2 else 0)
        elif data.startswith("shop_adm_prod:"):
            await self.show_admin_product_detail(update, context, data.split(":", 1)[1])
        elif data.startswith("shop_adm_ptog:"):
            pid = data.split(":", 1)[1]
            prod = await self.db.get_shop_product(pid)
            if prod and not prod.get("enabled"):
                try:
                    live = await self.ps.get_product(pid)
                    raw_stock = live.get("stock")
                    in_stock = bool(live.get("inStock")) if "inStock" in live else (True if raw_stock is None else int(raw_stock or 0) > 0)
                    await self.db.update_shop_product_fields(pid, in_stock=1 if in_stock else 0, last_synced_at=int(time.time()))
                    if not in_stock:
                        await q.answer("⛔️ محصول ناموجود است.", show_alert=True)
                        return
                except Exception as e:
                    await q.answer(f"خطا: {str(e)[:80]}", show_alert=True)
                    return
            await self.db.toggle_shop_product_enabled(pid)
            await self.show_admin_product_detail(update, context, pid)
        elif data.startswith("shop_adm_chk:"):
            pid = data.split(":", 1)[1]
            prod = await self.db.get_shop_product(pid)
            if not prod:
                return
            res = await self.check_live_availability(prod, quantity=1, bot=None)
            msg = "🟢 موجود و قابل فروش!" if res["ok"] else f"🔴 {res['reason']}"
            if res.get("balance_usd") is not None:
                msg += f" | موجودی: ${res['balance_usd']:.2f}"
            await q.answer(msg[:190], show_alert=True)
            await self.show_admin_product_detail(update, context, pid)
        elif data.startswith("shop_adm_edit:"):
            if not self._is_admin(user_id):
                return
            await q.answer()
            _, field, pid = data.split(":", 2)
            SHOP_ADMIN_STATES[user_id] = {"state": f"edit_{field}", "product_id": pid}
            prompts = {
                "title": "📝 نام فارسی جدید را ارسال کنید (برای بازگشت به نام اصلی، `-` بفرستید):",
                "desc": "📄 توضیحات کوتاه فارسی محصول را ارسال کنید (برای پاک‌کردن `-` بفرستید):",
                "markup": "📈 درصد سود اختصاصی را فقط به عدد ارسال کنید (مثلاً `120` برای +120%):",
                "price": "🏷 قیمت ثابت فروش به تومان را ارسال کنید (مثلاً `450000`):",
            }
            await q.edit_message_text(
                prompts.get(field, "مقدار جدید را ارسال کنید:"),
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("🔙 انصراف", callback_data=f"shop_adm_prod:{pid}")]]),
            )
        elif data.startswith("shop_adm_resetp:"):
            if not self._is_admin(user_id):
                return
            pid = data.split(":", 1)[1]
            await self.db.update_shop_product_fields(pid, custom_price_toman=None, markup_pct_override=None)
            await q.answer("♻️ قیمت/سود به حالت پیش‌فرض بازگشت.")
            await self.show_admin_product_detail(update, context, pid)
        elif data == "shop_adm_settings":
            await self.show_admin_settings(update, context)
        elif data == "shop_adm_fetch_rate":
            if not self._is_admin(user_id):
                return
            await q.answer("در حال دریافت نرخ تتر از ارزدیجیتال...")
            live_rate = await fetch_arzdigital_usdt_toman()
            if live_rate:
                await self.db.set_setting("shop_usdt_toman_rate", str(live_rate))
                await q.answer(f"✅ نرخ تتر بروز شد: {live_rate:,} تومان", show_alert=True)
            else:
                await q.answer("❌ دریافت نرخ از ارزدیجیتال ناموفق بود. می‌توانید دستی تنظیم کنید.", show_alert=True)
            await self.show_admin_settings(update, context)
        elif data == "shop_adm_master_tog":
            if not self._is_admin(user_id):
                return
            cur = await self.db.get_setting("shop_enabled", "1")
            await self.db.set_setting("shop_enabled", "0" if cur == "1" else "1")
            await self.show_admin_settings(update, context)
        elif data.startswith("shop_adm_set:"):
            if not self._is_admin(user_id):
                return
            await q.answer()
            key = data.split(":", 1)[1]
            SHOP_ADMIN_STATES[user_id] = {"state": "set_global", "key": key}
            labels = {
                "shop_usdt_toman_rate": "نرخ دلار/تتر به تومان (مثلاً `290500`)",
                "shop_default_markup_pct": "درصد سود پیش‌فرض (مثلاً `100` برای +100%)",
                "shop_round_to_toman": "گام رند کردن قیمت به تومان (مثلاً `1000`)",
                "shop_low_balance_usd": "آستانه هشدار موجودی کم به دلار (مثلاً `5`)",
            }
            await q.edit_message_text(
                f"✏️ مقدار جدید برای <b>{labels.get(key, key)}</b> را ارسال کنید:",
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("🔙 انصراف", callback_data="shop_adm_settings")]]),
            )
        elif data == "shop_adm_orders":
            await self.show_admin_orders(update, context)
        elif data.startswith("shop_admin_retry:"):
            if not self._is_admin(user_id):
                return
            oid = data.split(":", 1)[1]
            await q.answer("در حال تلاش مجدد...")
            res = await self.fulfill_paid_shop_order(context.bot, oid)
            if res.get("ok"):
                await q.edit_message_text(f"✅ سفارش <code>{oid}</code> با موفقیت پردازش شد ({res.get('status')}).", parse_mode=ParseMode.HTML)
            else:
                await q.edit_message_text(f"❌ خطا در تلاش مجدد سفارش <code>{oid}</code>:\n<code>{_esc(res.get('error'))}</code>", parse_mode=ParseMode.HTML)

    async def handle_text_input(self, update: Update, context: ContextTypes.DEFAULT_TYPE) -> bool:
        """Returns True if message was consumed by a shop wizard state."""
        user_id = update.effective_user.id
        text = (update.message.text or "").strip()

        # Admin states
        ast = SHOP_ADMIN_STATES.get(user_id)
        if ast and self._is_admin(user_id):
            SHOP_ADMIN_STATES.pop(user_id, None)
            st = ast.get("state")
            if st == "search":
                SHOP_ADMIN_FILTERS.setdefault(user_id, {"filter": "all", "search": "", "page": 0})["search"] = text
                await self.show_admin_products_list(update, context, page=0)
                return True
            if st == "set_global":
                key = ast["key"]
                if key == "shop_usdt_toman_rate":
                    val = _parse_int_input(text)
                    if not val or val < 10_000:
                        await update.message.reply_text("❌ نرخ نامعتبر است.")
                        return True
                    await self.db.set_setting(key, str(val))
                elif key == "shop_round_to_toman":
                    val = _parse_int_input(text)
                    if not val or val < 1:
                        await update.message.reply_text("❌ عدد نامعتبر است.")
                        return True
                    await self.db.set_setting(key, str(val))
                elif key in ("shop_default_markup_pct", "shop_low_balance_usd"):
                    val = _parse_float_input(text)
                    if val is None or val < 0:
                        await update.message.reply_text("❌ عدد نامعتبر است.")
                        return True
                    await self.db.set_setting(key, str(val))
                await update.message.reply_text("✅ تنظیمات ذخیره شد.")
                await self.show_admin_settings(update, context)
                return True
            if st and st.startswith("edit_"):
                pid = ast["product_id"]
                if st == "edit_title":
                    await self.db.update_shop_product_fields(pid, display_title="" if text == "-" else text[:120])
                elif st == "edit_desc":
                    await self.db.update_shop_product_fields(pid, display_description="" if text == "-" else text[:700])
                elif st == "edit_markup":
                    val = _parse_float_input(text)
                    if val is None or val < 0:
                        await update.message.reply_text("❌ درصد نامعتبر است.")
                        return True
                    await self.db.update_shop_product_fields(pid, markup_pct_override=val, custom_price_toman=None)
                elif st == "edit_price":
                    val = _parse_int_input(text)
                    if not val or val < 1000:
                        await update.message.reply_text("❌ قیمت نامعتبر است.")
                        return True
                    await self.db.update_shop_product_fields(pid, custom_price_toman=val)
                await update.message.reply_text("✅ تغییرات محصول ذخیره شد.")
                await self.show_admin_product_detail(update, context, pid)
                return True

        # Customer email activation input -> confirmation step before HooshPay invoice
        ust = SHOP_USER_STATES.get(user_id)
        if ust and ust.get("state") == "waiting_email":
            if not EMAIL_RE.match(text):
                await update.message.reply_text("❌ آدرس ایمیل نامعتبر است. لطفاً یک ایمیل صحیح وارد کنید (مثلاً `name@gmail.com`).")
                return True
            pid = ust["product_id"]
            prod = await self.db.get_shop_product(pid)
            p_title = _product_title(prod) if prod else pid
            SHOP_USER_STATES[user_id] = {"state": "confirming_email", "product_id": pid, "email": text}
            await update.message.reply_text(
                f"📧 <b>تأیید ایمیل فعال‌سازی</b>\n\n"
                f"محصول: <b>{_esc_rich(p_title)}</b>\n"
                f"ایمیل واردشده: <code>{_esc(text)}</code>\n\n"
                "⚠️ لطفاً املای ایمیل را دقیق بررسی کنید؛ فعال‌سازی مستقیماً روی همین ایمیل انجام می‌شود.",
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([
                    [InlineKeyboardButton("✅ بله، ایمیل درست است و ادامه", callback_data=f"shop_email_ok:{pid}", style="success")],
                    [InlineKeyboardButton("✏️ ویرایش ایمیل", callback_data=f"shop_email_edit:{pid}")],
                    [InlineKeyboardButton("❌ انصراف", callback_data=f"shop_item:{pid}")],
                ]),
            )
            return True

        return False

    # ---------------- BACKGROUND JOBS ----------------

    async def auto_check_pending_invoices(self, context: ContextTypes.DEFAULT_TYPE):
        try:
            pending = await self.db.list_pending_shop_invoices()
            for o in pending:
                res = await self.hooshpay.verify_invoice(o["hooshpay_uid"])
                if res.get("paid") or str(res.get("status") or "").lower() == "paid":
                    await self.db.update_shop_order(o["order_id"], hooshpay_status="paid", paid_at=int(time.time()))
                    await self.fulfill_paid_shop_order(context.bot, o["order_id"], chat_id=o["telegram_id"])
        except Exception as e:
            logger.warning(f"[Shop] auto_check_pending_invoices error: {e}")

    async def auto_poll_activations(self, context: ContextTypes.DEFAULT_TYPE):
        try:
            awaiting = await self.db.list_awaiting_activation_orders()
            for o in awaiting:
                await self.poll_activation_order(context.bot, o["order_id"])
        except Exception as e:
            logger.warning(f"[Shop] auto_poll_activations error: {e}")

        # Auto-fulfill paid orders queued due to low ProdSeller USDT balance once admin tops up!
        await self.auto_retry_awaiting_balance(context)

    async def auto_retry_awaiting_balance(self, context: ContextTypes.DEFAULT_TYPE):
        if not self.ps.is_configured:
            return
        try:
            queued = await self.db.list_awaiting_balance_orders()
            if not queued:
                return
            bal_info = await self.ps.get_balance()
            avail = float(bal_info.get("balance") or 0.0)
            for o in queued:
                needed = float(o.get("cost_usd") or 0.0)
                if avail < needed:
                    continue
                res = await self.fulfill_paid_shop_order(context.bot, o["order_id"], chat_id=o["telegram_id"])
                if res.get("ok"):
                    avail = max(0.0, avail - needed)
                    await self.notify_admins(
                        context.bot,
                        f"✅ سفارش در انتظار موجودی <code>{o['order_id']}</code> پس از شارژ حساب به‌صورت خودکار انجام و برای مشتری ارسال شد!",
                    )
        except Exception as e:
            logger.warning(f"[Shop] auto_retry_awaiting_balance error: {e}")

    async def auto_refresh_catalog(self, context: ContextTypes.DEFAULT_TYPE):
        if not self.ps.is_configured:
            return
        try:
            prev_enabled_in_stock = {
                p["product_id"]: _product_title(p)
                for p in await self.db.list_shop_products(enabled_only=True, in_stock_only=True)
            }
            items = await self.ps.list_products(force_refresh=True)
            await self.db.upsert_shop_products_from_upstream(items)
            now_in_stock = {
                p["product_id"]
                for p in await self.db.list_shop_products(enabled_only=True, in_stock_only=True)
            }
            went_oos = [name for pid, name in prev_enabled_in_stock.items() if pid not in now_in_stock]
            if went_oos:
                await self.notify_admins(
                    context.bot,
                    "⚠️ <b>محصولات فعال فروشگاه ناموجود شدند (به‌طور خودکار مخفی شدند):</b>\n"
                    + "\n".join(f"• {_esc(n)}" for n in went_oos[:10]),
                )
            settings = await self.get_pricing_settings()
            bal = float((await self.ps.get_balance()).get("balance") or 0.0)
            global _LAST_LOW_BALANCE_ALERT_AT
            if bal < settings["low_balance_usd"] and (time.time() - _LAST_LOW_BALANCE_ALERT_AT) > 1800:
                _LAST_LOW_BALANCE_ALERT_AT = time.time()
                await self.notify_admins(
                    context.bot,
                    f"⚠️ <b>هشدار موجودی کم ProdSeller:</b> <b>${bal:.2f}</b> (کمتر از ${settings['low_balance_usd']:g})",
                )
        except Exception as e:
            logger.warning(f"[Shop] auto_refresh_catalog error: {e}")
