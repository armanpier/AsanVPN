import html
import logging
from typing import Optional

from telegram import InlineKeyboardButton, InlineKeyboardMarkup, Update
from telegram.constants import ParseMode
from telegram.ext import ContextTypes

logger = logging.getLogger("SupportTickets")

# In-memory wizard states keyed by telegram user_id
TICKET_USER_STATES: dict = {}
TICKET_ADMIN_STATES: dict = {}


def _esc(val) -> str:
    return html.escape(str(val or ""))


def _cat_label(cat: str) -> str:
    return "🛍 فروشگاه دیجیتال" if cat == "shop" else "🛡 فیلترشکن (VPN)"


def _status_label(st: str) -> str:
    return {
        "open": "🟢 باز (منتظر پاسخ)",
        "answered": "🔵 پاسخ‌داده‌شده",
        "closed": "⚪️ بسته‌شده",
    }.get(st, st)


class SupportTicketController:
    def __init__(self, db):
        self.db = db

    def _is_admin(self, user_id: int) -> bool:
        return self.db.is_admin(user_id)

    async def _legacy_support_url(self) -> tuple:
        supp = str(await self.db.get_setting("support_username", "@Asanvpnsupport_bot") or "@Asanvpnsupport_bot").strip()
        clean = supp.lstrip("@")
        return supp, f"https://t.me/{clean}"

    async def notify_admins_new_message(self, bot, ticket: dict, msg_text: str = "", photo_file_id: str = "", is_new: bool = True):
        tcode = ticket["ticket_code"]
        header = "🆕 <b>تیکت پشتیبانی جدید!</b>" if is_new else f"💬 <b>پاسخ جدید کاربر در تیکت {tcode}</b>"
        body = (
            f"{header}\n"
            f"🔖 کد تیکت: <code>{tcode}</code>\n"
            f"📂 بخش: {_cat_label(ticket['category'])}\n"
            f"👤 کاربر: <code>{ticket['telegram_id']}</code>\n"
            f"📌 موضوع: <b>{_esc(ticket['title'])}</b>\n"
            + (f"\n📝 متن پیام:\n{_esc(msg_text)}" if msg_text else "")
        )
        kb = InlineKeyboardMarkup([
            [
                InlineKeyboardButton("💬 پاسخ به تیکت", callback_data=f"sup_adm_reply:{tcode}", style="success"),
                InlineKeyboardButton("👁 مشاهده کامل", callback_data=f"sup_adm_view:{tcode}"),
            ],
            [InlineKeyboardButton("🔒 بستن تیکت", callback_data=f"sup_adm_close:{tcode}")],
        ])
        for aid in self.db.get_admin_ids():
            try:
                if photo_file_id:
                    await bot.send_photo(
                        chat_id=aid,
                        photo=photo_file_id,
                        caption=body[:1020],
                        parse_mode=ParseMode.HTML,
                        reply_markup=kb,
                    )
                else:
                    await bot.send_message(
                        chat_id=aid,
                        text=body[:4090],
                        parse_mode=ParseMode.HTML,
                        reply_markup=kb,
                    )
            except Exception as e:
                logger.warning(f"[Tickets] Failed notifying admin {aid}: {e}")

    # ---------------- CUSTOMER UI ----------------

    async def show_support_hub(self, update: Update, context: ContextTypes.DEFAULT_TYPE):
        user_id = update.effective_user.id
        TICKET_USER_STATES.pop(user_id, None)
        supp_handle, supp_url = await self._legacy_support_url()
        my_tickets = await self.db.list_user_support_tickets(user_id, limit=5)

        text = (
            "💬 <b>مرکز پشتیبانی آسان وی‌پی‌ان (AsanVPN)</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            "لطفاً یکی از روش‌های زیر را انتخاب کنید:\n\n"
            "• <b>ایجاد تیکت پشتیبانی:</b> ثبت موضوع و توضیحات (همراه با امکان ارسال عکس) و دریافت پاسخ مستقیم داخل همین ربات.\n"
            "• <b>تیکت‌های من:</b> پیگیری وضعیت و ارسال پیام یا عکس جدید.\n"
            f"• <b>چت با ربات پشتیبانی:</b> در صورت نیاز به گفتگوی مستقیم با <b>{_esc(supp_handle)}</b>."
        )
        rows = [
            [InlineKeyboardButton("🎫 ایجاد تیکت پشتیبانی", callback_data="sup_new", style="success")],
            [InlineKeyboardButton(f"📂 تیکت‌های من ({len(my_tickets)})", callback_data="sup_my")],
            [InlineKeyboardButton("🤖 چت مستقیم با ربات پشتیبانی", url=supp_url, style="primary")],
            [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home")],
        ]
        kb = InlineKeyboardMarkup(rows)
        if update.callback_query:
            await update.callback_query.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        else:
            await update.message.reply_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)

    async def show_category_picker(self, update: Update, context: ContextTypes.DEFAULT_TYPE):
        q = update.callback_query
        await q.answer()
        _, supp_url = await self._legacy_support_url()
        text = (
            "🎫 <b>ایجاد تیکت پشتیبانی جدید</b>\n\n"
            "لطفاً انتخاب کنید مشکل یا سوال شما در کدام بخش است:"
        )
        kb = InlineKeyboardMarkup([
            [InlineKeyboardButton("🛡 پشتیبانی فیلترشکن (VPN)", callback_data="sup_cat:vpn", style="primary")],
            [InlineKeyboardButton("🛍 پشتیبانی فروشگاه دیجیتال", callback_data="sup_cat:shop", style="success")],
            [InlineKeyboardButton("🤖 چت مستقیم با ربات پشتیبانی", url=supp_url)],
            [InlineKeyboardButton("🔙 بازگشت", callback_data="sup_home")],
        ])
        await q.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)

    async def prompt_ticket_title(self, update: Update, context: ContextTypes.DEFAULT_TYPE, category: str):
        user_id = update.effective_user.id
        cat = "shop" if category == "shop" else "vpn"
        TICKET_USER_STATES[user_id] = {"state": "waiting_title", "category": cat}
        text = (
            f"📌 <b>ثبت تیکت — {_cat_label(cat)}</b>\n\n"
            "لطفاً <b>تیتر (موضوع کوتاه)</b> تیکت خود را ارسال کنید:\n"
            "<i>مثال: مشکل در فعال‌سازی اکانت یا عدم اتصال سرور</i>"
        )
        kb = InlineKeyboardMarkup([[InlineKeyboardButton("❌ انصراف", callback_data="sup_home")]])
        if update.callback_query:
            await update.callback_query.answer()
            await update.callback_query.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        else:
            await update.message.reply_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)

    async def show_my_tickets(self, update: Update, context: ContextTypes.DEFAULT_TYPE):
        q = update.callback_query
        await q.answer()
        user_id = q.from_user.id
        tickets = await self.db.list_user_support_tickets(user_id, limit=12)
        _, supp_url = await self._legacy_support_url()
        if not tickets:
            await q.edit_message_text(
                "📂 شما هنوز هیچ تیکتی ثبت نکرده‌اید.",
                reply_markup=InlineKeyboardMarkup([
                    [InlineKeyboardButton("🎫 ایجاد تیکت پشتیبانی", callback_data="sup_new", style="success")],
                    [InlineKeyboardButton("🤖 چت با ربات پشتیبانی", url=supp_url)],
                    [InlineKeyboardButton("🔙 بازگشت", callback_data="sup_home")],
                ]),
            )
            return
        rows = []
        lines = ["📂 <b>تیکت‌های پشتیبانی شما:</b>\n"]
        for t in tickets:
            ic = "🟢" if t["status"] == "open" else ("🔵" if t["status"] == "answered" else "⚪️")
            lines.append(f"{ic} <code>{t['ticket_code']}</code> | {_esc(t['title'][:32])} | {_cat_label(t['category'])}")
            rows.append([InlineKeyboardButton(f"{ic} {t['ticket_code']} — {t['title'][:22]}", callback_data=f"sup_view:{t['ticket_code']}")])
        rows.append([InlineKeyboardButton("🎫 ایجاد تیکت جدید", callback_data="sup_new", style="success")])
        rows.append([InlineKeyboardButton("🔙 بازگشت", callback_data="sup_home")])
        await q.edit_message_text("\n".join(lines), reply_markup=InlineKeyboardMarkup(rows), parse_mode=ParseMode.HTML)

    async def show_ticket_thread(self, update: Update, context: ContextTypes.DEFAULT_TYPE, ticket_code: str, as_admin: bool = False):
        q = update.callback_query
        user_id = q.from_user.id
        ticket = await self.db.get_support_ticket(ticket_code)
        if not ticket:
            await q.answer("تیکت یافت نشد.", show_alert=True)
            return
        if not as_admin and ticket["telegram_id"] != user_id:
            await q.answer("دسترسی غیرمجاز.", show_alert=True)
            return
        await q.answer()

        msgs = await self.db.list_ticket_messages(ticket_code)
        lines = [
            f"🎫 <b>تیکت <code>{ticket_code}</code></b>",
            f"📂 بخش: {_cat_label(ticket['category'])}",
            f"📊 وضعیت: {_status_label(ticket['status'])}",
            f"📌 موضوع: <b>{_esc(ticket['title'])}</b>",
        ]
        if as_admin:
            lines.append(f"👤 کاربر: <code>{ticket['telegram_id']}</code>")
        lines.append("━━━━━━━━━━━━━━━━")
        photo_count = 0
        for m in msgs[-12:]:
            who = "🛠 پشتیبانی" if m["sender_role"] == "admin" else "👤 کاربر"
            txt = _esc(m.get("message_text") or "")
            if m.get("photo_file_id"):
                photo_count += 1
                txt = (f"🖼 [عکس پیوست #{photo_count}] " + txt).strip()
            lines.append(f"<b>{who}:</b> {txt}")

        _, supp_url = await self._legacy_support_url()
        rows = []
        if as_admin:
            rows.append([
                InlineKeyboardButton("💬 ارسال پاسخ (متن/عکس)", callback_data=f"sup_adm_reply:{ticket_code}", style="success"),
                InlineKeyboardButton(
                    "🔒 بستن تیکت" if ticket["status"] != "closed" else "🔓 بازگشایی",
                    callback_data=(f"sup_adm_close:{ticket_code}" if ticket["status"] != "closed" else f"sup_adm_reopen:{ticket_code}"),
                ),
            ])
            if photo_count > 0:
                rows.append([InlineKeyboardButton(f"🖼 مشاهده عکس‌های پیوست ({photo_count})", callback_data=f"sup_photos:{ticket_code}")])
            rows.append([InlineKeyboardButton("🔙 لیست تیکت‌ها", callback_data="sup_adm_list:open")])
        else:
            if ticket["status"] != "closed":
                rows.append([InlineKeyboardButton("💬 ارسال پیام / عکس جدید", callback_data=f"sup_reply:{ticket_code}", style="success")])
            if photo_count > 0:
                rows.append([InlineKeyboardButton(f"🖼 مشاهده عکس‌های پیوست ({photo_count})", callback_data=f"sup_photos:{ticket_code}")])
            rows.append([InlineKeyboardButton("🤖 چت مستقیم با ربات پشتیبانی", url=supp_url)])
            rows.append([InlineKeyboardButton("🔙 تیکت‌های من", callback_data="sup_my")])

        out_text = "\n".join(lines)
        if len(out_text) > 4000:
            out_text = out_text[:3990] + "\n..."
        await q.edit_message_text(out_text, reply_markup=InlineKeyboardMarkup(rows), parse_mode=ParseMode.HTML)

    # ---------------- ADMIN UI ----------------

    async def show_admin_tickets(self, update: Update, context: ContextTypes.DEFAULT_TYPE, status_filter: str = "open"):
        q = update.callback_query
        if not self._is_admin(q.from_user.id):
            return
        await q.answer()
        tickets = await self.db.list_admin_support_tickets(status_filter=status_filter, limit=15)
        open_cnt = await self.db.count_open_support_tickets()
        lines = [
            f"🎫 <b>مدیریت تیکت‌های پشتیبانی</b> (منتظر پاسخ: <b>{open_cnt}</b>)\n",
            f"نمایش: <b>{'تیکت‌های باز' if status_filter == 'open' else 'همه تیکت‌ها'}</b>",
        ]
        rows = [
            [
                InlineKeyboardButton("🟢 باز" if status_filter != "open" else "• 🟢 باز", callback_data="sup_adm_list:open"),
                InlineKeyboardButton("📋 همه" if status_filter != "all" else "• 📋 همه", callback_data="sup_adm_list:all"),
            ]
        ]
        if not tickets:
            lines.append("\n✅ تیکتی در این لیست وجود ندارد.")
        else:
            for t in tickets:
                ic = "🟢" if t["status"] == "open" else ("🔵" if t["status"] == "answered" else "⚪️")
                cat_ic = "🛍" if t["category"] == "shop" else "🛡"
                rows.append([InlineKeyboardButton(
                    f"{ic}{cat_ic} {t['ticket_code']} — {t['title'][:24]}",
                    callback_data=f"sup_adm_view:{t['ticket_code']}",
                )])
        rows.append([InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")])
        await q.edit_message_text("\n".join(lines), reply_markup=InlineKeyboardMarkup(rows), parse_mode=ParseMode.HTML)

    # ---------------- CALLBACK ROUTER ----------------

    async def callback_router(self, update: Update, context: ContextTypes.DEFAULT_TYPE):
        q = update.callback_query
        data = q.data or ""
        user_id = q.from_user.id

        if data == "sup_home":
            await q.answer()
            await self.show_support_hub(update, context)
        elif data == "sup_new":
            await self.show_category_picker(update, context)
        elif data.startswith("sup_new:"):
            await self.prompt_ticket_title(update, context, data.split(":", 1)[1])
        elif data.startswith("sup_cat:"):
            await self.prompt_ticket_title(update, context, data.split(":", 1)[1])
        elif data == "sup_my":
            await self.show_my_tickets(update, context)
        elif data.startswith("sup_view:"):
            await self.show_ticket_thread(update, context, data.split(":", 1)[1], as_admin=False)
        elif data.startswith("sup_reply:"):
            tcode = data.split(":", 1)[1]
            ticket = await self.db.get_support_ticket(tcode)
            if not ticket or ticket["telegram_id"] != user_id:
                await q.answer("تیکت یافت نشد.", show_alert=True)
                return
            await q.answer()
            TICKET_USER_STATES[user_id] = {"state": "reply_ticket", "ticket_code": tcode}
            await q.edit_message_text(
                f"💬 <b>ارسال پیام در تیکت <code>{tcode}</code></b>\n\n"
                "می‌توانید <b>متن</b> یا <b>عکس (با توضیح یا بدون توضیح)</b> ارسال کنید:",
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("❌ انصراف", callback_data=f"sup_view:{tcode}")]]),
            )
        elif data.startswith("sup_photos:"):
            tcode = data.split(":", 1)[1]
            ticket = await self.db.get_support_ticket(tcode)
            if not ticket or (ticket["telegram_id"] != user_id and not self._is_admin(user_id)):
                await q.answer("دسترسی غیرمجاز.", show_alert=True)
                return
            await q.answer("در حال ارسال عکس‌ها...")
            msgs = await self.db.list_ticket_messages(tcode)
            sent = 0
            for m in msgs:
                if m.get("photo_file_id"):
                    who = "پشتیبانی" if m["sender_role"] == "admin" else "کاربر"
                    cap = f"🖼 [{tcode}] {who}: {m.get('message_text') or ''}"[:1020]
                    await context.bot.send_photo(chat_id=user_id, photo=m["photo_file_id"], caption=cap)
                    sent += 1
            if sent == 0:
                await context.bot.send_message(chat_id=user_id, text="عکسی در این تیکت وجود ندارد.")
        elif data.startswith("sup_adm_list:"):
            await self.show_admin_tickets(update, context, status_filter=data.split(":", 1)[1])
        elif data.startswith("sup_adm_view:"):
            if not self._is_admin(user_id):
                return
            await self.show_ticket_thread(update, context, data.split(":", 1)[1], as_admin=True)
        elif data.startswith("sup_adm_reply:"):
            if not self._is_admin(user_id):
                return
            tcode = data.split(":", 1)[1]
            await q.answer()
            TICKET_ADMIN_STATES[user_id] = {"state": "admin_reply", "ticket_code": tcode}
            await q.edit_message_text(
                f"🛠 <b>پاسخ ادمین به تیکت <code>{tcode}</code></b>\n\n"
                "لطفاً پیام خود را به صورت <b>متن</b> یا <b>عکس (با توضیح دلخواه)</b> ارسال کنید:",
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("❌ انصراف", callback_data=f"sup_adm_view:{tcode}")]]),
            )
        elif data.startswith("sup_adm_close:"):
            if not self._is_admin(user_id):
                return
            tcode = data.split(":", 1)[1]
            ticket = await self.db.get_support_ticket(tcode)
            await self.db.set_support_ticket_status(tcode, "closed")
            await q.answer("🔒 تیکت بسته شد.")
            if ticket:
                try:
                    await context.bot.send_message(
                        chat_id=ticket["telegram_id"],
                        text=f"🔒 تیکت <code>{tcode}</code> ({_esc(ticket['title'])}) توسط پشتیبانی بسته شد.",
                        parse_mode=ParseMode.HTML,
                    )
                except Exception:
                    pass
            await self.show_ticket_thread(update, context, tcode, as_admin=True)
        elif data.startswith("sup_adm_reopen:"):
            if not self._is_admin(user_id):
                return
            tcode = data.split(":", 1)[1]
            await self.db.set_support_ticket_status(tcode, "open")
            await q.answer("🔓 تیکت بازگشایی شد.")
            await self.show_ticket_thread(update, context, tcode, as_admin=True)

    # ---------------- TEXT + PHOTO HANDLER ----------------

    async def handle_message_input(self, update: Update, context: ContextTypes.DEFAULT_TYPE) -> bool:
        """Consumes text OR photo messages when user or admin is inside a support ticket wizard."""
        msg = update.message
        if not msg:
            return False
        user_id = update.effective_user.id
        text = (msg.text or msg.caption or "").strip()
        photo_file_id = msg.photo[-1].file_id if getattr(msg, "photo", None) else ""

        # Admin reply state
        ast = TICKET_ADMIN_STATES.get(user_id)
        if ast and self._is_admin(user_id) and ast.get("state") == "admin_reply":
            if not text and not photo_file_id:
                await msg.reply_text("لطفاً متن یا عکس ارسال کنید.")
                return True
            tcode = ast["ticket_code"]
            ticket = await self.db.get_support_ticket(tcode)
            TICKET_ADMIN_STATES.pop(user_id, None)
            if not ticket:
                await msg.reply_text("❌ تیکت یافت نشد.")
                return True
            await self.db.add_ticket_message(tcode, user_id, "admin", text, photo_file_id)
            user_header = (
                f"🛠 <b>پاسخ پشتیبانی برای تیکت <code>{tcode}</code></b>\n"
                f"📌 موضوع: <b>{_esc(ticket['title'])}</b>"
                + (f"\n\n{_esc(text)}" if text else "")
            )
            user_kb = InlineKeyboardMarkup([
                [InlineKeyboardButton("💬 ارسال پاسخ / عکس", callback_data=f"sup_reply:{tcode}", style="success")],
                [InlineKeyboardButton("👁 مشاهده تیکت", callback_data=f"sup_view:{tcode}")],
            ])
            try:
                if photo_file_id:
                    await context.bot.send_photo(
                        chat_id=ticket["telegram_id"],
                        photo=photo_file_id,
                        caption=user_header[:1020],
                        parse_mode=ParseMode.HTML,
                        reply_markup=user_kb,
                    )
                else:
                    await context.bot.send_message(
                        chat_id=ticket["telegram_id"],
                        text=user_header[:4090],
                        parse_mode=ParseMode.HTML,
                        reply_markup=user_kb,
                    )
                await msg.reply_text(f"✅ پاسخ شما در تیکت <code>{tcode}</code> برای کاربر ارسال شد.", parse_mode=ParseMode.HTML)
            except Exception as e:
                logger.warning(f"[Tickets] Failed delivering admin reply to user: {e}")
                await msg.reply_text(f"⚠️ پاسخ ذخیره شد اما ارسال پیام به کاربر با خطا مواجه شد: {_esc(str(e)[:120])}", parse_mode=ParseMode.HTML)
            return True

        # User states
        ust = TICKET_USER_STATES.get(user_id)
        if not ust:
            return False

        st = ust.get("state")
        if st == "waiting_title":
            if not text:
                await msg.reply_text("لطفاً <b>تیتر (عنوان کوتاه)</b> تیکت خود را به‌صورت متنی ارسال کنید:", parse_mode=ParseMode.HTML)
                return True
            TICKET_USER_STATES[user_id] = {
                "state": "waiting_desc",
                "category": ust["category"],
                "title": text[:160],
            }
            await msg.reply_text(
                f"📝 تیتر ثبت شد: <b>{_esc(text[:160])}</b>\n\n"
                "حالا لطفاً <b>توضیحات کامل مشکل</b> را ارسال کنید.\n"
                "💡 <i>می‌توانید همراه توضیحات (یا به‌تنهایی) اسکرین‌شات/عکس هم ارسال کنید.</i>",
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("❌ انصراف", callback_data="sup_home")]]),
            )
            return True

        if st == "waiting_desc":
            if not text and not photo_file_id:
                await msg.reply_text("لطفاً توضیحات متنی یا یک عکس ارسال کنید.")
                return True
            TICKET_USER_STATES.pop(user_id, None)
            ticket = await self.db.create_support_ticket(
                telegram_id=user_id,
                category=ust["category"],
                title=ust["title"],
                message_text=text,
                photo_file_id=photo_file_id,
            )
            tcode = ticket["ticket_code"]
            await self.notify_admins_new_message(context.bot, ticket, msg_text=text, photo_file_id=photo_file_id, is_new=True)
            _, supp_url = await self._legacy_support_url()
            await msg.reply_text(
                f"✅ <b>تیکت پشتیبانی شما با موفقیت ثبت شد!</b>\n\n"
                f"🔖 کد تیکت: <code>{tcode}</code>\n"
                f"📂 بخش: {_cat_label(ticket['category'])}\n"
                f"📌 موضوع: <b>{_esc(ticket['title'])}</b>\n\n"
                "پاسخ پشتیبانی مستقیماً از طریق همین ربات برای شما ارسال خواهد شد.",
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([
                    [InlineKeyboardButton("📂 مشاهده تیکت", callback_data=f"sup_view:{tcode}")],
                    [InlineKeyboardButton("🤖 چت مستقیم با ربات پشتیبانی", url=supp_url)],
                ]),
            )
            return True

        if st == "reply_ticket":
            if not text and not photo_file_id:
                await msg.reply_text("لطفاً متن یا عکس ارسال کنید.")
                return True
            tcode = ust["ticket_code"]
            ticket = await self.db.get_support_ticket(tcode)
            TICKET_USER_STATES.pop(user_id, None)
            if not ticket:
                await msg.reply_text("❌ تیکت یافت نشد.")
                return True
            await self.db.add_ticket_message(tcode, user_id, "user", text, photo_file_id)
            await self.notify_admins_new_message(context.bot, ticket, msg_text=text, photo_file_id=photo_file_id, is_new=False)
            await msg.reply_text(
                f"✅ پیام شما در تیکت <code>{tcode}</code> ثبت و برای پشتیبانی ارسال شد.",
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("👁 مشاهده تیکت", callback_data=f"sup_view:{tcode}")]]),
            )
            return True

        return False
