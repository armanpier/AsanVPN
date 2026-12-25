import os
import re
import io
import html
import random
import asyncio
import logging
import time
from urllib.parse import urlsplit
import aiosqlite
import qrcode
from datetime import datetime
from telegram import (
    Update,
    InlineKeyboardMarkup,
    InlineKeyboardButton,
    ReplyKeyboardMarkup,
    ReplyKeyboardRemove,
    KeyboardButton,
    BotCommand,
    BotCommandScopeDefault,
    BotCommandScopeChat,
    MenuButtonCommands
)
from telegram.constants import ParseMode
from telegram.error import BadRequest
from telegram.ext import (
    Application,
    CommandHandler,
    MessageHandler,
    CallbackQueryHandler,
    ContextTypes,
    filters
)

from config import (
    BOT_TOKEN,
    ADMIN_IDS,
    BOT_USERNAME
)
from database import BotDatabase
from hooshpay import HooshPayClient
from worker_client import WorkerClient
from backup_manager import BackupManager
from shop_handlers import ShopController
from support_tickets import SupportTicketController
from sub_reminders import SubscriptionReminderController

# Logging
logging.basicConfig(
    format="%(asctime)s - %(name)s - %(levelname)s - %(message)s",
    level=logging.INFO
)
logger = logging.getLogger("AsanVpnBot")

db = BotDatabase()
hooshpay = HooshPayClient()
worker = WorkerClient()
backup_mgr = BackupManager()
shop = ShopController(db=db, hooshpay=hooshpay)
tickets = SupportTicketController(db=db)
reminders = SubscriptionReminderController(db=db, worker=worker)

CHANNEL_BACKUP_ID = "-1004389472709"

# In-memory states
USER_STATES = {}
ADMIN_STATES = {}

def is_admin(user_id: int) -> bool:
    return db.is_admin(user_id)

def get_inline_main_menu(user_id: int) -> InlineKeyboardMarkup:
    """ProdSeller-inspired clean 2-column colored inline main menu (reversible via admin toggle)."""
    rows = [
        [
            InlineKeyboardButton("🛍 فروشگاه اکانت و API", callback_data="shop_home:0", style="success"),
            InlineKeyboardButton("🛒 خرید اشتراک جدید", callback_data="buy_new_plan", style="danger"),
        ],
        [
            InlineKeyboardButton("🔄 تمدید و شارژ", callback_data="renew_flow"),
            InlineKeyboardButton("📊 وضعیت اشتراک", callback_data="status_flow"),
        ],
        [
            InlineKeyboardButton("🎁 تست رایگان", callback_data="claim_free_test"),
            InlineKeyboardButton("🎁 شارژ دیگری", callback_data="charge_other_flow", style="primary"),
        ],
        [
            InlineKeyboardButton("📥 دانلود اپ", callback_data="download_app_post"),
            InlineKeyboardButton("💬 پشتیبانی و تیکت", callback_data="sup_home", style="danger"),
        ],
    ]
    if is_admin(user_id):
        rows.append([
            InlineKeyboardButton("⚙️ پنل مدیریت هوشمند ربات", callback_data="admin_dashboard", style="primary")
        ])
    return InlineKeyboardMarkup(rows)


async def send_inline_main_menu(update: Update, context: ContextTypes.DEFAULT_TYPE, edit: bool = False):
    user = update.effective_user
    text = (
        "🏠 <b>منوی اصلی آسان وی‌پی‌ان (AsanVPN)</b>\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        f"سلام <b>{html.escape(user.first_name or 'کاربر')}</b> عزیز! بخش مورد نظر خود را انتخاب کنید:"
    )
    kb = get_inline_main_menu(user.id)
    if edit and update.callback_query:
        try:
            await update.callback_query.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
            return
        except BadRequest as e:
            if "message is not modified" in str(e).lower():
                return
        except Exception:
            pass
    await context.bot.send_message(
        chat_id=user.id,
        text=text,
        reply_markup=kb,
        parse_mode=ParseMode.HTML,
    )


def get_main_keyboard(user_id: int):
    # Palette: Orange Pink (#FF6F52 -> danger), Glacial Depth (#004E64 -> primary)
    keyboard = [
        [
            KeyboardButton("🛒 خرید اشتراک جدید", style="danger"),
            KeyboardButton("🔄 تمدید و شارژ اشتراک", style="danger")
        ],
        [
            KeyboardButton("📊 وضعیت اشتراک من", style="primary"),
            KeyboardButton("📥 دانلود اپلیکیشن", style="primary")
        ],
        [
            KeyboardButton("💬 ارتباط با پشتیبانی", style="primary"),
            KeyboardButton("🚀 شروع مجدد (منوی اصلی)", style="primary")
        ],
        [
            KeyboardButton("🎁 دریافت اشتراک تست رایگان", style="danger"),
            KeyboardButton("🎁 شارژ اشتراک دیگری", style="primary")
        ],
        [
            KeyboardButton("🛍 فروشگاه اکانت و API", style="success")
        ]
    ]
    if is_admin(user_id):
        keyboard.append([KeyboardButton("⚙️ پنل مدیریت هوشمند ربات", style="danger")])
    return ReplyKeyboardMarkup(keyboard, resize_keyboard=True, is_persistent=True)

# ----------------- USER FLOW: /start & WELCOME -----------------

WELCOME_VIDEO_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "welcome_ffd3c6.mp4")

DEFAULT_WELCOME_TEXT = (
    "✨ <b>به ربات هوشمند آسان وی‌پی‌ان (AsanVPN) خوش آمدید!</b> 🛡️⚡\n\n"
    "<blockquote>🚀 <b>اینترنت کاملاً آزاد، پرسرعت و پایدار بدون قطعی</b></blockquote>\n\n"
    "✦ ━━━━━━━━━━━━━━━━━ ✦\n"
    "🤖 <b>قابلیت‌های هوشمند ربات آسان وی‌پی‌ان:</b>\n\n"
    "💎 <b>خرید آنی و خودکار:</b> انتخاب پلن و پرداخت آنلاین مستقیم با کلیه کارت‌های شتاب.\n"
    "🔑 <b>تحویل فوری کد ۱۰ رقمی:</b> صدور خودکار کد اشتراک بلافاصله پس از پرداخت بدون معطلی.\n"
    "🔄 <b>شارژ تجمعی بدون سوخت حجم:</b> با خرید قبل از پایان اشتراک، حجم و روزها به اکانت فعلی شما افزوده می‌شود.\n"
    "📊 <b>استعلام لحظه‌ای:</b> مشاهده مانده حجم و روزهای باقیمانده در هر ساعت شبانه‌روز.\n"
    "📱 <b>اتصال با اپلیکیشن AsanVPN:</b> اتصال تک‌کلیکه با پروتکل‌های نوین ضد فیلتر (VLESS, Reality).\n"
    "💬 <b>پشتیبانی ۲۴ ساعته:</b> راهنمایی سریع و پاسخگویی به تمام سوالات شما.\n"
    "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
    "👇 <i>جهت شروع، یکی از گزینه‌های زیر را انتخاب نمایید:</i>"
)

async def start_handler(update: Update, context: ContextTypes.DEFAULT_TYPE):
    user = update.effective_user
    await db.register_user(user.id, user.username or "", user.first_name or "")
    USER_STATES.pop(user.id, None)
    ADMIN_STATES.pop(user.id, None)

    # Ensure menu button is activated for this specific chat
    try:
        await context.bot.set_chat_menu_button(chat_id=user.id, menu_button=MenuButtonCommands())
    except Exception:
        pass

    welcome_template = await db.get_setting("welcome_message")
    if not welcome_template:
        welcome_template = DEFAULT_WELCOME_TEXT

    welcome_text = welcome_template.replace("{name}", user.first_name or "کاربر")
    app_download_url = await db.get_setting("app_download_url", "https://github.com/armanpier/AsanVPN/releases/download/v1.2.0/AsanVPN-v1.2.0-universal.apk")
    support_username = await db.get_setting("support_username", "@Asanvpnsupport_bot")

    inline_kb = InlineKeyboardMarkup([
        [
            InlineKeyboardButton("🔙 شروع مجدد (منو)", callback_data="back_to_home", style="primary")
        ]
    ])

    video_file_id = await db.get_setting("welcome_video_file_id")
    video_sent = False
    chat_id = user.id

    # 1. Try sending cached video_file_id for instantaneous delivery
    if video_file_id:
        try:
            await context.bot.send_video(
                chat_id=chat_id,
                video=video_file_id,
                caption=welcome_text,
                parse_mode=ParseMode.HTML,
                reply_markup=inline_kb,
                supports_streaming=True
            )
            video_sent = True
        except Exception as e:
            logger.warning(f"Cached video_file_id failed: {e}. Falling back to local file.")
            await db.set_setting("welcome_video_file_id", "")

    # 2. Try sending local video file on server if not sent yet
    if not video_sent and os.path.exists(WELCOME_VIDEO_PATH):
        try:
            with open(WELCOME_VIDEO_PATH, "rb") as vf:
                sent_msg = await context.bot.send_video(
                    chat_id=chat_id,
                    video=vf,
                    caption=welcome_text,
                    parse_mode=ParseMode.HTML,
                    reply_markup=inline_kb,
                    supports_streaming=True
                )
            video_sent = True
            if sent_msg.video:
                await db.set_setting("welcome_video_file_id", sent_msg.video.file_id)
                logger.info(f"Welcome video cached on Telegram CDN: {sent_msg.video.file_id}")
        except Exception as e:
            logger.error(f"Failed to send local welcome video: {e}")

    # 3. Fallback to text message if video sending failed
    if not video_sent:
        if update.message:
            await update.message.reply_text(
                welcome_text,
                reply_markup=inline_kb,
                parse_mode=ParseMode.HTML
            )
        elif update.callback_query:
            await update.callback_query.message.reply_text(
                welcome_text,
                reply_markup=inline_kb,
                parse_mode=ParseMode.HTML
            )

    # Render either new clean Inline Menu (removes persistent keyboard) or classic persistent ReplyKeyboard
    try:
        ui_style = await db.get_setting("ui_menu_style", "inline")
        if ui_style == "inline":
            try:
                rm_msg = await context.bot.send_message(
                    chat_id=chat_id,
                    text="✨",
                    reply_markup=ReplyKeyboardRemove(),
                )
                await rm_msg.delete()
            except Exception:
                pass
            await send_inline_main_menu(update, context, edit=False)
        else:
            await context.bot.send_message(
                chat_id=chat_id,
                text="👇 برای دسترسی سریع، از منوی زیر یا دکمه <b>[ ☰ منو ]</b> استفاده فرمایید:",
                reply_markup=get_main_keyboard(user.id),
                parse_mode=ParseMode.HTML
            )
    except Exception as e:
        logger.error(f"Failed to send main keyboard prompt: {e}")

# ----------------- USER FLOW: BUY NEW PLAN -----------------

async def show_plans_menu(update: Update, context: ContextTypes.DEFAULT_TYPE):
    # Check maintenance mode
    m_mode = await db.get_setting("maintenance_mode", "0")
    user_id = update.effective_user.id
    if m_mode == "1" and not is_admin(user_id):
        msg = "⚠️ درگاه فروش به دلیل ارتقا و بهینه‌سازی شبکه موقتاً غیرفعال است. لطفاً ساعاتی دیگر مراجعه فرمایید."
        if update.message:
            await update.message.reply_text(msg)
        elif update.callback_query:
            await update.callback_query.edit_message_text(msg)
        return

    all_plans = await db.get_plans(active_only=True)
    back_kb = InlineKeyboardMarkup([[InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home")]])
    if not all_plans:
        msg = "❌ در حال حاضر هیچ پلنی فعال نیست. لطفاً بعداً بررسی نمایید."
        if update.message:
            await update.message.reply_text(msg, reply_markup=back_kb)
        elif update.callback_query:
            await update.callback_query.edit_message_text(msg, reply_markup=back_kb)
        return

    normal_rate = int(await db.get_setting("normal_price_per_gb", "5000") or 5000)
    vip_rate = int(await db.get_setting("vip_price_per_gb", "7000") or 7000)

    vip_plans = [p for p in all_plans if (p.get("tier") or "normal") == "vip"]
    normal_plans = [p for p in all_plans if (p.get("tier") or "normal") == "normal"]
    unlimited_plans = [p for p in all_plans if (p.get("tier") or "normal") == "unlimited"]

    has_volume = bool(vip_plans or normal_plans)
    unl_price = unlimited_plans[0]["price_toman"] if unlimited_plans else 350000

    text = (
        "🛍️ <b>انتخاب مدل اشتراک آسان وی‌پی‌ان:</b>\n\n"
        "📊 <b>۱. اشتراک حجمی (عادی و VIP):</b>\n"
        f"• ⚡ عادی: هر گیگ {normal_rate:,} تومان (اتصال هوشمند)\n"
        f"• 👑 \u200F<b>اشتراک VIP:</b> هر گیگ {vip_rate:,} تومان (پنل‌های اختصاصی باکیفیت، حجم مصرفی داخلی محسوب می‌شود)\n\n"
        "♾️ <b>۲. اشتراک نامحدود دو کاربره:</b>\n"
        f"• ۱ ماهه بدون محدودیت حجم برای ۲ دستگاه همزمان — <b>{unl_price:,} تومان</b>\n"
        "  <i>(تضمینی برای اتصال وجود ندارد و تا زمانی که شبکه داخلی اتصال به خارج کشور باز داشته باشد وصل باقی می‌ماند)</i>\n\n"
        "لطفاً مدل اشتراک مورد نظر خود را انتخاب فرمایید:"
    )

    user = update.effective_user or (update.callback_query and update.callback_query.from_user)
    uid = user.id if user else 0
    has_claimed = await db.has_claimed_test(uid) if uid else False
    has_paid = await db.has_paid_order(uid) if uid else False

    keyboard = []
    if not has_claimed and not has_paid:
        keyboard.append([
            InlineKeyboardButton("🎁 دریافت ۱ بار اشتراک تست رایگان (۱ گیگ)", callback_data="claim_free_test", style="danger")
        ])

    if has_volume:
        keyboard.append([
            InlineKeyboardButton("📊 اشتراک حجمی (عادی و VIP)", callback_data="buy_model:volume", style="primary")
        ])
    if len(unlimited_plans) == 1:
        up = unlimited_plans[0]
        keyboard.append([
            InlineKeyboardButton(
                f"♾️ اشتراک نامحدود دو کاربره ({up['price_toman']:,} تومان / ماه)",
                callback_data=f"buy_plan:{up['id']}",
                style="danger"
            )
        ])
    elif len(unlimited_plans) > 1:
        for up in unlimited_plans:
            keyboard.append([
                InlineKeyboardButton(
                    f"♾️ {up['title']} — {up['price_toman']:,} تومان",
                    callback_data=f"buy_plan:{up['id']}",
                    style="danger"
                )
            ])
    keyboard.append([
        InlineKeyboardButton("🎁 شارژ / تمدید اشتراک دیگری (با کد پین)", callback_data="charge_other_flow", style="primary")
    ])
    keyboard.append([InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home", style="primary")])

    reply_markup = InlineKeyboardMarkup(keyboard)
    if update.message:
        await update.message.reply_text(text, reply_markup=reply_markup, parse_mode=ParseMode.HTML)
    elif update.callback_query:
        await update.callback_query.edit_message_text(text, reply_markup=reply_markup, parse_mode=ParseMode.HTML)

async def show_volume_tiers_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()

    normal_rate = int(await db.get_setting("normal_price_per_gb", "5000") or 5000)
    vip_rate = int(await db.get_setting("vip_price_per_gb", "7000") or 7000)

    vip_plans = await db.get_plans(active_only=True, tier="vip")
    normal_plans = await db.get_plans(active_only=True, tier="normal")

    text = (
        "📊 <b>اشتراک حجمی — انتخاب سطح سرویس:</b>\n\n"
        f"👑 \u200F<b>اشتراک VIP — هر گیگ {vip_rate:,} تومان</b>\n"
        "• دسترسی اختصاصی به پنل‌های پرسرعت و باکیفیت VIP تاییدشده توسط مدیریت\n"
        "• مناسب ترید، بازی، کلاب‌هاوس، هوش مصنوعی و استفاده سنگین (حجم مصرفی داخلی محسوب می‌شود)\n\n"
        f"⚡ <b>اشتراک عادی — هر گیگ {normal_rate:,} تومان</b>\n"
        "• اتصال هوشمند و خودکار از بالاترین اولویت\n"
        "• اقتصادی، پایدار و پرسرعت برای استفاده روزمره\n\n"
        "لطفاً نوع اشتراک حجمی خود را انتخاب فرمایید:"
    )

    keyboard = []
    if vip_plans:
        keyboard.append([
            InlineKeyboardButton(f"👑 اشتراک حجمی VIP (گیگی {vip_rate:,} تومان)", callback_data="buy_tier:vip", style="danger")
        ])
    if normal_plans:
        keyboard.append([
            InlineKeyboardButton(f"⚡ اشتراک حجمی عادی (گیگی {normal_rate:,} تومان)", callback_data="buy_tier:normal", style="primary")
        ])
    keyboard.append([InlineKeyboardButton("🔙 بازگشت به انتخاب مدل اشتراک", callback_data="buy_new_plan")])
    keyboard.append([InlineKeyboardButton("🏠 منوی اصلی", callback_data="back_to_home")])

    await query.edit_message_text(text, reply_markup=InlineKeyboardMarkup(keyboard), parse_mode=ParseMode.HTML)

async def show_tier_plans_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()

    tier = query.data.split(":")[1]
    norm_tier = "vip" if tier == "vip" else "normal"
    plans = await db.get_plans(active_only=True, tier=norm_tier)

    if not plans:
        await query.edit_message_text(
            "❌ در حال حاضر پلن فعالی در این دسته وجود ندارد.",
            reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("🔙 بازگشت به انتخاب نوع اشتراک", callback_data="buy_new_plan")]])
        )
        return

    normal_rate = int(await db.get_setting("normal_price_per_gb", "5000") or 5000)
    vip_rate = int(await db.get_setting("vip_price_per_gb", "7000") or 7000)

    if norm_tier == "vip":
        text = (
            "👑 \u200F<b>لیست پلن‌های اشتراک VIP</b>\n\n"
            f"💎 تعرفه هر گیگابایت: <b>{vip_rate:,} تومان</b>\n"
            "🚀 دسترسی مستقیم به پنل‌های باکیفیت و پرسرعت VIP انتخاب‌شده توسط مدیریت (حجم مصرفی داخلی محسوب می‌شود).\n\n"
            "بسته مورد نظر خود را انتخاب نمایید:"
        )
    else:
        text = (
            "⚡ <b>لیست پلن‌های اشتراک عادی</b>\n\n"
            f"💎 تعرفه هر گیگابایت: <b>{normal_rate:,} تومان</b>\n"
            "🛡️ اتصال هوشمند خودکار از بالاترین اولویت.\n\n"
            "بسته مورد نظر خود را انتخاب نمایید:"
        )

    keyboard = []
    styles = ["danger", "primary"] if norm_tier == "vip" else ["primary", "danger"]
    prefix_icon = "👑" if norm_tier == "vip" else "⚡"
    for idx, plan in enumerate(plans):
        st = styles[idx % len(styles)]
        price_fa = f"{plan['price_toman']:,}"
        btn_text = f"{prefix_icon} {plan['title']} — {price_fa} تومان (۲ کاربر)"
        keyboard.append([InlineKeyboardButton(btn_text, callback_data=f"buy_plan:{plan['id']}", style=st)])

    keyboard.append([InlineKeyboardButton("🔙 بازگشت به انتخاب نوع حجمی (عادی / VIP)", callback_data="buy_model:volume")])
    keyboard.append([InlineKeyboardButton("🏠 منوی اصلی", callback_data="back_to_home")])

    await query.edit_message_text(text, reply_markup=InlineKeyboardMarkup(keyboard), parse_mode=ParseMode.HTML)

async def create_and_send_checkout_invoice(context: ContextTypes.DEFAULT_TYPE, query, plan_id: str, order_type: str = "new", target_pin: str = None):
    plan = await db.get_plan_by_id(plan_id)
    if not plan:
        await query.edit_message_text("❌ پلن انتخابی نامعتبر است.")
        return

    price_fa = f"{plan['price_toman']:,}"
    user = query.from_user
    is_gift_order = (order_type == "gift_renew")
    prefix = "GIFT" if is_gift_order else ("RENEW" if order_type == "renew" else "BUY")

    # Admin test purchase bypass: allows admin to test robot & worker provisioning without bank payment
    admin_bypass = await db.get_setting("admin_bypass_payment", "1")
    if is_admin(user.id) and admin_bypass == "1":
        await query.edit_message_text(
            f"👑 <b>[حالت تست مدیر]</b>\n\n"
            f"شما به عنوان ادمین ربات وارد شدید.\n"
            f"پلن <b>«{plan['title']}»</b> بدون نیاز به پرداخت در درگاه بانکی در حال صدور و فعال‌سازی آنی در سیستم است...\n"
            f"لطفاً چند لحظه شکیبا باشید ⏳",
            parse_mode=ParseMode.HTML
        )
        fake_uid = f"ADMIN_FREE_{int(time.time())}_{random.randint(1000, 9999)}"
        order_id = f"ADMIN_{prefix}_{user.id}_{int(time.time())}"

        await db.create_order(
            order_id=order_id,
            telegram_id=user.id,
            order_type=order_type,
            plan_id=plan_id,
            amount_toman=0,
            hooshpay_uid=fake_uid,
            payment_url="ADMIN_BYPASS_TEST",
            target_pin=target_pin
        )

        order = {
            "order_id": order_id,
            "hooshpay_uid": fake_uid,
            "telegram_id": user.id,
            "order_type": order_type,
            "plan_id": plan_id,
            "amount_toman": 0,
            "target_pin": target_pin
        }

        success = await fulfill_paid_order(context, order, tracking_code=f"ADMIN-FREE-{int(time.time())}")
        if not success:
            await query.message.reply_text("❌ خطا در فعال‌سازی آنی در ورکر کلودفلر یا پنل‌ها.")
        return

    loading_msg = await query.edit_message_text(
        "⏳ در حال صدور فاکتور پرداخت هوش‌پی...\nلطفاً چند لحظه شکیبا باشید.",
        parse_mode=ParseMode.HTML
    )

    prefix = "GIFT" if is_gift_order else ("RENEW" if order_type == "renew" else "BUY")
    order_id = f"{prefix}_{user.id}_{int(time.time())}"
    if is_gift_order:
        desc = f"شارژ هدیه اشتراک {target_pin} آسان وی‌پی‌ان ({plan['title']})"
    elif order_type == "renew":
        desc = f"تمدید اشتراک {target_pin} آسان وی‌پی‌ان ({plan['title']})"
    else:
        desc = f"خرید {plan['title']} آسان وی‌پی‌ان"

    invoice = await hooshpay.create_invoice(
        amount_toman=plan["price_toman"],
        order_id=order_id,
        description=desc
    )

    if not invoice or not invoice.get("payment_url"):
        await loading_msg.edit_text(
            "⚠️ خطا در ارتباط با درگاه پرداخت هوش‌پی.\n"
            "لطفاً مجدداً تلاش نمایید یا با پشتیبانی تماس حاصل فرمایید.",
            reply_markup=InlineKeyboardMarkup([
                [InlineKeyboardButton("🔙 بازگشت به لیست پلن‌ها", callback_data="back_to_plans")]
            ])
        )
        return

    uid = invoice["uid"]
    payment_url = invoice["payment_url"]

    # Save order to DB
    await db.create_order(
        order_id=order_id,
        telegram_id=user.id,
        order_type=order_type,
        plan_id=plan_id,
        amount_toman=plan["price_toman"],
        hooshpay_uid=uid,
        payment_url=payment_url,
        target_pin=target_pin
    )

    traffic_display = "نامحدود" if plan["traffic_gb"] == 0 else f"{plan['traffic_gb']} گیگابایت"
    raw_plan_tier = (plan.get("tier") or "normal").lower()
    if raw_plan_tier == "vip":
        plan_tier = "vip"
        tier_label = "👑 VIP (پنل‌های اختصاصی باکیفیت)"
        back_cb = "buy_tier:vip"
    elif raw_plan_tier == "unlimited":
        plan_tier = "unlimited"
        tier_label = "♾️ نامحدود دو کاربره (ماهیانه)"
        back_cb = "buy_new_plan"
    else:
        plan_tier = "normal"
        tier_label = "⚡ عادی (هوشمند آبشاری)"
        back_cb = "buy_tier:normal"
    if is_gift_order:
        type_title = "شارژ و تمدید اشتراک دیگری"
        target_info = f"\n🎁 <b>کد اشتراک مقصد:</b> <code>{target_pin}</code> (شارژ تجمعی روی حساب دیگری)" if target_pin else ""
    elif order_type == "renew":
        type_title = "تمدید و شارژ اشتراک"
        target_info = f"\n🔑 <b>کد اشتراک هدف:</b> <code>{target_pin}</code> (شارژ تجمعی)" if target_pin else ""
    else:
        type_title = "خرید اشتراک جدید"
        target_info = ""

    msg_text = (
        f"🧾 <b>پیش‌فاکتور {type_title}</b>\n\n"
        f"🏷️ <b>نوع اشتراک:</b> {tier_label}\n"
        f"📦 <b>پلن:</b> {plan['title']}\n"
        f"⏳ <b>مدت اعتبار:</b> {plan['days']} روز\n"
        f"📊 <b>ترافیک:</b> {traffic_display}\n"
        f"📱 <b>دستگاه‌های مجاز:</b> {plan['max_devices']} گوشی (۲ دستگاه همزمان){target_info}\n"
        f"💰 <b>مبلغ قابل پرداخت:</b> {price_fa} تومان\n\n"
        "💳 برای تکمیل خرید، دکمه <b>«پرداخت آنلاین»</b> را لمس کنید و پس از پرداخت به ربات بازگشته و دکمه <b>«بررسی پرداخت»</b> را بزنید:"
    )

    pay_keyboard = InlineKeyboardMarkup([
        [InlineKeyboardButton("💳 پرداخت آنلاین (هوش‌پی)", url=payment_url)],
        [InlineKeyboardButton("🔄 بررسی وضعیت و اعمال اشتراک", callback_data=f"verify_order:{uid}")],
        [InlineKeyboardButton("🔙 بازگشت به پلن‌ها", callback_data=back_cb), InlineKeyboardButton("🔄 منوی اصلی", callback_data="back_to_home")]
    ])

    await loading_msg.edit_text(msg_text, reply_markup=pay_keyboard, parse_mode=ParseMode.HTML)

async def plan_selected_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()

    plan_id = query.data.split(":")[1]
    plan = await db.get_plan_by_id(plan_id)
    if not plan:
        await query.edit_message_text("❌ پلن انتخابی نامعتبر است.")
        return

    user_id = query.from_user.id

    # Check if this user already has an active, unexpired subscription
    latest_pin = await db.get_user_latest_pin(user_id)
    has_active_plan = False
    active_user_data = None

    if latest_pin:
        active_user_data = await worker.get_user_by_pin(latest_pin)
        now = int(time.time())
        exp = (active_user_data.get("expires_at") or 0) if active_user_data else 0
        if active_user_data and exp > now:
            has_active_plan = True

    # If user has an active plan of the SAME tier, ASK whether to extend or buy a new one
    raw_plan_tier = (plan.get("tier") or "normal").lower()
    plan_tier = raw_plan_tier if raw_plan_tier in ("vip", "unlimited") else "normal"
    if active_user_data:
        raw_act_tier = (active_user_data.get("subscription_tier") or "normal").strip().lower()
        active_tier = raw_act_tier if raw_act_tier in ("normal", "vip", "unlimited") else "normal"
    else:
        active_tier = "normal"

    if has_active_plan and active_user_data and active_tier == plan_tier:
        now = int(time.time())
        exp = active_user_data.get("expires_at", now)
        rem_days = max(1, (exp - now) // 86400)
        exp_date_str = time.strftime('%Y-%m-%d', time.localtime(exp))
        price_fa = f"{plan['price_toman']:,}"
        traffic_desc = "حجم نامحدود" if plan["traffic_gb"] == 0 else f"حجم ({plan['traffic_gb']}GB)"
        back_cb = "buy_new_plan" if plan_tier == "unlimited" else f"buy_tier:{plan_tier}"

        ask_text = (
            "🔔 <b>اشتراک فعال شناسایی شد!</b>\n\n"
            f"شما در حال حاضر یک اشتراک فعال در سیستم دارید:\n"
            f"🔑 <b>کد اشتراک فعلی شما:</b> <code>{latest_pin}</code>\n"
            f"⏳ <b>اعتبار باقیمانده:</b> حدود {rem_days} روز (تا تاریخ {exp_date_str})\n"
            f"📦 <b>پلن انتخابی جدید:</b> {plan['title']} ({price_fa} تومان)\n\n"
            "لطفاً مشخص فرمایید که مایلید این پلن چگونه اعمال گردد؟\n\n"
            "🔄 <b>تمدید و شارژ اشتراک فعلی:</b>\n"
            f"{traffic_desc} و روزها ({plan['days']} روز) به همین کد <code>{latest_pin}</code> اضافه می‌شود (حجم فعلی نمی‌سوزد و نیازی به تغییر کد در برنامه نیست).\n\n"
            "➕ <b>دریافت اشتراک کاملاً جدید:</b>\n"
            "یک کد اختصاصی ۱۰ رقمی مجزا و مستقل برای شما صادر خواهد شد."
        )

        ask_keyboard = InlineKeyboardMarkup([
            [InlineKeyboardButton("🟠 تمدید و شارژ اشتراک فعلی", callback_data=f"choose_plan_action:renew:{plan_id}:{latest_pin}")],
            [InlineKeyboardButton("🟡 دریافت اشتراک جدید (۲ دستگاه مجزا)", callback_data=f"choose_plan_action:new:{plan_id}")],
            [InlineKeyboardButton("🔙 بازگشت به پلن‌ها", callback_data=back_cb), InlineKeyboardButton("🔄 منوی اصلی", callback_data="back_to_home")]
        ])

        await query.edit_message_text(ask_text, reply_markup=ask_keyboard, parse_mode=ParseMode.HTML)
        return

    # If user does NOT have an active plan, proceed directly to new checkout
    await create_and_send_checkout_invoice(context, query, plan_id, order_type="new", target_pin=None)

async def choose_plan_action_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()

    parts = query.data.split(":")
    action = parts[1]  # "renew" or "new"
    plan_id = parts[2]
    target_pin = parts[3] if len(parts) > 3 else None

    if action == "renew" and target_pin:
        await create_and_send_checkout_invoice(context, query, plan_id, order_type="renew", target_pin=target_pin)
    else:
        await create_and_send_checkout_invoice(context, query, plan_id, order_type="new", target_pin=None)

# ----------------- USER FLOW: RENEWAL -----------------

async def ask_renew_pin(update: Update, context: ContextTypes.DEFAULT_TYPE):
    user = update.effective_user
    user_id = user.id
    latest_pin = await db.get_user_latest_pin(user_id)

    if latest_pin:
        text = (
            "🔄 <b>تمدید و افزایش حجم اشتراک:</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            "🔑 <b>کد اشتراک فعال شما:</b>\n\n"
            f"👉  <code>{latest_pin}</code>  👈\n\n"
            "👆 <b>(کافیست یک‌بار روی کد بالا ضربه بزنید تا کپی شود)</b>\n\n"
            f"🚀 <a href=\"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={latest_pin}\"><b>کلیک کنید تا برنامه آسان وی‌پی‌ان خودکار باز و فعال شود</b></a>\n\n"
            "مایلید همین اشتراک را تمدید فرمایید یا کد اشتراک دیگری را شارژ کنید؟"
        )
        keyboard = InlineKeyboardMarkup([
            [InlineKeyboardButton("🚀 اتصال و فعال‌سازی مستقیم در برنامه", url=f"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={latest_pin}")],
            [InlineKeyboardButton("🍎 نسخه آیفون (Hiddify / Karing / V2Box)", url=f"https://asanvpn-worker.hi-deploy.workers.dev/ios?pin={latest_pin}")],
            [InlineKeyboardButton(f"🟠 تمدید همین اشتراک ({latest_pin})", callback_data=f"renew_pin_direct:{latest_pin}")],
            [InlineKeyboardButton("🎁 شارژ اشتراک دیگری (با کد پین)", callback_data="charge_other_flow")],
            [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home")]
        ])
        if update.message:
            await update.message.reply_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)
        elif update.callback_query:
            await update.callback_query.edit_message_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)
        return

    USER_STATES[user_id] = "waiting_for_renew_pin"
    text = (
        "🔄 <b>تمدید اشتراک آسان وی‌پی‌ان:</b>\n\n"
        "لطفاً <b>کد اختصاصی ۱۰ رقمی (یا ۸ رقمی)</b> اشتراک خود را (یا کد اشتراک کاربر دیگری که قصد شارژ آن را دارید) ارسال فرمایید:"
    )
    keyboard = InlineKeyboardMarkup([
        [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home")]
    ])
    if update.message:
        await update.message.reply_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)
    elif update.callback_query:
        await update.callback_query.edit_message_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)

def _format_subscription_tier_badge(raw_tier: str, max_devices: int = 2) -> str:
    """Return a user-friendly Persian label for a subscription_tier value."""
    norm = str(raw_tier or "normal").strip().lower()
    if norm == "vip":
        return "👑 VIP"
    if norm == "unlimited":
        return "♾️ نامحدود دو کاربره" if max_devices == 2 else "♾️ نامحدود"
    return "⚡ عادی"

def _mask_account_name(name: str) -> str:
    """Mask an account name for privacy when another Telegram user recharges a PIN."""
    clean = str(name or "").strip()
    if not clean:
        return "کاربر آسان وی‌پی‌ان"
    if len(clean) <= 2:
        return clean[0] + "*"
    if len(clean) <= 4:
        return clean[0] + ("*" * (len(clean) - 2)) + clean[-1]
    return clean[:2] + "***" + clean[-2:]

async def _resolve_pin_ownership(payer_telegram_id: int, pin: str, user_record: dict = None, force_gift: bool = False) -> tuple:
    """
    Returns (is_third_party_recharge: bool, owner_telegram_ids: list[int]).
    - If force_gift is True, always treat as third-party gift recharge so the PIN is never linked to the payer.
    - Otherwise, if the PIN has known owner(s) and payer is NOT one of them, treat as third-party gift recharge.
    - If the PIN has no known owner(s) and force_gift is False, keep legacy self-renew behavior.
    """
    owner_ids = list(await db.get_linked_telegram_ids_by_pin(pin))
    vps_tid_raw = str((user_record or {}).get("telegram_id") or "").strip()
    if vps_tid_raw.isdigit():
        vps_tid = int(vps_tid_raw)
        if vps_tid > 0 and vps_tid not in owner_ids:
            owner_ids.append(vps_tid)
    other_owners = [oid for oid in owner_ids if oid != payer_telegram_id]
    if force_gift:
        return True, other_owners
    if owner_ids and payer_telegram_id not in owner_ids:
        return True, other_owners
    return False, other_owners

async def ask_charge_other_pin(update: Update, context: ContextTypes.DEFAULT_TYPE):
    """Entry point allowing any Telegram user to buy/recharge a subscription for another user's PIN."""
    user = update.effective_user
    user_id = user.id
    USER_STATES[user_id] = "waiting_for_gift_pin"
    text = (
        "🎁 <b>شارژ و تمدید اشتراک برای کاربر دیگر:</b>\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        "شما می‌توانید با وارد کردن <b>کد اشتراک ۱۰ رقمی (یا ۸ رقمی)</b> هر کاربر دیگر، اکانت او را به صورت <b>تجمعی</b> (بدون سوختن حجم و روزهای باقی‌مانده) شارژ یا تمدید کنید.\n\n"
        "🔒 <i>این کد به حساب تلگرام شما متصل نمی‌شود و پس از پرداخت، نتیجه به صورت خودکار به مالک اشتراک نیز اطلاع داده می‌شود.</i>\n\n"
        "👇 لطفاً هم‌اکنون <b>کد ۱۰ رقمی (یا ۸ رقمی)</b> اشتراک مقصد را ارسال فرمایید:"
    )
    keyboard = InlineKeyboardMarkup([
        [InlineKeyboardButton("🛒 خرید اشتراک جدید (صدور کد مستقل)", callback_data="buy_new_plan")],
        [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home")]
    ])
    if update.message:
        await update.message.reply_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)
    elif update.callback_query:
        await update.callback_query.edit_message_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)

async def charge_other_flow_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()
    await ask_charge_other_pin(update, context)

async def renew_manual_input_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()
    user_id = query.from_user.id
    USER_STATES[user_id] = "waiting_for_renew_pin"
    text = (
        "🔄 <b>تمدید اشتراک با کد دستی:</b>\n\n"
        "لطفاً <b>کد اختصاصی ۱۰ رقمی (یا ۸ رقمی)</b> اشتراک خود یا کاربر دیگر را ارسال فرمایید:"
    )
    keyboard = InlineKeyboardMarkup([
        [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home")]
    ])
    await query.edit_message_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)

async def handle_renew_pin_input(update_or_query, context: ContextTypes.DEFAULT_TYPE, pin: str, is_gift_flow: bool = False):
    is_query = hasattr(update_or_query, "message") and hasattr(update_or_query, "data")
    user = update_or_query.from_user if is_query else update_or_query.effective_user
    USER_STATES.pop(user.id, None)

    if is_query:
        msg = await update_or_query.edit_message_text("🔍 در حال استعلام وضعیت کد اشتراک از سرور...")
    else:
        msg = await update_or_query.message.reply_text("🔍 در حال استعلام وضعیت کد اشتراک از سرور...")

    user_record = await worker.get_user_by_pin(pin)

    if not user_record:
        await msg.edit_text(
            f"❌ کد اشتراک <code>{pin}</code> در سیستم یافت نشد.\n\n"
            "لطفاً از صحت کد ۱۰ رقمی (یا ۸ رقمی) اطمینان حاصل کرده یا یک اشتراک جدید خریداری فرمایید.",
            parse_mode=ParseMode.HTML,
            reply_markup=InlineKeyboardMarkup([
                [InlineKeyboardButton("🟡 خرید اشتراک جدید", callback_data="buy_new_plan")],
                [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home")]
            ])
        )
        return

    expires_at = user_record.get("expires_at")
    now = int(time.time())
    if expires_at and expires_at > now:
        days_left = max(0, (expires_at - now) // 86400)
        status_str = f"🟢 فعال ({days_left} روز باقی‌مانده)"
    else:
        status_str = "🔴 منقضی شده"

    raw_rec_tier = (user_record.get("subscription_tier") or "normal").strip().lower()
    if raw_rec_tier == "vip":
        pin_tier = "vip"
        tier_badge = "👑 VIP"
    elif raw_rec_tier == "unlimited":
        pin_tier = "unlimited"
        tier_badge = "♾️ نامحدود دو کاربره"
    else:
        pin_tier = "normal"
        tier_badge = "⚡ عادی"

    is_gift, _other_owners = await _resolve_pin_ownership(user.id, pin, user_record, force_gift=is_gift_flow)
    raw_name = str(user_record.get("name") or "کاربر آسان وی‌پی‌ان")
    display_name = html.escape(_mask_account_name(raw_name) if is_gift else raw_name)

    tot_bytes = int(user_record.get("traffic_total_bytes") or 0)
    rem_bytes = user_record.get("traffic_remaining_bytes")
    if tot_bytes <= 0 and (rem_bytes is None or int(rem_bytes) < 0):
        traffic_status_str = "نامحدود"
    elif rem_bytes is not None and int(rem_bytes) <= 0 and tot_bytes > 0:
        traffic_status_str = "اتمام حجم"
    elif rem_bytes is not None:
        traffic_status_str = f"{round(max(0, int(rem_bytes)) / (1024**3), 1)} گیگابایت باقی‌مانده"
    else:
        traffic_status_str = f"{round(tot_bytes / (1024**3), 1)} گیگابایت"

    if is_gift:
        text = (
            "🎁 <b>اطلاعات اشتراک مقصد جهت شارژ:</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            f"🔑 <b>کد اشتراک مقصد:</b> <code>{pin}</code>\n"
            f"🏷️ <b>نام اکانت (محافظت‌شده):</b> {display_name}\n"
            f"💎 <b>نوع اشتراک:</b> {tier_badge}\n"
            f"⏱️ <b>وضعیت کنونی:</b> {status_str}\n"
            f"📊 <b>حجم فعلی:</b> {traffic_status_str}\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            "🔒 <i>این کد به حساب تلگرام شما اضافه نمی‌شود؛ حجم و روزهای انتخابی مستقیماً به همین کد افزوده می‌شود.</i>\n\n"
            "بسته شارژ مورد نظر خود را انتخاب فرمایید:"
        )
    else:
        text = (
            "👤 <b>اطلاعات اشتراک شما جهت تمدید:</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            "🔑 <b>کد اشتراک:</b>\n\n"
            f"👉  <code>{pin}</code>  👈\n\n"
            "👆 <b>(کافیست یک‌بار روی کد بالا ضربه بزنید تا کپی شود)</b>\n\n"
            f"🚀 <a href=\"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={pin}\"><b>کلیک کنید تا برنامه آسان وی‌پی‌ان خودکار باز و فعال شود</b></a>\n\n"
            f"🏷️ <b>نام اکانت:</b> {display_name}\n"
            f"💎 <b>نوع اشتراک:</b> {tier_badge}\n"
            f"⏱️ <b>وضعیت کنونی:</b> {status_str}\n"
            f"📊 <b>حجم فعلی:</b> {traffic_status_str}\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            "بسته تمدید مورد نظر خود را انتخاب فرمایید:"
        )

    plans = await db.get_plans(active_only=True, tier=pin_tier)
    if not plans:
        plans = await db.get_plans(active_only=True)
    keyboard = []
    if not is_gift:
        keyboard.append([InlineKeyboardButton("🚀 اتصال و فعال‌سازی مستقیم در برنامه", url=f"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={pin}")])
        keyboard.append([InlineKeyboardButton("🍎 نسخه آیفون (Hiddify / Karing / V2Box)", url=f"https://asanvpn-worker.hi-deploy.workers.dev/ios?pin={pin}")])
    palette_dots = ["🟡", "🟠", "🔵", "🟣"]
    cb_prefix = "gift_opt" if is_gift else "renew_opt"
    action_label = "شارژ" if is_gift else "تمدید"
    for idx, p in enumerate(plans):
        dot = palette_dots[idx % len(palette_dots)]
        price_fa = f"{p['price_toman']:,}"
        btn_text = f"{dot} {action_label} {p['title']} — {price_fa} تومان"
        keyboard.append([InlineKeyboardButton(btn_text, callback_data=f"{cb_prefix}:{pin}:{p['id']}")])

    keyboard.append([InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home")])

    await msg.edit_text(text, reply_markup=InlineKeyboardMarkup(keyboard), parse_mode=ParseMode.HTML)

async def renew_option_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()

    parts = query.data.split(":")
    pin = parts[1]
    plan_id = parts[2]
    await create_and_send_checkout_invoice(context, query, plan_id, order_type="renew", target_pin=pin)

async def gift_option_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()

    parts = query.data.split(":")
    pin = parts[1]
    plan_id = parts[2]
    await create_and_send_checkout_invoice(context, query, plan_id, order_type="gift_renew", target_pin=pin)

# ----------------- PAYMENT FULFILLMENT & NOTIFICATIONS -----------------

async def notify_admins(context: ContextTypes.DEFAULT_TYPE, message_html: str, exclude_id: int = None):
    notify_sale = await db.get_setting("notify_admin_on_sale", "1")
    if notify_sale != "1":
        return

    admin_targets = db.get_admin_ids()
    for aid in admin_targets:
        if exclude_id and aid == exclude_id:
            continue
        try:
            await context.bot.send_message(chat_id=aid, text=message_html, parse_mode=ParseMode.HTML)
        except Exception as e:
            logger.error(f"Failed to notify admin {aid}: {e}")

async def fulfill_paid_order(context: ContextTypes.DEFAULT_TYPE, order: dict, tracking_code: str) -> bool:
    uid = order["hooshpay_uid"]
    telegram_id = order["telegram_id"]
    order_type = order.get("order_type", "new")
    app_download_url = await db.get_setting("app_download_url", "https://github.com/armanpier/AsanVPN/releases/download/v1.2.0/AsanVPN-v1.2.0-universal.apk")
    support_username = await db.get_setting("support_username", "@Asanvpnsupport_bot")
    is_admin_test = str(tracking_code).startswith("ADMIN-")

    plan = await db.get_plan_by_id(order.get("plan_id"))
    days = plan["days"] if plan else 30
    traffic_gb = plan["traffic_gb"] if plan else 10
    max_devices = int(plan.get("max_devices") or 2) if plan else 2
    plan_title = plan["title"] if plan else f"{traffic_gb} گیگابایت - {days} روز"

    # Atomically claim pending order to prevent concurrent double-extension / double-provisioning
    claimed = await db.claim_order_for_fulfillment(uid)
    if not claimed:
        latest = await db.get_order_by_uid(uid)
        return bool(latest and latest.get("status") == "paid")

    target_pin = order.get("target_pin")
    is_cumulative = False
    is_unexpired_upgrade = False

    if order_type in ("renew", "gift_renew") or target_pin:
        if target_pin:
            is_cumulative = True
            is_unexpired_upgrade = True

    if is_cumulative and target_pin:
        # Determine whether this recharge targets another user's PIN (never attach it to payer's account)
        is_gift_order = (order_type == "gift_renew")
        if not is_gift_order:
            target_rec = await worker.get_user_by_pin(target_pin)
            is_gift_order, other_owners = await _resolve_pin_ownership(telegram_id, target_pin, target_rec, force_gift=False)
        else:
            target_rec = await worker.get_user_by_pin(target_pin)
            _, other_owners = await _resolve_pin_ownership(telegram_id, target_pin, target_rec, force_gift=True)

        # Extend existing active PIN cumulatively on Worker and remote panels
        res = await worker.extend_user(pin=target_pin, days=days, traffic_gb=traffic_gb)
        if not res or res.get("status") != "success":
            await db.release_order_claim(uid)
            logger.error(f"Failed to extend PIN {target_pin} for order {uid}")
            return False

        await db.mark_order_paid(uid, tracking_code, assigned_pin=target_pin)
        if not is_gift_order:
            await db.link_pin_to_user(telegram_id, target_pin)

        new_exp = res.get("new_expires_at")
        exp_str = time.strftime('%Y-%m-%d %H:%M', time.localtime(new_exp)) if new_exp else f"{days} روز اضافه شد"
        total_traffic_bytes = res.get("traffic_total_bytes", 0)
        total_traffic_gb = "نامحدود" if (traffic_gb == 0 and (total_traffic_bytes or 0) == 0) else (round(total_traffic_bytes / (1024**3), 1) if total_traffic_bytes else traffic_gb)
        added_traffic_disp = "نامحدود" if traffic_gb == 0 else f"{traffic_gb} گیگابایت"
        total_traffic_disp = "نامحدود" if total_traffic_gb == "نامحدود" else f"{total_traffic_gb} گیگابایت"

        if is_gift_order:
            test_tag = "[تست مدیر] " if is_admin_test else ""
            success_text = (
                f"🎁 <b>{test_tag}شارژ اشتراک مقصد با موفقیت انجام شد!</b>\n\n"
                f"اشتراک با کد <code>{target_pin}</code> به صورت <b>تجمعی</b> شارژ و تمدید گردید:\n\n"
                f"🔑 <b>کد اشتراک شارژ شده:</b> <code>{target_pin}</code>\n"
                f"➕ <b>حجم اضافه شده:</b> {added_traffic_disp}\n"
                f"➕ <b>اعتبار زمانی اضافه شده:</b> {days} روز\n"
                f"📊 <b>مجموع کل حجم اشتراک:</b> {total_traffic_disp}\n"
                f"⏳ <b>تاریخ انقضای جدید:</b> {exp_str}\n\n"
                "🔒 <i>این کد به حساب تلگرام شما متصل نشد و تغییرات بلافاصله برای مالک اشتراک فعال است.</i>\n\n"
                f"🧾 <b>کد رهگیری:</b> <code>{tracking_code}</code>\n"
                "🙏 از همراهی و اعتماد شما سپاسگزاریم."
            )
        elif is_admin_test:
            success_text = (
                "👑 <b>[تست مدیر] شارژ و ارتقای تجمعی اشتراک شما!</b>\n\n"
                f"اشتراک فعال شما با کد <code>{target_pin}</code> به صورت آزمایشی (بدون نیاز به پرداخت درگاه) شارژ و تمدید گردید:\n\n"
                f"🔑 <b>کد اشتراک شما:</b>\n"
                f"👉  <code>{target_pin}</code>  👈\n"
                "<i>(برای کپی، کافیست روی کد بالا ضربه بزنید)</i>\n\n"
                f"🚀 <a href=\"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={target_pin}\"><b>کلیک کنید تا برنامه آسان وی‌پی‌ان خودکار باز و فعال شود</b></a>\n\n"
                f"➕ <b>حجم اضافه شده:</b> {added_traffic_disp}\n"
                f"➕ <b>اعتبار زمانی اضافه شده:</b> {days} روز\n"
                f"📊 <b>مجموع کل حجم اشتراک:</b> {total_traffic_disp}\n"
                f"⏳ <b>تاریخ انقضای جدید:</b> {exp_str}\n\n"
                "📱 <b>راهنمای اتصال:</b>\n"
                "حجم و زمان تستی بلافاصله در سیستم ثبت شد و در برنامه بدون نیاز به تغییر کد فعال است!\n\n"
                f"🧾 <b>شناسه سفارش تستی:</b> <code>{tracking_code}</code>"
            )
        elif is_unexpired_upgrade:
            success_text = (
                "🎉 <b>شارژ و ارتقای تجمعی اشتراک شما!</b>\n\n"
                f"اشتراک فعال شما با کد <code>{target_pin}</code> هنوز منقضی نشده بود؛ بنابراین حجم و روزهای پلن جدید به صورت <b>تجمعی</b> به اشتراک فعلی شما افزوده شد:\n\n"
                f"🔑 <b>کد اشتراک شما:</b>\n"
                f"👉 <code>{target_pin}</code> 👈\n"
                "<i>(برای کپی، کافیست روی کد بالا ضربه بزنید)</i>\n\n"
                f"➕ <b>حجم اضافه شده:</b> {added_traffic_disp}\n"
                f"➕ <b>اعتبار زمانی اضافه شده:</b> {days} روز\n"
                f"📊 <b>مجموع کل حجم اشتراک:</b> {total_traffic_disp}\n"
                f"⏳ <b>تاریخ انقضای جدید:</b> {exp_str}\n\n"
                "📱 <b>راهنمای اتصال:</b>\n"
                "نیازی به تغییر هیچ کدی در نرم‌افزار آسان وی‌پی‌ان نیست؛ حجم و زمان جدید بلافاصله اعمال گردید و می‌توانید به اتصال خود ادامه دهید!\n\n"
                f"🧾 <b>کد رهگیری تراکنش هوش‌پی:</b> <code>{tracking_code}</code>\n"
                "🙏 از همراهی و اعتماد شما سپاسگزاریم."
            )
        else:
            success_text = (
                "🎉 <b>اشتراک شما با موفقیت تمدید شد!</b>\n\n"
                f"🔑 <b>کد اشتراک:</b> <code>{target_pin}</code>\n"
                f"➕ <b>حجم اضافه شده:</b> {added_traffic_disp}\n"
                f"⏳ <b>اعتبار زمانی اضافه شده:</b> {days} روز\n"
                f"📊 <b>مجموع کل حجم:</b> {total_traffic_disp}\n"
                f"⏳ <b>تاریخ انقضای جدید:</b> {exp_str}\n\n"
                f"🧾 <b>کد رهگیری هوش‌پی:</b> <code>{tracking_code}</code>\n\n"
                "🚀 بدون نیاز به تغییر در اپلیکیشن، اتصال شما هم‌اکنون با حداکثر سرعت فعال است."
            )

        try:
            await context.bot.send_message(
                chat_id=telegram_id,
                text=success_text,
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([
                    [InlineKeyboardButton("🟣 دانلود اپلیکیشن اندروید", url=app_download_url)],
                    [InlineKeyboardButton("🟤 پشتیبانی تلگرام", url=f"https://t.me/{support_username.lstrip('@')}")],
                    [InlineKeyboardButton("🔄 شروع مجدد / منوی اصلی 🚀", callback_data="back_to_home")]
                ])
            )
            await context.bot.send_message(
                chat_id=telegram_id,
                text="👇 منوی دسترسی سریع ربات آسان وی‌پی‌ان (همواره در پایین صفحه در دسترس شماست):",
                reply_markup=get_main_keyboard(telegram_id)
            )
        except Exception as e:
            logger.error(f"Failed to send success msg to {telegram_id}: {e}")

        # Notify original owner(s) when someone else recharges their PIN (without leaking payer identity)
        if is_gift_order and other_owners:
            owner_notice = (
                "🎁 <b>مژده! اشتراک شما توسط کاربر دیگری شارژ شد!</b>\n\n"
                f"🔑 <b>کد اشتراک:</b> <code>{target_pin}</code>\n"
                f"➕ <b>حجم اضافه شده:</b> {added_traffic_disp}\n"
                f"➕ <b>اعتبار زمانی اضافه شده:</b> {days} روز\n"
                f"📊 <b>مجموع کل حجم:</b> {total_traffic_disp}\n"
                f"⏳ <b>تاریخ انقضای جدید:</b> {exp_str}\n\n"
                "🚀 نیازی به تغییر هیچ کدی در برنامه نیست؛ حجم و زمان جدید هم‌اکنون فعال است."
            )
            for oid in other_owners:
                try:
                    await context.bot.send_message(chat_id=oid, text=owner_notice, parse_mode=ParseMode.HTML)
                except Exception as oe:
                    logger.warning(f"Failed to notify owner {oid} for gift recharge of {target_pin}: {oe}")

        # Notify Admin (ONLY for ordinary customer purchases, NEVER for admin's own purchase or admin test)
        if not is_admin_test and not db.is_admin(telegram_id):
            tag = "#شارژ_هدیه_اشتراک" if is_gift_order else "#تمدید_تجمعی_اشتراک"
            owners_line = (
                f"\n🎯 <b>مالک(ان) اشتراک:</b> {', '.join(f'<code>{oid}</code>' for oid in other_owners)}"
                if (is_gift_order and other_owners) else ""
            )
            admin_alert = (
                f"🔔 <b>{tag}</b>\n\n"
                f"👤 <b>پرداخت‌کننده:</b> <code>{telegram_id}</code>{owners_line}\n"
                f"📦 <b>پلن:</b> {plan_title} ({added_traffic_disp}, {days} روز)\n"
                f"💰 <b>مبلغ:</b> {order['amount_toman']:,} تومان\n"
                f"🔑 <b>کد اشتراک شارژ شده:</b> <code>{target_pin}</code>\n"
                f"📊 <b>مجموع حجم جدید:</b> {total_traffic_disp}\n"
                f"🧾 <b>شناسه پیگیری:</b> <code>{tracking_code}</code>"
            )
            await notify_admins(context, admin_alert, exclude_id=telegram_id)
        return True

    else:
        # Create user via Worker & remote panels with exact traffic_gb, days, and tier ('normal', 'vip', or 'unlimited')
        raw_tier = (plan.get("tier") or "normal").lower() if plan else "normal"
        plan_tier = raw_tier if raw_tier in ("vip", "unlimited") else "normal"
        if raw_tier == "unlimited" or traffic_gb == 0:
            tier_label = "♾️ نامحدود دو کاربره"
        elif plan_tier == "vip":
            tier_label = "👑 VIP"
        else:
            tier_label = "⚡ عادی"
        traffic_disp = "نامحدود (بدون محدودیت حجم)" if traffic_gb == 0 else f"{traffic_gb} گیگابایت"
        created_user = await worker.create_user(
            name="",
            days=days,
            traffic_gb=traffic_gb,
            max_devices=max_devices,
            telegram_id=telegram_id,
            subscription_tier=plan_tier,
            source="telegram",
            idempotency_key=f"tg_order_{uid}",
        )

        if not created_user or not created_user.get("pin"):
            await db.release_order_claim(uid)
            logger.error(f"Failed to auto-provision user on worker for order {uid}")
            return False

        pin = created_user["pin"]
        await db.mark_order_paid(uid, tracking_code, assigned_pin=pin)
        await db.link_pin_to_user(telegram_id, pin)

        # Notify buyer
        if is_admin_test:
            success_text = (
                "👑 <b>[تست مدیر] اشتراک آزمایشی شما بدون نیاز به پرداخت فعال شد!</b>\n\n"
                "🔑 <b>کد اختصاصی اشتراک شما:</b>\n\n"
                f"👉  <code>{pin}</code>  👈\n\n"
                "👆 <i>(برای کپی کردن، کافیست روی کد بالا ضربه بزنید)</i>\n\n"
                f"🚀 <a href=\"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={pin}\"><b>کلیک کنید تا اپلیکیشن آسان وی‌پی‌ان خودکار باز و فعال شود</b></a>\n\n"
                f"📊 <b>حجم ترافیک:</b> {traffic_disp} ({tier_label})\n"
                f"⏳ <b>مدت اعتبار:</b> {days} روز\n\n"
                "📱 <b>راهنمای اتصال سریع:</b>\n"
                "۱. دکمه «اتصال و فعال‌سازی مستقیم در برنامه» زیر را لمس نمایید تا برنامه خودکار باز شود.\n"
                f"۲. یا می‌توانید نرم‌افزار <b>آسان وی‌پی‌ان</b> را باز کرده و کد اختصاصی <code>{pin}</code> را وارد فرمایید.\n"
                "۳. دکمه اتصال را لمس کنید تا به بهترین سرور متصل شوید!\n\n"
                "🔒 <b>امنیت و قفل دستگاه:</b> اشتراک تستی برای ۲ دستگاه همزمان فعال بوده و بر روی دو دستگاه اول متصل‌شده قفل می‌گردد.\n\n"
                f"🧾 <b>شناسه سفارش تستی:</b> <code>{tracking_code}</code>"
            )
        else:
            success_text = (
                "🎉 <b>پرداخت شما با موفقیت تایید شد!</b>\n\n"
                "🔑 <b>کد اختصاصی اشتراک شما:</b>\n\n"
                f"👉  <code>{pin}</code>  👈\n\n"
                "👆 <i>(برای کپی کردن، کافیست روی کد بالا ضربه بزنید)</i>\n\n"
                f"🚀 <a href=\"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={pin}\"><b>کلیک کنید تا اپلیکیشن آسان وی‌پی‌ان خودکار باز و فعال شود</b></a>\n\n"
                f"📊 <b>حجم ترافیک:</b> {traffic_disp} ({tier_label})\n"
                f"⏳ <b>مدت اعتبار:</b> {days} روز\n\n"
                "📱 <b>راهنمای اتصال سریع:</b>\n"
                "۱. دکمه «اتصال و فعال‌سازی مستقیم در برنامه» زیر را لمس نمایید تا برنامه خودکار باز شود.\n"
                f"۲. یا می‌توانید نرم‌افزار <b>آسان وی‌پی‌ان</b> را باز کرده و کد اختصاصی <code>{pin}</code> را وارد فرمایید.\n"
                "۳. دکمه اتصال را لمس کنید تا به بهترین سرور متصل شوید!\n\n"
                "🔒 <b>امنیت و قفل دستگاه:</b> این اشتراک برای ۲ دستگاه (۲ گوشی همزمان) فعال بوده و بر روی دو دستگاه اول متصل‌شده قفل می‌گردد.\n\n"
                f"🧾 <b>کد رهگیری تراکنش هوش‌پی:</b> <code>{tracking_code}</code>\n"
                "🙏 از خرید و اعتماد شما سپاسگزاریم."
            )

        try:
            await context.bot.send_message(
                chat_id=telegram_id,
                text=success_text,
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([
                    [InlineKeyboardButton("🚀 اتصال و فعال‌سازی مستقیم در برنامه", url=f"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={pin}")],
                    [InlineKeyboardButton("🍎💻 دریافت اشتراک برای ایفون و ویندوز", url=f"https://asanvpn-worker.hi-deploy.workers.dev/ios?pin={pin}")],
                    [InlineKeyboardButton("🟣 دانلود اپلیکیشن اندروید", url=app_download_url)],
                    [InlineKeyboardButton("🟤 پشتیبانی تلگرام", url=f"https://t.me/{support_username.lstrip('@')}")],
                    [InlineKeyboardButton("🔄 شروع مجدد / منوی اصلی 🚀", callback_data="back_to_home")]
                ])
            )
            # Restore bottom reply keyboard
            await context.bot.send_message(
                chat_id=telegram_id,
                text="👇 منوی دسترسی سریع ربات آسان وی‌پی‌ان (همواره در پایین صفحه در دسترس شماست):",
                reply_markup=get_main_keyboard(telegram_id)
            )
        except Exception as e:
            logger.error(f"Failed to send success msg to {telegram_id}: {e}")

        # Notify Admin (ONLY for ordinary customer purchases, NEVER for admin's own purchase or admin test)
        if not is_admin_test and not db.is_admin(telegram_id):
            admin_alert = (
                "🔔 <b>#خرید_جدید</b>\n\n"
                f"👤 <b>کاربر:</b> <code>{telegram_id}</code>\n"
                f"📦 <b>پلن:</b> {plan_title} ({tier_label})\n"
                f"💰 <b>مبلغ:</b> {order['amount_toman']:,} تومان\n"
                f"🔑 <b>کد اختصاصی صادر شده:</b> <code>{pin}</code>\n"
                f"📊 <b>حجم اختصاص داده شده:</b> {traffic_disp}\n"
                f"🧾 <b>شناسه پیگیری:</b> <code>{tracking_code}</code>"
            )
            await notify_admins(context, admin_alert, exclude_id=telegram_id)
        return True

    return False

async def verify_order_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()

    uid = query.data.split(":")[1]
    order = await db.get_order_by_uid(uid)

    if not order:
        await query.answer("❌ سفارش یافت نشد.", show_alert=True)
        return

    if order.get("telegram_id") != query.from_user.id and not is_admin(query.from_user.id):
        await query.answer("⛔ این فاکتور متعلق به حساب کاربری شما نیست.", show_alert=True)
        return

    if order.get("status") == "paid":
        pin = order.get("assigned_pin")
        await query.edit_message_text(
            f"✅ این فاکتور قبلاً پرداخت و تایید شده است!\n\n🔑 کد اشتراک: <code>{pin}</code>",
            parse_mode=ParseMode.HTML
        )
        return

    verify_res = await hooshpay.verify_invoice(uid)
    paid = bool(verify_res.get("success", True) and verify_res.get("paid", False))
    paid_amount = int((verify_res.get("data") or {}).get("amount") or verify_res.get("amount") or order.get("amount_toman") or 0)
    expected_amount = int(order.get("amount_toman") or 0)
    if paid and expected_amount > 0 and paid_amount > 0 and paid_amount < expected_amount:
        logger.warning(f"Amount mismatch for order {uid}: paid={paid_amount} expected={expected_amount}")
        paid = False

    if paid:
        tracking_code = (
            verify_res.get("data", {}).get("tracking_code")
            or verify_res.get("tracking_code")
            or "HP-" + uid[-6:]
        )
        await query.edit_message_text("⏳ پرداخت تایید شد! در حال صدور کد اشتراک...")
        success = await fulfill_paid_order(context, order, tracking_code)
        if not success:
            await query.edit_message_text(
                "⚠️ پرداخت شما تایید شده است اما در ثبت نهایی سیستم وقفه‌ای رخ داد.\n"
                f"کد رهگیری: <code>{tracking_code}</code>\n"
                "لطفاً شناسه پرداخت را برای پشتیبانی ارسال فرمایید تا اشتراک شما دستی فعال گردد.",
                parse_mode=ParseMode.HTML
            )
    else:
        await query.answer(
            "⏳ پرداخت هنوز انجام نشده یا توسط درگاه تایید نشده است. پس از واریز، مجدداً دکمه را لمس کنید.",
            show_alert=True
        )

# ----------------- ADMIN DASHBOARD & SETTINGS -----------------

async def show_admin_dashboard(update: Update, context: ContextTypes.DEFAULT_TYPE):
    user_id = update.effective_user.id
    if not is_admin(user_id):
        return

    ADMIN_STATES.pop(user_id, None)
    USER_STATES.pop(user_id, None)

    stats = await db.get_stats()
    open_tickets_cnt = await db.count_open_support_tickets()
    text = (
        "⚙️ <b>پنل مدیریت هوشمند آسان وی‌پی‌ان (AsanVPN Admin)</b>\n\n"
        f"👥 <b>تعداد کاربران:</b> {stats['total_users']:,} نفر\n"
        f"📦 <b>کل سفارشات:</b> {stats['total_orders']:,} عدد\n"
        f"✅ <b>سفارشات موفق:</b> {stats['paid_orders']:,} عدد\n"
        f"💰 <b>مجموع فروش کل:</b> {stats['total_revenue']:,} تومان\n"
        f"📅 <b>درآمد امروز:</b> {stats['today_revenue']:,} تومان\n"
        f"⚡ <b>پلن‌های فعال:</b> {stats['active_plans']} عدد\n"
        f"🎫 <b>تیکت‌های منتظر پاسخ:</b> {open_tickets_cnt} عدد\n\n"
        "بخش مورد نظر را انتخاب فرمایید:"
    )

    keyboard = [
        [
            InlineKeyboardButton("📦 مدیریت پلن‌ها", callback_data="admin_plans"),
            InlineKeyboardButton("📊 گزارشات مالی کامل", callback_data="admin_stats_full")
        ],
        [
            InlineKeyboardButton("🌐 اولویت‌بندی و وضعیت پنل‌ها", callback_data="admin_panels_menu"),
            InlineKeyboardButton("🗑 حذف و ابطال اشتراک کاربر", callback_data="admin_remove_sub")
        ],
        [
            InlineKeyboardButton("👥 مدیریت مدیران ربات", callback_data="admin_manage_admins"),
            InlineKeyboardButton("📢 ارسال پیام همگانی", callback_data="admin_broadcast")
        ],
        [
            InlineKeyboardButton("💾 تنظیمات و مدیریت بکاپ", callback_data="admin_backup_menu"),
            InlineKeyboardButton("📝 تنظیمات متون", callback_data="admin_texts")
        ],
        [
            InlineKeyboardButton("🔔 تنظیمات اعلانات", callback_data="admin_notifications"),
            InlineKeyboardButton("🛍 مدیریت فروشگاه دیجیتال", callback_data="shop_admin", style="success")
        ],
        [
            InlineKeyboardButton(f"🎫 تیکت‌های پشتیبانی ({open_tickets_cnt})", callback_data="sup_adm_list:open"),
            InlineKeyboardButton("🔙 بازگشت به منوی کاربری", callback_data="admin_exit")
        ],
        [
            InlineKeyboardButton(
                "🎨 سبک منو: جدید (Inline) ⇄ قدیمی" if (await db.get_setting("ui_menu_style", "inline")) == "inline" else "🎨 سبک منو: قدیمی (ثابت) ⇄ جدید",
                callback_data="admin_toggle_ui_style",
                style="primary"
            )
        ]
    ]

    markup = InlineKeyboardMarkup(keyboard)
    if update.message:
        await update.message.reply_text(text, reply_markup=markup, parse_mode=ParseMode.HTML)
    elif update.callback_query:
        await update.callback_query.edit_message_text(text, reply_markup=markup, parse_mode=ParseMode.HTML)

# ----------------- ADMIN PANEL PRIORITY & HEALTH -----------------

_PANEL_PRIORITY_BADGES = {1: "🥇", 2: "🥈", 3: "🥉"}
_PERSIAN_DIGITS = str.maketrans("0123456789", "۰۱۲۳۴۵۶۷۸۹")


def _fa_num(val) -> str:
    return str(val).translate(_PERSIAN_DIGITS)


def _priority_badge(pos: int) -> str:
    return _PANEL_PRIORITY_BADGES.get(pos, f"#{_fa_num(pos)}")


def _panel_short_title(panel: dict) -> str:
    p_id = str(panel.get("id") or "").lower()
    p_type = str(panel.get("type") or "").lower()
    raw_name = str(panel.get("name") or "").strip()
    if "applemarket" in p_id:
        return "اپل‌مارکت"
    if "3xui" in p_type or "3x-ui" in raw_name.lower():
        return "پنل ۳X-UI"
    if "pasarguard" in p_type or "پاسارگاد" in raw_name:
        return "پاسارگاد"
    if "goguard" in p_type or "گوگارد" in raw_name:
        return "گوگارد"
    if "solidlayer" in p_type or "سولیدلیر" in raw_name:
        return "سولیدلیر"
    cleaned = re.sub(r"\s*\([^)]*\)", "", raw_name).strip()
    return (cleaned or raw_name or p_id or "پنل")[:18]


def _panel_type_label(p_type: str) -> str:
    t = str(p_type or "").lower()
    if t == "3xui":
        return "۳X-UI"
    if t == "pasarguard":
        return "PasarGuard"
    if t == "goguard":
        return "GoGuard Core"
    if t == "solidlayer":
        return "SolidLayer"
    return t.upper() if t else "نامشخص"


def _panel_host_label(url: str) -> str:
    raw = str(url or "").strip()
    if not raw:
        return "نامشخص"
    try:
        parsed = urlsplit(raw)
        if parsed.netloc:
            return parsed.netloc
    except Exception:
        pass
    return raw[:36]


def _panel_tiers_summary(panel: dict) -> str:
    normal_on = panel.get("normalEnabled", True) is not False
    vip_on = bool(panel.get("vipEnabled", False))
    unlim_on = bool(panel.get("unlimitedEnabled", False))
    if not (normal_on or vip_on or unlim_on):
        return "🔴 غیرفعال در همه اشتراک‌ها"
    parts = [
        f"{'🟢' if normal_on else '⚪'} عادی",
        f"{'🟢' if vip_on else '⚪'} VIP",
        f"{'🟢' if unlim_on else '⚪'} نامحدود",
    ]
    return "  •  ".join(parts)


def _sort_panels_deterministically(panels: list) -> list:
    indexed = list(enumerate(panels or []))
    indexed.sort(key=lambda pair: (int(pair[1].get("priority") or 99), pair[0]))
    return [pair[1] for pair in indexed]


async def _safe_send_or_edit(update: Update, text: str, markup: InlineKeyboardMarkup):
    query = update.callback_query
    if query:
        try:
            await query.edit_message_text(text, reply_markup=markup, parse_mode=ParseMode.HTML)
        except BadRequest as e:
            if "message is not modified" not in str(e).lower():
                raise
    else:
        await update.effective_message.reply_text(text, reply_markup=markup, parse_mode=ParseMode.HTML)


def _format_ping_badge(res: dict) -> str:
    if not res:
        return "❓ نامشخص"
    if res.get("ok"):
        lat = res.get("latency_ms")
        if lat is None:
            lat = res.get("latency")
        lat_txt = f"{_fa_num(lat)}ms" if lat is not None else "متصل"
        return f"🟢 آنلاین ({lat_txt})"
    return "🔴 خطای اتصال"


async def admin_panels_menu(
    update: Update,
    context: ContextTypes.DEFAULT_TYPE,
    ping_results: dict = None,
):
    user_id = update.effective_user.id
    if not is_admin(user_id):
        return

    query = update.callback_query
    if query:
        try:
            await query.answer()
        except Exception:
            pass

    panels = await worker.get_panels()
    if not panels:
        text = "❌ <b>ارتباط با سرور برقرار نشد یا هیچ پنلی تعریف نشده است.</b>"
        kb = InlineKeyboardMarkup([[InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")]])
        await _safe_send_or_edit(update, text, kb)
        return

    panels = _sort_panels_deterministically(panels)
    raw_prios = [int(p.get("priority") or 99) for p in panels]
    has_duplicate_prios = len(set(raw_prios)) < len(raw_prios)

    lines = [
        "🌐 <b>مدیریت و اولویت‌بندی پنل‌ها</b>\n",
        "<blockquote>💡 اپلیکیشن ابتدا سرورهای <b>اولویت ۱</b> را متصل می‌کند و در صورت اختلال به ترتیب سراغ اولویت‌های بعدی می‌رود.</blockquote>\n",
    ]
    if has_duplicate_prios:
        lines.append("⚠️ <i>توجه: برخی پنل‌ها اولویت یکسان دارند. برای چینش دقیق دکمه «✨ یکدست‌سازی» را بزنید.</i>\n")

    keyboard = []
    for idx, p in enumerate(panels, start=1):
        p_id = str(p.get("id") or "")
        short_title = html.escape(_panel_short_title(p))
        p_prio = int(p.get("priority") or idx)
        type_lbl = html.escape(_panel_type_label(p.get("type", "")))
        host_lbl = html.escape(_panel_host_label(p.get("url", "")))
        badge = _priority_badge(idx)
        prio_note = f" (ثبت‌شده: {_fa_num(p_prio)})" if p_prio != idx else ""
        sync_lbl = "🟢 فعال" if p.get("autoSync", True) else "⏸ متوقف"

        lines.append(
            f"━━━━━━━━━━━━━━━━\n"
            f"{badge} <b>جایگاه {_fa_num(idx)} — {short_title}</b>{prio_note}\n"
            f"▪️ هسته: <b>{type_lbl}</b>  |  سینک: {sync_lbl}\n"
            f"▪️ اشتراک: {_panel_tiers_summary(p)}\n"
            f"▪️ میزبان: <code>{host_lbl}</code>\n"
        )
        if ping_results and p_id in ping_results:
            lines.append(f"▪️ وضعیت پینگ: {_format_ping_badge(ping_results[p_id])}\n")

        keyboard.append([
            InlineKeyboardButton(
                f"{badge} جایگاه {_fa_num(idx)} | {short_title} ⚙️",
                callback_data=f"pnl_open:{p_id}",
            )
        ])

    lines.append("\n👇 <b>برای تغییر اولویت، تنظیم دسترسی یا تست، پنل را لمس کنید:</b>")

    if has_duplicate_prios:
        keyboard.append([
            InlineKeyboardButton("✨ یکدست‌سازی اولویت‌ها (۱ تا N)", callback_data="pnl_normalize")
        ])

    keyboard.append([
        InlineKeyboardButton("⚡ تست همه پنل‌ها", callback_data="pnl_test_all"),
        InlineKeyboardButton("🔄 بروزرسانی لیست", callback_data="admin_panels_menu"),
    ])
    keyboard.append([
        InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard"),
    ])

    await _safe_send_or_edit(update, "".join(lines), InlineKeyboardMarkup(keyboard))


async def admin_panel_detail(
    update: Update,
    context: ContextTypes.DEFAULT_TYPE,
    panel_id: str,
    status_banner: str = "",
):
    user_id = update.effective_user.id
    if not is_admin(user_id):
        return

    panels = _sort_panels_deterministically(await worker.get_panels())
    idx = next((i for i, p in enumerate(panels) if str(p.get("id")) == panel_id), None)
    if idx is None:
        if update.callback_query:
            await update.callback_query.answer("❌ پنل مورد نظر یافت نشد!", show_alert=True)
        await admin_panels_menu(update, context)
        return

    total = len(panels)
    target = panels[idx]
    pos = idx + 1
    p_prio = int(target.get("priority") or pos)
    short_title = html.escape(_panel_short_title(target))
    raw_name = html.escape(str(target.get("name") or short_title))
    type_lbl = html.escape(_panel_type_label(target.get("type", "")))
    host_lbl = html.escape(_panel_host_label(target.get("url", "")))
    normal_on = target.get("normalEnabled", True) is not False
    vip_on = bool(target.get("vipEnabled", False))
    unlim_on = bool(target.get("unlimitedEnabled", False))
    auto_sync = target.get("autoSync", True) is not False

    banner_block = f"<blockquote>{html.escape(status_banner)}</blockquote>\n\n" if status_banner else ""
    prio_warning = f" ⚠️ <i>(کد ثبت‌شده فعلی: {_fa_num(p_prio)})</i>" if p_prio != pos else ""

    text = (
        f"⚙️ <b>تنظیمات پنل: {short_title}</b>\n\n"
        f"{banner_block}"
        f"🔹 <b>نام کامل:</b> {raw_name}\n"
        f"🔹 <b>نوع هسته:</b> {type_lbl}\n"
        f"🔹 <b>رتبه اولویت:</b> {_priority_badge(pos)} جایگاه {_fa_num(pos)} از {_fa_num(total)}{prio_warning}\n"
        f"🔹 <b>میزبان:</b> <code>{host_lbl}</code>\n"
        f"🔹 <b>همگام‌سازی خودکار:</b> {'🟢 روشن' if auto_sync else '🔴 خاموش'}\n\n"
        f"📊 <b>اشتراک‌های مجاز روی این پنل:</b>\n"
        f"• اشتراک عادی: {'🟢 فعال' if normal_on else '🔴 غیرفعال'}\n"
        f"• اشتراک VIP: {'🟢 فعال' if vip_on else '🔴 غیرفعال'}\n"
        f"• اشتراک نامحدود: {'🟢 فعال' if unlim_on else '🔴 غیرفعال'}"
    )

    keyboard = []

    move_row = []
    if idx > 0:
        move_row.append(InlineKeyboardButton("⬆️ انتقال به بالاتر", callback_data=f"prio_up:{panel_id}"))
    if idx < total - 1:
        move_row.append(InlineKeyboardButton("⬇️ انتقال به پایین‌تر", callback_data=f"prio_down:{panel_id}"))
    if move_row:
        keyboard.append(move_row)

    pos_row = []
    for n in range(1, total + 1):
        b = _priority_badge(n)
        label = f"● {b} {_fa_num(n)}" if n == pos else f"{b} {_fa_num(n)}"
        pos_row.append(InlineKeyboardButton(label, callback_data=f"prio_set:{panel_id}:{n}"))
        if len(pos_row) == 3:
            keyboard.append(pos_row)
            pos_row = []
    if pos_row:
        keyboard.append(pos_row)

    keyboard.append([
        InlineKeyboardButton(f"{'✅' if normal_on else '❌'} عادی", callback_data=f"pnl_tog:{panel_id}:normal"),
        InlineKeyboardButton(f"{'✅' if vip_on else '❌'} VIP", callback_data=f"pnl_tog:{panel_id}:vip"),
        InlineKeyboardButton(f"{'✅' if unlim_on else '❌'} نامحدود", callback_data=f"pnl_tog:{panel_id}:unlim"),
    ])

    keyboard.append([
        InlineKeyboardButton("⚡ تست اتصال و پینگ", callback_data=f"test_pnl:{panel_id}"),
        InlineKeyboardButton(f"🔄 سینک: {'روشن' if auto_sync else 'خاموش'}", callback_data=f"pnl_tog:{panel_id}:sync"),
    ])

    keyboard.append([
        InlineKeyboardButton("🔙 لیست پنل‌ها", callback_data="admin_panels_menu"),
        InlineKeyboardButton("🏠 پنل مدیریت", callback_data="admin_dashboard"),
    ])

    await _safe_send_or_edit(update, text, InlineKeyboardMarkup(keyboard))


async def _persist_normalized_panels(panels: list, only_changed_from: dict = None) -> list:
    saved = []
    for pos, p in enumerate(panels, start=1):
        p_id = str(p.get("id") or "")
        old_prio = only_changed_from.get(p_id) if only_changed_from else None
        p["priority"] = pos
        if old_prio is None or old_prio != pos:
            saved.append(worker.save_panel(p))
    if saved:
        await asyncio.gather(*saved)
    return panels


async def admin_normalize_priorities(update: Update, context: ContextTypes.DEFAULT_TYPE):
    if not is_admin(update.effective_user.id):
        return
    query = update.callback_query
    panels = _sort_panels_deterministically(await worker.get_panels())
    old_prios = {str(p.get("id") or ""): p.get("priority") for p in panels}
    await _persist_normalized_panels(panels, only_changed_from=old_prios)
    if query:
        await query.answer("✅ اولویت همه پنل‌ها به ترتیب ۱ تا N مرتب و ذخیره شد.")
    await admin_panels_menu(update, context)


async def admin_set_panel_priority(
    update: Update,
    context: ContextTypes.DEFAULT_TYPE,
    panel_id: str,
    target_pos: int = None,
    direction: str = None,
    return_to_detail: bool = True,
):
    if not is_admin(update.effective_user.id):
        return

    query = update.callback_query
    panels = _sort_panels_deterministically(await worker.get_panels())
    old_prios = {str(p.get("id") or ""): p.get("priority") for p in panels}
    curr_idx = next((i for i, p in enumerate(panels) if str(p.get("id")) == panel_id), None)
    if curr_idx is None:
        if query:
            await query.answer("❌ پنل مورد نظر یافت نشد!", show_alert=True)
        return

    if direction == "up":
        dest_idx = max(0, curr_idx - 1)
    elif direction == "down":
        dest_idx = min(len(panels) - 1, curr_idx + 1)
    elif target_pos is not None:
        dest_idx = max(0, min(len(panels) - 1, int(target_pos) - 1))
    else:
        dest_idx = curr_idx

    moved = panels.pop(curr_idx)
    panels.insert(dest_idx, moved)
    await _persist_normalized_panels(panels, only_changed_from=old_prios)

    new_pos = dest_idx + 1
    short_title = _panel_short_title(moved)
    msg = f"✅ اولویت «{short_title}» روی جایگاه {_fa_num(new_pos)} تنظیم شد."
    if query:
        await query.answer(msg, show_alert=False)
    if return_to_detail:
        await admin_panel_detail(update, context, panel_id, status_banner=msg)
    else:
        await admin_panels_menu(update, context)


async def admin_change_panel_priority(update: Update, context: ContextTypes.DEFAULT_TYPE, panel_id: str, direction: str):
    await admin_set_panel_priority(update, context, panel_id, direction=direction, return_to_detail=True)


async def admin_toggle_panel_flag(update: Update, context: ContextTypes.DEFAULT_TYPE, panel_id: str, field: str):
    if not is_admin(update.effective_user.id):
        return

    query = update.callback_query
    panels = _sort_panels_deterministically(await worker.get_panels())
    target = next((p for p in panels if str(p.get("id")) == panel_id), None)
    if not target:
        if query:
            await query.answer("❌ پنل یافت نشد!", show_alert=True)
        return

    field_map = {
        "normal": ("normalEnabled", True, "اشتراک عادی"),
        "vip": ("vipEnabled", False, "اشتراک VIP"),
        "unlim": ("unlimitedEnabled", False, "اشتراک نامحدود"),
        "sync": ("autoSync", True, "همگام‌سازی خودکار"),
    }
    cfg = field_map.get(field)
    if not cfg:
        return

    key, default_val, label_fa = cfg
    curr_val = target.get(key, default_val)
    new_val = not bool(curr_val)
    target[key] = new_val
    await worker.save_panel(target)

    banner = f"{'✅ فعال‌سازی' if new_val else '⏸ غیرفعالسازی'} {label_fa} برای «{_panel_short_title(target)}» انجام شد."
    if query:
        await query.answer(banner, show_alert=False)
    await admin_panel_detail(update, context, panel_id, status_banner=banner)


async def admin_test_panel_handler(update: Update, context: ContextTypes.DEFAULT_TYPE, panel_id: str):
    if not is_admin(update.effective_user.id):
        return
    query = update.callback_query
    if query:
        await query.answer("⏳ در حال سنجش اتصال و پینگ پنل...", show_alert=False)

    panels = await worker.get_panels()
    target = next((p for p in panels if str(p.get("id")) == panel_id), None)
    if not target:
        if query:
            await query.answer("پنل یافت نشد!", show_alert=True)
        return

    res = await worker.test_panel(target)
    short_title = _panel_short_title(target)
    if res and res.get("ok"):
        lat = res.get("latency_ms")
        if lat is None:
            lat = res.get("latency", "نامشخص")
        detail_msg = res.get("message") or ""
        banner = f"✅ اتصال به «{short_title}» موفق بود! پینگ: {_fa_num(lat)}ms" + (f" ({detail_msg})" if detail_msg else "")
    else:
        err = (res or {}).get("error") or (res or {}).get("message") or "عدم برقراری ارتباط"
        banner = f"❌ خطای اتصال به «{short_title}»: {err}"

    await admin_panel_detail(update, context, panel_id, status_banner=banner)


async def admin_test_all_panels_handler(update: Update, context: ContextTypes.DEFAULT_TYPE):
    if not is_admin(update.effective_user.id):
        return
    query = update.callback_query
    if query:
        await query.answer("⏳ در حال تست همزمان همه پنل‌ها...", show_alert=False)

    panels = _sort_panels_deterministically(await worker.get_panels())
    if not panels:
        await admin_panels_menu(update, context)
        return

    results = await asyncio.gather(*(worker.test_panel(p) for p in panels), return_exceptions=True)
    ping_map = {}
    for p, r in zip(panels, results):
        p_id = str(p.get("id") or "")
        if isinstance(r, Exception):
            ping_map[p_id] = {"ok": False, "error": str(r)}
        else:
            ping_map[p_id] = r or {"ok": False, "error": "پاسخی دریافت نشد"}

    await admin_panels_menu(update, context, ping_results=ping_map)

# Admin: Remove / Revoke Subscription Flow
async def admin_remove_sub_menu(update: Update, context: ContextTypes.DEFAULT_TYPE):
    user_id = update.effective_user.id
    if not is_admin(user_id):
        return

    ADMIN_STATES[user_id] = {"action": "await_sub_to_remove"}

    text = (
        "🗑 <b>حذف و ابطال اشتراک کاربر (Revoke Subscription)</b>\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        "برای جستجو و لغو اشتراک، لطفاً یکی از موارد زیر را ارسال فرمایید:\n\n"
        "1️⃣ <b>کد ۸ رقمی اشتراک (PIN):</b> مانند <code>88605949</code>\n"
        "2️⃣ <b>شناسه عددی کاربر (Telegram ID):</b> مانند <code>93795023</code>\n"
        "3️⃣ <b>نام کاربری تلگرام:</b> مانند <code>@username</code>\n\n"
        "⚡️ <i>می‌توانید مستقیماً از دستور سریع زیر نیز استفاده فرمایید:</i>\n"
        "<code>/delpin 88605949</code>\n\n"
        "⛔️ <b>توجه مهم:</b> با حذف اشتراک، دسترسی کاربر بلافاصله در ورکر کلودفلر، سرورها و تمامی پنل‌های متصل مسدود شده و کد از دیتابیس پاک خواهد شد.\n\n"
        "جهت انصراف عبارت <code>/cancel</code> را بفرستید."
    )

    keyboard = InlineKeyboardMarkup([
        [InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")]
    ])

    if update.callback_query:
        await update.callback_query.edit_message_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)
    elif update.message:
        await update.message.reply_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)

async def show_admin_del_pin_card(update: Update, context: ContextTypes.DEFAULT_TYPE, pin: str, target_tid: int = None):
    clean_pin = str(pin).strip()
    is_query = hasattr(update, "callback_query") and update.callback_query is not None
    query = update.callback_query if is_query else None

    loading_text = f"⏳ در حال بررسی مشخصات اشتراک <code>{clean_pin}</code> از ورکر و پنل‌ها..."
    if query:
        msg = await query.edit_message_text(loading_text, parse_mode=ParseMode.HTML)
    else:
        msg = await update.message.reply_text(loading_text, parse_mode=ParseMode.HTML)

    try:
        user_record = await worker.get_user_by_pin(clean_pin)

        linked_tids = []
        if target_tid:
            linked_tids.append(target_tid)

        db_tids = await db.get_linked_telegram_ids_by_pin(clean_pin)
        for tid in db_tids:
            if tid not in linked_tids:
                linked_tids.append(tid)

        linked_tids_str = ", ".join([f"<code>{tid}</code>" for tid in linked_tids]) if linked_tids else "ثبت نشده"

        if not user_record:
            text = (
                f"⚠️ <b>اشتراک در ورکر کلودفلر یافت نشد!</b>\n\n"
                f"کد <code>{clean_pin}</code> در سرورهای ابری کلودفلر وجود ندارد یا قبلاً حذف شده است.\n"
                f"👤 شناسه‌های مرتبط در دیتابیس ربات: {linked_tids_str}\n\n"
                "آیا مایلید این کد از دیتابیس ربات و سوابق پاکسازی شود؟"
            )
            keyboard = InlineKeyboardMarkup([
                [InlineKeyboardButton("🗑 پاکسازی کامل از دیتابیس ربات", callback_data=f"admin_del_confirm:{clean_pin}")],
                [InlineKeyboardButton("🔙 انصراف و بازگشت", callback_data="admin_remove_sub")],
                [InlineKeyboardButton("⚙️ پنل مدیریت", callback_data="admin_dashboard")]
            ])
            await msg.edit_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)
            return

        name = user_record.get("name") or "کاربر آسان وی‌پی‌ان"
        now = int(time.time())
        expires_at = user_record.get("expires_at")
        if expires_at and expires_at > 0:
            days_left = max(0, (expires_at - now) // 86400)
            import datetime
            dt = datetime.datetime.fromtimestamp(expires_at, datetime.timezone.utc)
            exp_date_str = dt.strftime("%Y-%m-%d")
            exp_str = f"<b>{days_left} روز باقی‌مانده</b> ({exp_date_str})"
        else:
            exp_str = "<b>نامحدود / بدون انقضا</b>"

        traffic_total = user_record.get("traffic_total_bytes", 0)
        traffic_rem = user_record.get("traffic_remaining_bytes", -1)
        if traffic_rem == -1 or traffic_total == 0:
            traffic_str = "<b>نامحدود</b>"
        else:
            rem_gb = round(traffic_rem / (1024**3), 2)
            tot_gb = round(traffic_total / (1024**3), 2)
            used_gb = round(max(0, traffic_total - traffic_rem) / (1024**3), 2)
            traffic_str = f"<b>{used_gb} GB مصرفی</b> از {tot_gb} GB ({rem_gb} GB مانده)"

        devices = user_record.get("devices", [])
        raw_max_dev = user_record.get("max_devices", 2)
        max_dev = 2 if raw_max_dev is None else int(raw_max_dev)
        dev_str = (
            f"<b>نامحدود ({len(devices)} دستگاه فعال)</b>"
            if max_dev <= 0
            else f"<b>{len(devices)} از {max_dev} دستگاه فعال</b>"
        )

        panel_mappings = user_record.get("remote_panel_mappings", {})
        if isinstance(panel_mappings, dict) and panel_mappings:
            panels_str = f"متصل به {len(panel_mappings)} پنل سرور ({', '.join(panel_mappings.keys())})"
        else:
            panels_str = "بدون سرور متصل"

        active = user_record.get("active", True)
        status_icon = "🟢 فعال" if active else "🔴 غیرفعال / منقضی"
        tier_badge = _format_subscription_tier_badge(user_record.get("subscription_tier"), max_dev)

        text = (
            "⚠️ <b>بررسی و تأییدیه حذف اشتراک:</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            f"🔑 <b>کد اختصاصی اشتراک (PIN):</b> <code>{clean_pin}</code>\n"
            f"👤 <b>نام کاربر / برچسب:</b> {name}\n"
            f"🆔 <b>آیدی تلگرام مرتبط:</b> {linked_tids_str}\n"
            f"📦 <b>نوع اشتراک:</b> {tier_badge}\n"
            f"⚡️ <b>وضعیت اتصال:</b> {status_icon}\n"
            f"📊 <b>حجم ترافیک:</b> {traffic_str}\n"
            f"⏳ <b>اعتبار زمانی:</b> {exp_str}\n"
            f"📱 <b>دستگاه‌های همزمان:</b> {dev_str}\n"
            f"🌐 <b>پنل‌های شبکه:</b> {panels_str}\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            "⛔️ <b>هشدار مهم:</b> با تأیید، این اشتراک <b>بلافاصله و به طور دائمی</b> از ورکر کلودفلر، سرورها و پنل‌های بالادستی حذف شده، اتصال کاربر قطع و کد از دیتابیس ربات پاک خواهد شد!\n\n"
            "آیا از حذف کامل این اشتراک اطمینان دارید؟"
        )

        keyboard = InlineKeyboardMarkup([
            [InlineKeyboardButton("🗑 بله، اشتراک حذف و مسدود شود", callback_data=f"admin_del_confirm:{clean_pin}")],
            [InlineKeyboardButton("🔙 انصراف و بازگشت", callback_data="admin_remove_sub")],
            [InlineKeyboardButton("⚙️ پنل مدیریت", callback_data="admin_dashboard")]
        ])

        await msg.edit_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)
    except Exception as e:
        logger.exception(f"Error inspecting PIN {clean_pin}: {e}")
        err_text = f"❌ بروز خطا در بررسی اشتراک {clean_pin}:\n<code>{e}</code>"
        err_kb = InlineKeyboardMarkup([
            [InlineKeyboardButton("🔄 تلاش مجدد", callback_data=f"admin_del_pin_view:{clean_pin}")],
            [InlineKeyboardButton("⚙️ پنل مدیریت", callback_data="admin_dashboard")]
        ])
        await msg.edit_text(err_text, reply_markup=err_kb, parse_mode=ParseMode.HTML)

async def process_admin_sub_lookup(update: Update, context: ContextTypes.DEFAULT_TYPE, query_str: str):
    user_id = update.effective_user.id
    raw = query_str.strip()

    if raw.lower() in ("/cancel", "cancel", "لغو"):
        ADMIN_STATES.pop(user_id, None)
        await update.message.reply_text("عملیات حذف اشتراک لغو شد.", reply_markup=get_main_keyboard(user_id))
        return

    # Check username
    if raw.startswith("@") or (not raw.isdigit() and len(raw) >= 3 and not re.fullmatch(r'\d{8}|\d{10}', raw)):
        uname = raw.lstrip("@")
        u_info = await db.get_user_by_username(uname)
        if u_info:
            target_tid = u_info["telegram_id"]
            raw = str(target_tid)
        else:
            await update.message.reply_text(
                f"❌ کاربری با نام کاربری <code>@{uname}</code> در سیستم یافت نشد.\nلطفاً کد ۱۰ رقمی (یا ۸ رقمی) PIN یا آیدی عددی تلگرام را وارد کنید:",
                parse_mode=ParseMode.HTML
            )
            return

    # Check 10-digit or 8-digit PIN
    if re.fullmatch(r'\d{8}|\d{10}', raw):
        ADMIN_STATES.pop(user_id, None)
        await show_admin_del_pin_card(update, context, pin=raw)
        return

    # Check numeric Telegram ID
    if raw.isdigit():
        target_tid = int(raw)
        pins = await db.get_user_all_pins(target_tid)
        cf_users = await worker.find_users_by_telegram_id(target_tid)
        for u in cf_users:
            p = str(u.get("pin", "")).strip()
            if p and p not in pins:
                pins.append(p)

        if not pins:
            keyboard = InlineKeyboardMarkup([
                [InlineKeyboardButton("🔄 جستجوی مجدد", callback_data="admin_remove_sub")],
                [InlineKeyboardButton("⚙️ پنل مدیریت", callback_data="admin_dashboard")]
            ])
            await update.message.reply_text(
                f"❌ هیچ اشتراک فعالی برای شناسه تلگرام <code>{target_tid}</code> یافت نشد.\n\n"
                "می‌توانید با وارد کردن مستقیم کد ۸ رقمی (PIN) آن را پیدا کنید.",
                reply_markup=keyboard,
                parse_mode=ParseMode.HTML
            )
            return

        ADMIN_STATES.pop(user_id, None)
        if len(pins) == 1:
            await show_admin_del_pin_card(update, context, pin=pins[0], target_tid=target_tid)
            return

        text = (
            f"📋 <b>اشتراک‌های یافت‌شده برای کاربر <code>{target_tid}</code>:</b>\n\n"
            f"تعداد {len(pins)} اشتراک برای این کاربر پیدا شد. لطفاً اشتراکی که می‌خواهید حذف کنید را انتخاب نمایید:"
        )
        buttons = []
        for p in pins:
            buttons.append([InlineKeyboardButton(f"🗑 حذف کد {p}", callback_data=f"admin_del_pin_view:{p}")])
        buttons.append([InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")])

        await update.message.reply_text(text, reply_markup=InlineKeyboardMarkup(buttons), parse_mode=ParseMode.HTML)
        return

    await update.message.reply_text(
        "⚠️ لطفاً یک <b>کد ۸ رقمی (PIN)</b> یا <b>آیدی عددی تلگرام</b> معتبر وارد کنید:\n(برای انصراف <code>/cancel</code>)",
        parse_mode=ParseMode.HTML
    )

async def admin_delpin_command(update: Update, context: ContextTypes.DEFAULT_TYPE):
    user_id = update.effective_user.id
    if not is_admin(user_id):
        return

    if context.args and len(context.args) > 0:
        query_str = context.args[0].strip()
        await process_admin_sub_lookup(update, context, query_str)
    else:
        await admin_remove_sub_menu(update, context)

# ----------------- ADMINS MANAGEMENT (DYNAMIC ADD / REMOVE) -----------------

async def admin_manage_admins(update: Update, context: ContextTypes.DEFAULT_TYPE):
    user_id = update.effective_user.id
    if not is_admin(user_id):
        return

    ADMIN_STATES.pop(user_id, None)
    admins = await db.get_all_admins()

    text = (
        "👥 <b>مدیریت مدیران ربات آسان وی‌پی‌ان (Admins Management)</b>\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        "در این بخش می‌توانید لیست مدیران دارای دسترسی به پنل مدیریت را مشاهده، مدیر جدید اضافه کرده و یا دسترسی مدیران را لغو نمایید.\n\n"
        f"👑 <b>لیست مدیران فعال ({len(admins)} نفر):</b>\n\n"
    )

    for idx, a in enumerate(admins, 1):
        tid = a["telegram_id"]
        fname = a.get("first_name") or "مدیر"
        uname = f"@{a['username']}" if a.get("username") else "بدون یوزرنیم"
        if a.get("is_owner") or tid == 93795023:
            role_badge = "👑 <b>مالک اصلی (Super Admin)</b>"
        else:
            role_badge = "🛡️ <b>مدیر سیستم (Admin)</b>"
        text += f"{idx}. <b>{fname}</b> ({uname} | <code>{tid}</code>)\n   🏷 سمت: {role_badge}\n\n"

    text += (
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n"
        "💡 <i>نکته امنیتی: مالک اصلی ربات غیرقابل حذف بوده و همواره دسترسی کامل دارد.</i>"
    )

    keyboard = [
        [
            InlineKeyboardButton("➕ افزودن مدیر جدید", callback_data="admin_add_admin_prompt"),
            InlineKeyboardButton("➖ حذف مدیر", callback_data="admin_remove_admin_list")
        ],
        [
            InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")
        ]
    ]

    markup = InlineKeyboardMarkup(keyboard)
    if update.callback_query:
        await update.callback_query.edit_message_text(text, reply_markup=markup, parse_mode=ParseMode.HTML)
    elif update.message:
        await update.message.reply_text(text, reply_markup=markup, parse_mode=ParseMode.HTML)


async def admin_add_admin_prompt(update: Update, context: ContextTypes.DEFAULT_TYPE):
    user_id = update.effective_user.id
    if not is_admin(user_id):
        return

    ADMIN_STATES[user_id] = {"action": "await_new_admin"}
    text = (
        "➕ <b>افزودن مدیر جدید به ربات:</b>\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        "جهت اعطای دسترسی مدیریت، یکی از روش‌های زیر را انجام دهید:\n\n"
        "1️⃣ <b>ارسال شناسه عددی تلگرام (Telegram ID):</b>\n"
        "مثال: <code>7293867371</code>\n\n"
        "2️⃣ <b>ارسال آیدی یا نام کاربری تلگرام:</b>\n"
        "مثال: <code>@username</code>\n\n"
        "3️⃣ <b>فوروارد پیام از کاربر:</b>\n"
        "یک پیام از کاربر مورد نظر را به این چت فوروارد (Forward) کنید.\n\n"
        "❌ جهت انصراف، دستور <code>/cancel</code> را ارسال فرمایید."
    )
    keyboard = InlineKeyboardMarkup([
        [InlineKeyboardButton("🔙 انصراف و بازگشت", callback_data="admin_manage_admins")]
    ])
    if update.callback_query:
        await update.callback_query.edit_message_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)
    elif update.message:
        await update.message.reply_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)


async def admin_remove_admin_list(update: Update, context: ContextTypes.DEFAULT_TYPE):
    user_id = update.effective_user.id
    if not is_admin(user_id):
        return

    ADMIN_STATES.pop(user_id, None)
    admins = await db.get_all_admins()
    removable = [a for a in admins if not a.get("is_owner") and a["telegram_id"] != 93795023]

    if not removable:
        text = (
            "ℹ️ <b>حذف مدیر:</b>\n\n"
            "در حال حاضر هیچ مدیر فرعی دیگری جهت حذف وجود ندارد.\n"
            "<i>(مالک اصلی ربات تحت هیچ شرایطی قابل حذف نیست.)</i>"
        )
        kb = InlineKeyboardMarkup([
            [InlineKeyboardButton("🔙 بازگشت به مدیریت مدیران", callback_data="admin_manage_admins")]
        ])
        if update.callback_query:
            await update.callback_query.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        elif update.message:
            await update.message.reply_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        return

    text = (
        "➖ <b>حذف دسترسی مدیر:</b>\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        "لطفاً مدیری را که مایل به لغو دسترسی ایشان هستید انتخاب نمایید:"
    )
    keyboard = []
    for a in removable:
        tid = a["telegram_id"]
        fname = a.get("first_name") or "مدیر"
        uname = f"@{a['username']}" if a.get("username") else str(tid)
        btn_text = f"❌ حذف: {fname} ({uname})"
        keyboard.append([InlineKeyboardButton(btn_text, callback_data=f"admin_del_admin_ask:{tid}")])

    keyboard.append([InlineKeyboardButton("🔙 انصراف و بازگشت", callback_data="admin_manage_admins")])

    markup = InlineKeyboardMarkup(keyboard)
    if update.callback_query:
        await update.callback_query.edit_message_text(text, reply_markup=markup, parse_mode=ParseMode.HTML)
    elif update.message:
        await update.message.reply_text(text, reply_markup=markup, parse_mode=ParseMode.HTML)


async def admin_del_admin_ask(update: Update, context: ContextTypes.DEFAULT_TYPE, target_id: int):
    query = update.callback_query
    await query.answer()

    if target_id == 93795023:
        await query.answer("مالک اصلی ربات غیرقابل حذف است!", show_alert=True)
        return

    admins = await db.get_all_admins()
    target_info = next((a for a in admins if a["telegram_id"] == target_id), None)
    target_name = target_info.get("first_name", "مدیر") if target_info else str(target_id)
    target_user = f"@{target_info['username']}" if target_info and target_info.get("username") else str(target_id)

    text = (
        f"⚠️ <b>تأییدیه لغو دسترسی مدیریت: {target_name} ({target_user})</b>\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        f"آیا از لغو دسترسی مدیریت کاربر <code>{target_id}</code> اطمینان دارید؟\n\n"
        "🚫 <b>پیامدها:</b>\n"
        "• دکمه «⚙️ پنل مدیریت هوشمند ربات» فوراً از منوی ایشان حذف می‌شود.\n"
        "• کلیه دستورات و دسترسی‌های مدیریتی برای ایشان مسدود می‌گردد.\n"
        "• منوی کاربری ایشان به حالت کاربر عادی بازنشانی می‌شود."
    )

    keyboard = InlineKeyboardMarkup([
        [InlineKeyboardButton("🗑️ بله، دسترسی مدیریت حذف شود", callback_data=f"admin_del_admin_confirm:{target_id}")],
        [InlineKeyboardButton("❌ انصراف", callback_data="admin_manage_admins")]
    ])

    await query.edit_message_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)


async def admin_del_admin_confirm(update: Update, context: ContextTypes.DEFAULT_TYPE, target_id: int):
    query = update.callback_query
    user_id = query.from_user.id
    await query.answer()

    if target_id == 93795023:
        await query.answer("مالک اصلی ربات تحت هیچ شرایطی قابل حذف نیست!", show_alert=True)
        return

    admins = await db.get_all_admins()
    target_info = next((a for a in admins if a["telegram_id"] == target_id), None)
    target_name = target_info.get("first_name", "کاربر") if target_info else str(target_id)

    # 1. Remove from database and cache
    await db.remove_admin(target_id)

    # 2. Reset bot commands for the demoted user
    try:
        await context.bot.delete_my_commands(scope=BotCommandScopeChat(chat_id=target_id))
    except Exception as e:
        logger.warning(f"Failed to reset commands for {target_id}: {e}")

    # 3. Push plain user keyboard to the demoted user to remove the admin button immediately
    try:
        await context.bot.send_message(
            chat_id=target_id,
            text="ℹ️ دسترسی مدیریت شما در ربات آسان وی‌پی‌ان غیرفعال گردید.",
            reply_markup=get_main_keyboard(target_id)
        )
    except Exception as e:
        logger.info(f"Could not reach user {target_id} to refresh keyboard: {e}")

    # 4. Notify all remaining admins
    actor_name = query.from_user.first_name or str(user_id)
    alert_msg = (
        "🔔 <b>#لغو_دسترسی_مدیر</b>\n\n"
        f"👤 <b>اقدام‌کننده:</b> {actor_name} (<code>{user_id}</code>)\n"
        f"➖ <b>مدیر برکنارشده:</b> {target_name} (<code>{target_id}</code>)"
    )
    await notify_admins(context, alert_msg)

    # 5. Success screen for executor
    success_text = (
        f"✅ <b>دسترسی مدیریت کاربر {target_name} (<code>{target_id}</code>) با موفقیت لغو شد.</b>\n\n"
        "دکمه پنل مدیریت از حساب ایشان برداشته شد و منوی عادی فعال گردید."
    )
    kb = InlineKeyboardMarkup([
        [InlineKeyboardButton("👥 بازگشت به لیست مدیران", callback_data="admin_manage_admins")],
        [InlineKeyboardButton("⚙️ پنل مدیریت", callback_data="admin_dashboard")]
    ])
    await query.edit_message_text(success_text, reply_markup=kb, parse_mode=ParseMode.HTML)

# Admin: Plans & Tier Pricing Management
async def admin_plans_menu(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    if query:
        await query.answer()

    plans = await db.get_plans(active_only=False)
    normal_rate = int(await db.get_setting("normal_price_per_gb", "5000") or 5000)
    vip_rate = int(await db.get_setting("vip_price_per_gb", "7000") or 7000)

    text = (
        "📦 <b>مدیریت پلن‌ها و تعرفه فروش (عادی / VIP)</b>\n\n"
        f"⚡ <b>تعرفه فعلی اشتراک عادی:</b> {normal_rate:,} تومان / گیگ\n"
        f"👑 <b>تعرفه فعلی اشتراک VIP:</b> {vip_rate:,} تومان / گیگ\n\n"
        "💡 می‌توانید قیمت هر گیگابایت برای هر دسته را تنظیم کنید (قیمت تمام پلن‌های آن دسته خودکار آپدیت می‌شود) یا هر پلن را تکی ویرایش نمایید:"
    )

    keyboard = [
        [
            InlineKeyboardButton(f"💵 قیمت گیگ عادی ({normal_rate:,} ت)", callback_data="admin_set_gb_price:normal"),
            InlineKeyboardButton(f"👑 قیمت گیگ VIP ({vip_rate:,} ت)", callback_data="admin_set_gb_price:vip")
        ]
    ]
    for p in plans:
        status_icon = "🟢" if p["is_active"] == 1 else "🔴"
        p_tier = (p.get("tier") or "normal").lower()
        if p_tier == "vip":
            tier_icon = "👑 VIP"
        elif p_tier == "unlimited":
            tier_icon = "♾️ نامحدود"
        else:
            tier_icon = "⚡ عادی"
        traffic_str = "نامحدود" if p["traffic_gb"] == 0 else f"{p['traffic_gb']}GB"
        btn_text = f"{status_icon} {tier_icon} | {p['title']} ({traffic_str}) — {p['price_toman']:,} ت"
        keyboard.append([InlineKeyboardButton(btn_text, callback_data=f"admin_plan_view:{p['id']}")])

    keyboard.append([InlineKeyboardButton("➕ ایجاد پلن جدید (عادی / VIP)", callback_data="admin_plan_create")])
    keyboard.append([InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")])

    if query:
        await query.edit_message_text(text, reply_markup=InlineKeyboardMarkup(keyboard), parse_mode=ParseMode.HTML)
    else:
        await update.effective_message.reply_text(text, reply_markup=InlineKeyboardMarkup(keyboard), parse_mode=ParseMode.HTML)

async def admin_plan_view(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()

    plan_id = query.data.split(":")[1]
    plan = await db.get_plan_by_id(plan_id)
    if not plan:
        await query.answer("پلن یافت نشد.", show_alert=True)
        return

    status_str = "🟢 فعال (قابل خرید توسط کاربران)" if plan["is_active"] == 1 else "🔴 غیرفعال (پنهان از فروشگاه)"
    p_tier = (plan.get("tier") or "normal").lower()
    if p_tier == "vip":
        tier_str = "👑 VIP (پنل‌های اختصاصی باکیفیت)"
    elif p_tier == "unlimited":
        tier_str = "♾️ نامحدود دو کاربره"
    else:
        tier_str = "⚡ عادی (هوشمند آبشاری)"
    traffic_str = "نامحدود" if plan["traffic_gb"] == 0 else f"{plan['traffic_gb']} گیگابایت"
    text = (
        f"📦 <b>جزئیات پلن:</b> {plan['title']}\n\n"
        f"🏷️ <b>دسته:</b> {tier_str}\n"
        f"🔑 <b>شناسه یکتا:</b> <code>{plan['id']}</code>\n"
        f"📊 <b>حجم ترافیک:</b> {traffic_str}\n"
        f"⏳ <b>مدت اعتبار:</b> {plan['days']} روز\n"
        f"📱 <b>تعداد دستگاه مجاز:</b> {plan['max_devices']} گوشی (۲ کاربر / دستگاه همزمان)\n"
        f"💰 <b>قیمت:</b> {plan['price_toman']:,} تومان\n"
        f"⚡ <b>وضعیت:</b> {status_str}\n"
    )

    toggle_btn_text = "🔴 غیرفعال‌سازی" if plan["is_active"] == 1 else "🟢 فعال‌سازی"
    keyboard = [
        [
            InlineKeyboardButton("💰 تغییر قیمت", callback_data=f"admin_plan_edit_price:{plan_id}"),
            InlineKeyboardButton(toggle_btn_text, callback_data=f"admin_plan_toggle:{plan_id}")
        ],
        [
            InlineKeyboardButton("🗑️ حذف پلن", callback_data=f"admin_plan_del_ask:{plan_id}"),
            InlineKeyboardButton("🔙 بازگشت به لیست", callback_data="admin_plans")
        ]
    ]

    await query.edit_message_text(text, reply_markup=InlineKeyboardMarkup(keyboard), parse_mode=ParseMode.HTML)

# Admin: Text Settings
async def admin_texts_menu(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()

    welcome = await db.get_setting("welcome_message")
    supp = await db.get_setting("support_username", "@Asanvpnsupport_bot")
    app_url = await db.get_setting("app_download_url", "https://github.com/armanpier/AsanVPN/releases")

    text = (
        "📝 <b>تنظیمات پیام‌ها و متون ربات:</b>\n\n"
        f"📞 <b>آیدی پشتیبانی:</b> {supp}\n"
        f"📲 <b>لینک دانلود اپلیکیشن:</b>\n{app_url}\n\n"
        f"👋 <b>متن خوش‌آمدگویی فعلی:</b>\n<i>{welcome[:150]}...</i>\n\n"
        "گزینه مورد نظر برای ویرایش را انتخاب فرمایید:"
    )

    keyboard = [
        [InlineKeyboardButton("✏️ ویرایش متن خوش‌آمدگویی", callback_data="admin_edit_welcome")],
        [InlineKeyboardButton("✏️ ویرایش آیدی پشتیبانی", callback_data="admin_edit_support")],
        [InlineKeyboardButton("✏️ ویرایش لینک دانلود برنامه", callback_data="admin_edit_applink")],
        [InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")]
    ]

    await query.edit_message_text(text, reply_markup=InlineKeyboardMarkup(keyboard), parse_mode=ParseMode.HTML)

# Admin: Notifications & Switches
async def admin_notifications_menu(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()

    ns = await db.get_setting("notify_admin_on_sale", "1")
    nr = await db.get_setting("notify_admin_on_renew", "1")
    mm = await db.get_setting("maintenance_mode", "0")
    abp = await db.get_setting("admin_bypass_payment", "1")

    icon_ns = "✅ روشن" if ns == "1" else "❌ خاموش"
    icon_nr = "✅ روشن" if nr == "1" else "❌ خاموش"
    icon_mm = "🔴 فعال (خرید بسته)" if mm == "1" else "🟢 غیرفعال (عادی)"
    icon_abp = "👑 فعال (خرید فوری بدون درگاه)" if abp == "1" else "💳 غیرفعال (نیاز به پرداخت)"

    text = (
        "🔔 <b>تنظیمات اعلانات و حالت‌های ربات:</b>\n\n"
        "با لمس هر گزینه، وضعیت آن فوراً تغییر خواهد کرد:"
    )

    keyboard = [
        [InlineKeyboardButton(f"تست خرید ادمین بدون پرداخت: {icon_abp}", callback_data="toggle_admin_bypass")],
        [InlineKeyboardButton(f"اعلان خرید جدید به ادمین: {icon_ns}", callback_data="toggle_notif_sale")],
        [InlineKeyboardButton(f"اعلان تمدید به ادمین: {icon_nr}", callback_data="toggle_notif_renew")],
        [InlineKeyboardButton(f"حالت تعمیرات: {icon_mm}", callback_data="toggle_maint_mode")],
        [InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")]
    ]

    await query.edit_message_text(text, reply_markup=InlineKeyboardMarkup(keyboard), parse_mode=ParseMode.HTML)

# Admin: Backup Settings & Management
async def admin_backup_menu(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    if query:
        await query.answer()

    channel_id = await db.get_setting("backup_channel_id", "-1004389472709")
    auto_backup = await db.get_setting("auto_backup_enabled", "1")
    interval_hours = await db.get_setting("auto_backup_interval_hours", "24")
    last_backup_ts = int(await db.get_setting("last_backup_time", "0"))

    if last_backup_ts > 0:
        import datetime
        dt = datetime.datetime.fromtimestamp(last_backup_ts, datetime.timezone.utc)
        last_str = dt.strftime("%Y-%m-%d %H:%M:%S UTC")
    else:
        last_str = "ثبت نشده (یا به‌تازگی راه‌اندازی شده)"

    auto_status_icon = "🟢 فعال" if auto_backup == "1" else "🔴 غیرفعال"

    text = (
        "💾 <b>مدیریت و تنظیمات نسخه پشتیبان (Backup Settings)</b>\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        f"📢 <b>کانال تلگرام مقصد بکاپ:</b>\n"
        f"👉 <code>{channel_id}</code>\n\n"
        f"🔄 <b>وضعیت بکاپ‌گیری خودکار:</b> {auto_status_icon}\n"
        f"⏱️ <b>دوره زمانی بکاپ خودکار:</b> هر <b>{interval_hours}</b> ساعت یک‌بار\n"
        f"📅 <b>آخرین ارسال موفق:</b> {last_str}\n\n"
        "📦 <b>محتوای بسته پشتیبان:</b>\n"
        "• فایل دیتابیس کامل ربات (SQLite)\n"
        "• فایل JSON کامل کاربران و پنل‌های کلودفلر (Cloudflare Worker)\n\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n"
        "برای تغییر هر یک از موارد یا ارسال فوری، از دکمه‌های زیر استفاده نمایید:"
    )

    keyboard = [
        [
            InlineKeyboardButton(f"🔄 بکاپ خودکار: {auto_status_icon}", callback_data="toggle_auto_backup"),
            InlineKeyboardButton(f"⏱️ دوره: هر {interval_hours} ساعت", callback_data="admin_backup_interval_menu")
        ],
        [
            InlineKeyboardButton("✏️ تغییر کانال مقصد بکاپ", callback_data="admin_edit_backup_channel")
        ],
        [
            InlineKeyboardButton("🚀 ارسال فوری بکاپ به کانال", callback_data="admin_instant_backup_now"),
            InlineKeyboardButton("📥 دریافت فایل‌ها در همین چت", callback_data="admin_send_backup_direct")
        ],
        [
            InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")
        ]
    ]

    markup = InlineKeyboardMarkup(keyboard)
    if query:
        await query.edit_message_text(text, reply_markup=markup, parse_mode=ParseMode.HTML)
    elif update.message:
        await update.message.reply_text(text, reply_markup=markup, parse_mode=ParseMode.HTML)

async def admin_backup_interval_menu(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    if query:
        await query.answer()

    current_interval = await db.get_setting("auto_backup_interval_hours", "24")
    text = (
        "⏱️ <b>تنظیم بازه زمانی بکاپ‌گیری خودکار:</b>\n\n"
        f"دوره فعلی: <b>هر {current_interval} ساعت یک‌بار</b>\n\n"
        "لطفاً بازه زمانی مورد نظر خود را انتخاب نمایید:"
    )
    keyboard = [
        [
            InlineKeyboardButton("⏱️ هر ۶ ساعت (۴ بار در روز)", callback_data="set_backup_interval:6"),
            InlineKeyboardButton("⏱️ هر ۱۲ ساعت (۲ بار در روز)", callback_data="set_backup_interval:12")
        ],
        [
            InlineKeyboardButton("⏱️ هر ۲۴ ساعت (روزانه)", callback_data="set_backup_interval:24"),
            InlineKeyboardButton("⏱️ هر ۴۸ ساعت (یک روز درمیان)", callback_data="set_backup_interval:48")
        ],
        [
            InlineKeyboardButton("🔙 بازگشت به تنظیمات بکاپ", callback_data="admin_backup_menu")
        ]
    ]
    await query.edit_message_text(text, reply_markup=InlineKeyboardMarkup(keyboard), parse_mode=ParseMode.HTML)

# ----------------- ADMIN CALLBACK ROUTER -----------------

async def admin_callback_router(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    user_id = query.from_user.id
    data = query.data

    if not is_admin(user_id):
        await query.answer("دسترسی غیرمجاز است.", show_alert=True)
        return

    if data == "admin_dashboard":
        await show_admin_dashboard(update, context)
        return

    if data == "admin_toggle_ui_style":
        cur_style = await db.get_setting("ui_menu_style", "inline")
        new_style = "classic" if cur_style == "inline" else "inline"
        await db.set_setting("ui_menu_style", new_style)
        lbl = "جدید (Inline — شبیه ProdSeller)" if new_style == "inline" else "قدیمی (دکمه‌های ثابت پایین صفحه)"
        await query.answer(f"سبک منو تغییر کرد به: {lbl}", show_alert=True)
        await show_admin_dashboard(update, context)
        # Immediately refresh admin's keyboard so they feel the switch right away!
        if new_style == "classic":
            await context.bot.send_message(
                chat_id=user_id,
                text="✅ سبک قدیمی (دکمه‌های ثابت پایین صفحه) دوباره فعال شد.",
                reply_markup=get_main_keyboard(user_id),
            )
        else:
            try:
                rm = await context.bot.send_message(chat_id=user_id, text="✨", reply_markup=ReplyKeyboardRemove())
                await rm.delete()
            except Exception:
                pass
            await send_inline_main_menu(update, context, edit=False)
        return

    if data == "admin_panels_menu":
        await admin_panels_menu(update, context)
        return

    if data == "pnl_normalize":
        await admin_normalize_priorities(update, context)
        return

    if data == "pnl_test_all":
        await admin_test_all_panels_handler(update, context)
        return

    if data.startswith("pnl_open:"):
        panel_id = data.split(":", 1)[1]
        if query:
            try:
                await query.answer()
            except Exception:
                pass
        await admin_panel_detail(update, context, panel_id)
        return

    if data.startswith("prio_up:"):
        panel_id = data.split(":", 1)[1]
        await admin_change_panel_priority(update, context, panel_id, "up")
        return

    if data.startswith("prio_down:"):
        panel_id = data.split(":", 1)[1]
        await admin_change_panel_priority(update, context, panel_id, "down")
        return

    if data.startswith("prio_set:"):
        parts = data.split(":")
        if len(parts) >= 3 and parts[2].isdigit():
            await admin_set_panel_priority(update, context, parts[1], target_pos=int(parts[2]), return_to_detail=True)
        return

    if data.startswith("pnl_tog:"):
        parts = data.split(":")
        if len(parts) >= 3:
            await admin_toggle_panel_flag(update, context, parts[1], parts[2])
        return

    if data.startswith("test_pnl:"):
        panel_id = data.split(":", 1)[1]
        await admin_test_panel_handler(update, context, panel_id)
        return

    # Admins Management callbacks
    if data == "admin_manage_admins":
        await admin_manage_admins(update, context)
        return

    if data == "admin_add_admin_prompt":
        await admin_add_admin_prompt(update, context)
        return

    if data == "admin_remove_admin_list":
        await admin_remove_admin_list(update, context)
        return

    if data.startswith("admin_del_admin_ask:"):
        target_id = int(data.split(":")[1])
        await admin_del_admin_ask(update, context, target_id)
        return

    if data.startswith("admin_del_admin_confirm:"):
        target_id = int(data.split(":")[1])
        await admin_del_admin_confirm(update, context, target_id)
        return

    if data == "admin_remove_sub":
        await admin_remove_sub_menu(update, context)
        return

    if data.startswith("admin_del_pin_view:"):
        pin = data.split(":")[1]
        await show_admin_del_pin_card(update, context, pin)
        return

    if data.startswith("admin_del_confirm:"):
        pin = data.split(":")[1]
        ADMIN_STATES.pop(user_id, None)
        await query.edit_message_text(
            f"⏳ در حال ابطال و حذف اشتراک <code>{pin}</code> از ورکر کلودفلر، سرورها و دیتابیس...",
            parse_mode=ParseMode.HTML
        )

        worker_res = await worker.delete_user(pin)
        worker_ok = bool(worker_res and worker_res.get("status") in ("deleted", "success"))
        if not worker_ok:
            logger.warning(f"Remote delete failed or unconfirmed for PIN {pin}: {worker_res}")
            await query.edit_message_text(
                f"⚠️ <b>حذف از سرور مرکزی تایید نشد!</b>\nکد: <code>{pin}</code>\n"
                "دیتابیس محلی دست‌نخورده باقی ماند تا با سرور مغایرت پیدا نکند. لطفاً چند لحظه بعد دوباره تلاش کنید.",
                parse_mode=ParseMode.HTML,
                reply_markup=InlineKeyboardMarkup([
                    [InlineKeyboardButton("🔄 تلاش مجدد", callback_data=f"admin_del_confirm:{pin}")],
                    [InlineKeyboardButton("⚙️ بازگشت به پنل مدیریت", callback_data="admin_dashboard")]
                ])
            )
            return
        db_res = await db.remove_subscription_by_pin(pin)

        linked_users = db_res.get("linked_users", [])
        linked_str = ", ".join([f"<code>{u}</code>" for u in linked_users]) if linked_users else "ثبت نشده"

        success_text = (
            "✅ <b>اشتراک با موفقیت ابطال و حذف گردید!</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            f"🔑 <b>کد اشتراک:</b> <code>{pin}</code>\n"
            f"👤 <b>کاربران تلگرام مرتبط:</b> {linked_str}\n"
            "🗑 <b>ورکر کلودفلر:</b> کاربر و دسترسی حذف گردید\n"
            "🌐 <b>پنل‌ها و سرورها:</b> اکانت مسدود و از سرورها پاک شد\n"
            "🗄 <b>دیتابیس ربات:</b> وضعیت سفارش به باطل‌شده (revoked) تغییر یافت\n\n"
            "💡 این کد دیگر تحت هیچ شرایطی امکان اتصال به شبکه آسان وی‌پی‌ان را ندارد."
        )

        keyboard = InlineKeyboardMarkup([
            [InlineKeyboardButton("🗑 حذف یک اشتراک دیگر", callback_data="admin_remove_sub")],
            [InlineKeyboardButton("⚙️ بازگشت به پنل مدیریت", callback_data="admin_dashboard")]
        ])

        await query.edit_message_text(success_text, reply_markup=keyboard, parse_mode=ParseMode.HTML)

        alert_msg = (
            "🔔 <b>#ابطال_اشتراک_توسط_مدیر</b>\n\n"
            f"👤 <b>مدیر اقدام‌کننده:</b> <code>{user_id}</code>\n"
            f"🔑 <b>کد باطل‌شده:</b> <code>{pin}</code>\n"
            f"🆔 <b>کاربر مرتبط:</b> {linked_str}"
        )
        await notify_admins(context, alert_msg)
        return

    if data == "admin_exit":
        await start_handler(update, context)
        return

    if data == "admin_plans":
        await admin_plans_menu(update, context)
        return

    if data.startswith("admin_plan_view:"):
        await admin_plan_view(update, context)
        return

    if data.startswith("admin_plan_toggle:"):
        plan_id = data.split(":")[1]
        await db.toggle_plan(plan_id)
        await admin_plan_view(update, context)
        return

    if data.startswith("admin_plan_del_ask:"):
        plan_id = data.split(":")[1]
        plan = await db.get_plan_by_id(plan_id)
        if not plan:
            await query.answer("پلن یافت نشد.", show_alert=True)
            return
        confirm_text = (
            f"⚠️ <b>تأییدیه حذف پلن:</b> {plan['title']}\n\n"
            f"آیا از حذف دائمی این پلن از ربات اطمینان دارید؟\n"
            f"📊 حجم: {plan['traffic_gb']} گیگابایت | ⏳ مدت: {plan['days']} روز | 💰 قیمت: {plan['price_toman']:,} تومان\n\n"
            "<i>(توجه: حذف این پلن به کاربران قبلی که آن را خریداری کرده‌اند آسیبی نمی‌رساند، اما پلن دیگر در فروشگاه نمایش داده نخواهد شد.)</i>"
        )
        confirm_keyboard = [
            [
                InlineKeyboardButton("🗑️ بله، پلن حذف شود", callback_data=f"admin_plan_del_confirm:{plan_id}"),
                InlineKeyboardButton("❌ انصراف", callback_data=f"admin_plan_view:{plan_id}")
            ]
        ]
        await query.edit_message_text(confirm_text, reply_markup=InlineKeyboardMarkup(confirm_keyboard), parse_mode=ParseMode.HTML)
        return

    if data.startswith("admin_plan_del_confirm:") or data.startswith("admin_plan_delete:"):
        plan_id = data.split(":")[1]
        await db.delete_plan(plan_id)
        await query.answer("✅ پلن با موفقیت حذف گردید.", show_alert=True)
        await admin_plans_menu(update, context)
        return

    if data.startswith("admin_plan_edit_price:"):
        plan_id = data.split(":")[1]
        ADMIN_STATES[user_id] = {"action": "edit_plan_price", "plan_id": plan_id}
        await query.edit_message_text(
            f"💰 لطفاً قیمت جدید را برای پلن <code>{plan_id}</code> به <b>تومان</b> ارسال کنید:\n(مثال: 180000)",
            parse_mode=ParseMode.HTML
        )
        return

    if data.startswith("admin_set_gb_price:"):
        tier = "vip" if data.split(":")[1] == "vip" else "normal"
        tier_title = "👑 VIP" if tier == "vip" else "⚡ عادی"
        setting_key = "vip_price_per_gb" if tier == "vip" else "normal_price_per_gb"
        curr_rate = int(await db.get_setting(setting_key, "7000" if tier == "vip" else "5000") or 5000)
        ADMIN_STATES[user_id] = {"action": "set_tier_gb_price", "tier": tier}
        await query.edit_message_text(
            f"💵 <b>تنظیم قیمت هر گیگابایت اشتراک {tier_title}</b>\n\n"
            f"تعرفه فعلی: <b>{curr_rate:,} تومان</b> به ازای هر گیگ\n\n"
            "لطفاً قیمت جدید هر گیگابایت را به <b>تومان</b> ارسال کنید (مثال: <code>7000</code> یا <code>5000</code>):\n"
            "💡 <i>تمامی پلن‌های این دسته بلافاصله بر اساس تعرفه جدید محاسبه می‌شوند. برای انصراف /cancel بفرستید.</i>",
            parse_mode=ParseMode.HTML
        )
        return

    if data == "admin_plan_create":
        await query.edit_message_text(
            "➕ <b>ایجاد پلن جدید — انتخاب نوع اشتراک:</b>\n\n"
            "این پلن در کدام دسته نمایش داده شود؟",
            reply_markup=InlineKeyboardMarkup([
                [
                    InlineKeyboardButton("⚡ پلن عادی", callback_data="admin_plan_create_tier:normal"),
                    InlineKeyboardButton("👑 پلن VIP", callback_data="admin_plan_create_tier:vip")
                ],
                [InlineKeyboardButton("🔙 بازگشت", callback_data="admin_plans")]
            ]),
            parse_mode=ParseMode.HTML
        )
        return

    if data.startswith("admin_plan_create_tier:"):
        tier = "vip" if data.split(":")[1] == "vip" else "normal"
        tier_label = "👑 VIP" if tier == "vip" else "⚡ عادی"
        ADMIN_STATES[user_id] = {"action": "create_plan_step1", "tier": tier}
        await query.edit_message_text(
            f"➕ <b>ایجاد پلن جدید ({tier_label}) — مرحله ۱ از ۵:</b>\n\n"
            "لطفاً یک <b>شناسه انگلیسی یکتا</b> برای پلن وارد کنید (بدون فاصله، مثال: <code>plan_vip_50g</code>):",
            parse_mode=ParseMode.HTML
        )
        return

    if data == "admin_texts":
        await admin_texts_menu(update, context)
        return

    if data == "admin_edit_welcome":
        ADMIN_STATES[user_id] = {"action": "edit_welcome"}
        await query.edit_message_text(
            "📝 لطفاً متن کامل خوش‌آمدگویی جدید را ارسال نمایید.\n(می‌توانید از تگ <code>{name}</code> برای نام کاربر استفاده کنید):",
            parse_mode=ParseMode.HTML
        )
        return

    if data == "admin_edit_support":
        ADMIN_STATES[user_id] = {"action": "edit_support"}
        await query.edit_message_text("📞 لطفاً آیدی جدید پشتیبانی تلگرام را ارسال کنید (مثال: <code>@Asanvpnsupport_bot</code>):", parse_mode=ParseMode.HTML)
        return

    if data == "admin_edit_applink":
        ADMIN_STATES[user_id] = {"action": "edit_applink"}
        await query.edit_message_text("📲 لطفاً آدرس اینترنتی جدید دانلود اپلیکیشن اندروید را ارسال نمایید:", parse_mode=ParseMode.HTML)
        return

    if data == "admin_notifications":
        await admin_notifications_menu(update, context)
        return

    if data == "toggle_notif_sale":
        val = await db.get_setting("notify_admin_on_sale", "1")
        await db.set_setting("notify_admin_on_sale", "0" if val == "1" else "1")
        await admin_notifications_menu(update, context)
        return

    if data == "toggle_notif_renew":
        val = await db.get_setting("notify_admin_on_renew", "1")
        await db.set_setting("notify_admin_on_renew", "0" if val == "1" else "1")
        await admin_notifications_menu(update, context)
        return

    if data == "toggle_maint_mode":
        val = await db.get_setting("maintenance_mode", "0")
        await db.set_setting("maintenance_mode", "0" if val == "1" else "1")
        await admin_notifications_menu(update, context)
        return

    if data == "toggle_admin_bypass":
        val = await db.get_setting("admin_bypass_payment", "1")
        await db.set_setting("admin_bypass_payment", "0" if val == "1" else "1")
        await admin_notifications_menu(update, context)
        return

    if data == "admin_broadcast":
        ADMIN_STATES[user_id] = {"action": "broadcast_message"}
        await query.edit_message_text(
            "📢 <b>ارسال پیام همگانی به کاربران:</b>\n\n"
            "لطفاً متن پیام خود را ارسال فرمایید تا برای تمامی کاربران ثبت‌نامی در ربات ارسال گردد (برای انصراف /cancel را بفرستید):",
            parse_mode=ParseMode.HTML
        )
        return

    # Backup settings & actions
    if data == "admin_backup_menu":
        await admin_backup_menu(update, context)
        return

    if data == "toggle_auto_backup":
        val = await db.get_setting("auto_backup_enabled", "1")
        new_val = "0" if val == "1" else "1"
        await db.set_setting("auto_backup_enabled", new_val)
        await admin_backup_menu(update, context)
        return

    if data == "admin_backup_interval_menu":
        await admin_backup_interval_menu(update, context)
        return

    if data.startswith("set_backup_interval:"):
        hours = data.split(":")[1]
        await db.set_setting("auto_backup_interval_hours", hours)
        await query.answer(f"بازه زمانی بکاپ خودکار به هر {hours} ساعت تغییر یافت.", show_alert=True)
        await admin_backup_menu(update, context)
        return

    if data == "admin_edit_backup_channel":
        ADMIN_STATES[user_id] = {"action": "edit_backup_channel"}
        current_ch = await db.get_setting("backup_channel_id", "-1004389472709")
        await query.edit_message_text(
            "✏️ <b>تنظیم کانال تلگرام مقصد برای دریافت فایل‌های بکاپ:</b>\n\n"
            f"کانال فعلی: <code>{current_ch}</code>\n\n"
            "لطفاً <b>شناسه عددی کانال</b> (مثال: <code>-1004389472709</code>) یا <b>آیدی عمومی کانال</b> (مثال: <code>@my_channel</code>) را ارسال فرمایید.\n\n"
            "⚠️ <i>نکته: ربات حتماً باید در کانال عضو و دارای دسترسی ادمین جهت ارسال پیام و فایل باشد.</i>\n\n"
            "برای انصراف /cancel را ارسال نمایید.",
            parse_mode=ParseMode.HTML
        )
        return

    if data in ["admin_instant_backup_now", "admin_instant_backup"]:
        channel_id = await db.get_setting("backup_channel_id", "-1004389472709")
        await query.edit_message_text(f"⏳ در حال ایجاد فایل‌های پایگاه داده و JSON کاربران و ارسال مستقیم به کانال <code>{channel_id}</code>...", parse_mode=ParseMode.HTML)
        success = await backup_mgr.perform_backup_and_send(context.bot, channel_id, db=db, worker=worker)
        if success:
            await query.edit_message_text(
                f"✅ <b>بسته پشتیبان کامل با موفقیت به کانال ارسال شد!</b>\n\n"
                f"📢 <b>کانال مقصد:</b> <code>{channel_id}</code>\n"
                f"📦 شامل دیتابیس کامل SQLite و فایل JSON کلیه کاربران و سرورها.",
                reply_markup=InlineKeyboardMarkup([
                    [InlineKeyboardButton("💾 بازگشت به تنظیمات بکاپ", callback_data="admin_backup_menu")],
                    [InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")]
                ]),
                parse_mode=ParseMode.HTML
            )
        else:
            await query.edit_message_text(
                "❌ خطا در ارسال بکاپ به کانال.\n"
                "لطفاً اطمینان حاصل کنید ربات در کانال ادمین است و دسترسی ارسال فایل دارد.",
                reply_markup=InlineKeyboardMarkup([
                    [InlineKeyboardButton("💾 بازگشت به تنظیمات بکاپ", callback_data="admin_backup_menu")],
                    [InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")]
                ]),
                parse_mode=ParseMode.HTML
            )
        return

    if data == "admin_send_backup_direct":
        await query.edit_message_text("⏳ در حال آماده‌سازی و ارسال مستقیم فایل‌های بکاپ برای شما...")
        success = await backup_mgr.perform_backup_and_send(context.bot, target_chat_id=user_id, db=db, worker=worker)
        if success:
            await query.message.reply_text(
                "✅ <b>فایل‌های پشتیبان (SQLite + JSON) با موفقیت در این چت برای شما ارسال شدند.</b>",
                reply_markup=InlineKeyboardMarkup([
                    [InlineKeyboardButton("💾 بازگشت به تنظیمات بکاپ", callback_data="admin_backup_menu")],
                    [InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")]
                ]),
                parse_mode=ParseMode.HTML
            )
        else:
            await query.edit_message_text(
                "❌ خطا در ایجاد یا ارسال مستقیم فایل‌های بکاپ.",
                reply_markup=InlineKeyboardMarkup([
                    [InlineKeyboardButton("💾 بازگشت به تنظیمات بکاپ", callback_data="admin_backup_menu")]
                ])
            )
        return

    if data == "admin_stats_full":
        stats = await db.get_stats()
        text = (
            "📊 <b>گزارش کامل مالی و عملکردی سیستم:</b>\n\n"
            f"👥 <b>تعداد کل کاربران ربات:</b> {stats['total_users']:,} نفر\n"
            f"📑 <b>تعداد فاکتورهای صادر شده:</b> {stats['total_orders']:,} عدد\n"
            f"✅ <b>تعداد فاکتورهای پرداخت‌شده:</b> {stats['paid_orders']:,} عدد\n"
            f"💰 <b>درآمد کل حاصله:</b> {stats['total_revenue']:,} تومان\n"
            f"📅 <b>درآمد امروز:</b> {stats['today_revenue']:,} تومان\n"
            f"📆 <b>درآمد ۳۰ روز گذشته:</b> {stats['month_revenue']:,} تومان\n"
            f"⚡ <b>تعداد پلن‌های آماده فروش:</b> {stats['active_plans']} پلن\n"
        )
        await query.edit_message_text(
            text,
            reply_markup=InlineKeyboardMarkup([
                [InlineKeyboardButton("🔙 بازگشت به پنل مدیریت", callback_data="admin_dashboard")]
            ]),
            parse_mode=ParseMode.HTML
        )
        return

# ----------------- ADMIN INPUT HANDLER (WIZARD) -----------------

async def handle_admin_text_inputs(update: Update, context: ContextTypes.DEFAULT_TYPE) -> bool:
    user_id = update.effective_user.id
    if not is_admin(user_id):
        return False

    state = ADMIN_STATES.get(user_id)
    if not state:
        return False

    text = (update.message.text or "").strip()
    action = state.get("action")

    if text == "/cancel":
        ADMIN_STATES.pop(user_id, None)
        await update.message.reply_text("عملیات لغو شد.", reply_markup=get_main_keyboard(user_id))
        return True

    # Remove subscription lookup
    if action == "await_sub_to_remove":
        await process_admin_sub_lookup(update, context, text)
        return True

    # Add new admin wizard
    if action == "await_new_admin":
        if text.lower() in ("/cancel", "cancel", "لغو"):
            ADMIN_STATES.pop(user_id, None)
            await update.message.reply_text("عملیات افزودن مدیر لغو شد.", reply_markup=get_main_keyboard(user_id))
            return True

        f_user = update.message.forward_from
        target_id = None
        target_username = ""
        target_name = ""

        if f_user:
            target_id = f_user.id
            target_username = f_user.username or ""
            target_name = f_user.first_name or ""
        elif update.message.forward_sender_name and not f_user:
            await update.message.reply_text(
                "⚠️ حساب کاربری این فرد فوروارد خصوصی (حفظ حریم خصوصی) دارد و آیدی عددی ایشان از طریق فوروارد قابل دریافت نیست.\n\n"
                "💡 لطفاً <b>شناسه عددی تلگرام (Telegram ID)</b> ایشان را مستقیماً به صورت عدد ارسال فرمایید.\n"
                "(برای انصراف: <code>/cancel</code>)",
                parse_mode=ParseMode.HTML
            )
            return True
        else:
            raw_target = text.strip()
            if raw_target.isdigit():
                target_id = int(raw_target)
                u_info = await db.find_user_by_query(str(target_id))
                if u_info:
                    target_username = u_info.get("username") or ""
                    target_name = u_info.get("first_name") or ""
            elif raw_target.startswith("@") or len(raw_target) >= 3:
                u_info = await db.find_user_by_query(raw_target)
                if u_info:
                    target_id = u_info.get("telegram_id")
                    target_username = u_info.get("username") or ""
                    target_name = u_info.get("first_name") or ""
                else:
                    await update.message.reply_text(
                        f"❌ کاربری با مشخصات <code>{raw_target}</code> در دیتابیس ربات یافت نشد.\n\n"
                        "💡 لطفاً <b>شناسه عددی تلگرام (Telegram ID)</b> کاربر را وارد فرمایید.\n"
                        "(برای انصراف: <code>/cancel</code>)",
                        parse_mode=ParseMode.HTML
                    )
                    return True

        if not target_id:
            await update.message.reply_text(
                "⚠️ لطفاً یک شناسه عددی تلگرام معتبر ارسال کنید یا پیامی از کاربر فوروارد فرمایید.\n"
                "(برای انصراف: <code>/cancel</code>)"
            )
            return True

        # Check if already admin
        if db.is_admin(target_id):
            ADMIN_STATES.pop(user_id, None)
            await update.message.reply_text(
                f"ℹ️ کاربر <b>{target_name or 'مدیر'}</b> (<code>{target_id}</code>) در حال حاضر مدیر فعال ربات می‌باشد!",
                reply_markup=InlineKeyboardMarkup([
                    [InlineKeyboardButton("👥 بازگشت به لیست مدیران", callback_data="admin_manage_admins")],
                    [InlineKeyboardButton("⚙️ پنل مدیریت", callback_data="admin_dashboard")]
                ]),
                parse_mode=ParseMode.HTML
            )
            return True

        # Add admin
        await db.add_admin(target_id, target_username, target_name, added_by=user_id)
        ADMIN_STATES.pop(user_id, None)

        # Set admin commands for newly promoted admin
        admin_commands = [
            BotCommand("start", "🚀 منوی اصلی و شروع مجدد (Restart)"),
            BotCommand("admin", "⚙️ پنل مدیریت هوشمند ربات"),
            BotCommand("delpin", "🗑 حذف و ابطال اشتراک کاربر"),
            BotCommand("plans", "🛒 خرید اشتراک جدید"),
            BotCommand("test", "🎁 دریافت اشتراک تست رایگان (۱ روزه)"),
            BotCommand("renew", "🔄 تمدید و شارژ اشتراک"),
        BotCommand("charge", "🎁 شارژ اشتراک دیگری"),
            BotCommand("status", "📊 استعلام وضعیت اشتراک من"),
            BotCommand("download", "📥 دانلود نرم‌افزار اندروید"),
            BotCommand("support", "💬 پشتیبانی ۲۴ ساعته")
        ]
        try:
            await context.bot.set_my_commands(admin_commands, scope=BotCommandScopeChat(chat_id=target_id))
            await context.bot.set_my_commands(admin_commands, scope=BotCommandScopeChat(chat_id=target_id), language_code="fa")
        except Exception as e:
            logger.warning(f"Failed to set admin commands for {target_id}: {e}")

        # Send notification to new admin and upgrade their reply keyboard
        try:
            await context.bot.send_message(
                chat_id=target_id,
                text=(
                    "🎉 <b>تبریک! دسترسی مدیریت ربات آسان وی‌پی‌ان به شما اعطا گردید.</b> 🛡️⚡\n\n"
                    "از هم‌اکنون دکمه «⚙️ پنل مدیریت هوشمند ربات» در منوی اصلی شما فعال شد و می‌توانید با ارسال دستور <code>/admin</code> نیز به بخش مدیریت دسترسی داشته باشید."
                ),
                reply_markup=get_main_keyboard(target_id),
                parse_mode=ParseMode.HTML
            )
        except Exception as e:
            logger.info(f"Could not reach user {target_id} to send promo notification: {e}")

        # Notify other admins
        actor_name = update.effective_user.first_name or str(user_id)
        alert_msg = (
            "🔔 <b>#افزودن_مدیر_جدید</b>\n\n"
            f"👤 <b>مدیر اقدام‌کننده:</b> {actor_name} (<code>{user_id}</code>)\n"
            f"➕ <b>مدیر جدید:</b> {target_name or 'بدون نام'} (@{target_username or 'ندارد'} | <code>{target_id}</code>)"
        )
        await notify_admins(context, alert_msg)

        # Confirm to current admin
        kb = InlineKeyboardMarkup([
            [InlineKeyboardButton("👥 بازگشت به لیست مدیران", callback_data="admin_manage_admins")],
            [InlineKeyboardButton("⚙️ پنل مدیریت", callback_data="admin_dashboard")]
        ])
        await update.message.reply_text(
            f"✅ <b>کاربر {target_name or 'جدید'} با موفقیت به مدیران ربات اضافه شد!</b>\n\n"
            f"🆔 <b>شناسه تلگرام:</b> <code>{target_id}</code>\n"
            f"👤 <b>یوزرنیم:</b> @{target_username or 'ندارد'}\n\n"
            "دکمه پنل مدیریت و دسترسی‌های کامل ادمین برای ایشان فعال گردید.",
            reply_markup=kb,
            parse_mode=ParseMode.HTML
        )
        return True

    # Normalize Persian/Arabic digits for numeric admin inputs
    norm_digits_text = text
    for p_d, e_d in zip("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789"):
        norm_digits_text = norm_digits_text.replace(p_d, e_d)
    norm_digits_text = norm_digits_text.replace(",", "").replace("٬", "").strip()

    # 0. Edit Per-GB Tier Price (Normal / VIP)
    if action == "set_tier_gb_price":
        if not norm_digits_text.isdigit() or int(norm_digits_text) <= 0:
            await update.message.reply_text("⚠️ لطفاً فقط عدد مثبت (قیمت هر گیگ به تومان، مثلاً 5000 یا 7000) وارد کنید:")
            return True
        tier = "vip" if state.get("tier") == "vip" else "normal"
        new_rate = int(norm_digits_text)
        updated_cnt = await db.update_tier_price_per_gb(tier, new_rate)
        ADMIN_STATES.pop(user_id, None)
        tier_label = "👑 VIP" if tier == "vip" else "⚡ عادی"
        await update.message.reply_text(
            f"✅ تعرفه هر گیگ اشتراک <b>{tier_label}</b> به <b>{new_rate:,} تومان</b> تغییر یافت و قیمت <b>{updated_cnt}</b> پلن بروزرسانی شد.",
            parse_mode=ParseMode.HTML,
            reply_markup=InlineKeyboardMarkup([[InlineKeyboardButton("📦 بازگشت به مدیریت پلن‌ها", callback_data="admin_plans")]])
        )
        return True

    # 1. Edit Plan Price
    if action == "edit_plan_price":
        if not norm_digits_text.isdigit() or int(norm_digits_text) <= 0:
            await update.message.reply_text("⚠️ لطفاً یک قیمت معتبر (بزرگ‌تر از صفر به تومان) وارد کنید:")
            return True
        pid = state["plan_id"]
        new_price = int(norm_digits_text)
        plan = await db.get_plan_by_id(pid)
        if plan:
            await db.add_or_update_plan(
                plan_id=pid,
                title=plan["title"],
                days=plan["days"],
                traffic_gb=plan["traffic_gb"],
                max_devices=plan["max_devices"],
                price_toman=new_price,
                is_active=plan["is_active"],
                sort_order=plan["sort_order"],
                tier=plan.get("tier") or "normal"
            )
            ADMIN_STATES.pop(user_id, None)
            await update.message.reply_text(
                f"✅ قیمت پلن <b>{plan['title']}</b> به <b>{new_price:,} تومان</b> بروزرسانی شد.",
                parse_mode=ParseMode.HTML,
                reply_markup=get_main_keyboard(user_id)
            )
        return True

    # 2. Create Plan Wizard (5 steps)
    if action == "create_plan_step1":
        clean_id = text.lower().replace(" ", "_")
        state["plan_id"] = clean_id
        state["action"] = "create_plan_step2"
        await update.message.reply_text(
            f"✅ شناسه: <code>{clean_id}</code>\n\n"
            "<b>مرحله ۲ از ۵:</b> لطفاً <b>عنوان پلن</b> را به فارسی وارد کنید (مثال: <code>۵۰ گیگابایت (۱ ماهه)</code>):",
            parse_mode=ParseMode.HTML
        )
        return True

    if action == "create_plan_step2":
        state["title"] = text
        state["action"] = "create_plan_step3"
        await update.message.reply_text(
            f"✅ عنوان: <b>{text}</b>\n\n"
            "<b>مرحله ۳ از ۵:</b> لطفاً <b>حجم ترافیک (گیگابایت)</b> را فقط به صورت عدد وارد کنید (برای نامحدود 0):",
            parse_mode=ParseMode.HTML
        )
        return True

    if action == "create_plan_step3":
        if not norm_digits_text.isdigit():
            await update.message.reply_text("⚠️ لطفاً یک عدد معتبر ارسال کنید:")
            return True
        state["traffic_gb"] = int(norm_digits_text)
        state["action"] = "create_plan_step4"
        await update.message.reply_text(
            "<b>مرحله ۴ از ۵:</b> لطفاً <b>مدت اعتبار (تعداد روز)</b> را وارد کنید (مثال: 30):",
            parse_mode=ParseMode.HTML
        )
        return True

    if action == "create_plan_step4":
        if not norm_digits_text.isdigit():
            await update.message.reply_text("⚠️ لطفاً یک عدد معتبر وارد کنید:")
            return True
        state["days"] = int(norm_digits_text)
        state["action"] = "create_plan_step5"
        tier = state.get("tier") or "normal"
        rate_key = "vip_price_per_gb" if tier == "vip" else "normal_price_per_gb"
        curr_rate = int(await db.get_setting(rate_key, "7000" if tier == "vip" else "5000") or 5000)
        suggested = state["traffic_gb"] * curr_rate if state["traffic_gb"] > 0 else 150000
        await update.message.reply_text(
            f"<b>مرحله ۵ از ۵:</b> لطفاً <b>قیمت پلن (به تومان)</b> را وارد کنید (پیشنهاد بر اساس تعرفه فعلی: <code>{suggested}</code>):",
            parse_mode=ParseMode.HTML
        )
        return True

    if action == "create_plan_step5":
        if not norm_digits_text.isdigit():
            await update.message.reply_text("⚠️ لطفاً فقط عدد وارد کنید:")
            return True
        state["price_toman"] = int(norm_digits_text)
        tier = state.get("tier") or "normal"

        await db.add_or_update_plan(
            plan_id=state["plan_id"],
            title=state["title"],
            days=state["days"],
            traffic_gb=state["traffic_gb"],
            max_devices=2,
            price_toman=state["price_toman"],
            is_active=1,
            sort_order=15 if tier == "vip" else 5,
            tier=tier
        )
        ADMIN_STATES.pop(user_id, None)
        tier_label = "👑 VIP" if tier == "vip" else "⚡ عادی"
        await update.message.reply_text(
            f"🎉 پلن جدید <b>{state['title']}</b> ({tier_label}) با قیمت <b>{state['price_toman']:,} تومان</b> با موفقیت ایجاد و فعال شد!",
            parse_mode=ParseMode.HTML,
            reply_markup=get_main_keyboard(user_id)
        )
        return True

    # 3. Edit Settings
    if action == "edit_welcome":
        await db.set_setting("welcome_message", text)
        ADMIN_STATES.pop(user_id, None)
        await update.message.reply_text("✅ متن خوش‌آمدگویی ذخیره و اعمال شد.", reply_markup=get_main_keyboard(user_id))
        return True

    if action == "edit_support":
        supp = text if text.startswith("@") else f"@{text}"
        await db.set_setting("support_username", supp)
        ADMIN_STATES.pop(user_id, None)
        await update.message.reply_text(f"✅ آیدی پشتیبانی به <b>{supp}</b> تغییر یافت.", parse_mode=ParseMode.HTML, reply_markup=get_main_keyboard(user_id))
        return True

    if action == "edit_applink":
        await db.set_setting("app_download_url", text)
        ADMIN_STATES.pop(user_id, None)
        await update.message.reply_text("✅ لینک دانلود اپلیکیشن بروزرسانی شد.", reply_markup=get_main_keyboard(user_id))
        return True

    if action == "edit_backup_channel":
        ADMIN_STATES.pop(user_id, None)
        clean_ch = text.strip()
        await db.set_setting("backup_channel_id", clean_ch)
        kb = InlineKeyboardMarkup([
            [InlineKeyboardButton("💾 بازگشت به تنظیمات بکاپ", callback_data="admin_backup_menu")],
            [InlineKeyboardButton("⚙️ پنل مدیریت", callback_data="admin_dashboard")]
        ])
        await update.message.reply_text(
            f"✅ <b>کانال مقصد بکاپ با موفقیت ذخیره شد:</b>\n<code>{clean_ch}</code>",
            parse_mode=ParseMode.HTML,
            reply_markup=kb
        )
        return True

    # 4. Broadcast
    if action == "broadcast_message":
        ADMIN_STATES.pop(user_id, None)
        msg_wait = await update.message.reply_text("⏳ در حال ارسال پیام به تمامی کاربران...")
        uids = await db.get_all_user_ids()
        success = 0
        failed = 0
        for uid in uids:
            try:
                await context.bot.send_message(chat_id=uid, text=text, parse_mode=ParseMode.HTML)
                success += 1
                await asyncio.sleep(0.04)
            except Exception:
                failed += 1

        await msg_wait.edit_text(
            f"📢 ارسال پیام همگانی پایان یافت:\n\n"
            f"✅ ارسال موفق: {success} کاربر\n"
            f"❌ ناموفق: {failed} کاربر"
        )
        return True

    return False

# ----------------- STATUS & SUPPORT & DOWNLOAD & TEST -----------------

async def show_user_status_flow(update: Update, context: ContextTypes.DEFAULT_TYPE, target_pin: str = None):
    is_query = hasattr(update, "callback_query") and update.callback_query is not None
    query = update.callback_query if is_query else None
    user = query.from_user if is_query else update.effective_user
    user_id = user.id
    USER_STATES.pop(user_id, None)

    if query:
        await query.answer()

    app_download_url = await db.get_setting("app_download_url", "https://asanvpn-worker.hi-deploy.workers.dev/download")
    support_username = await db.get_setting("support_username", "@Asanvpnsupport_bot")

    # 1. Determine which PIN to show
    pin = target_pin
    all_pins = await db.get_user_all_pins(user_id)

    if not pin:
        if all_pins:
            pin = all_pins[0]
        else:
            pin = await db.get_user_latest_pin(user_id)

    # 1.5. If still no PIN, auto-discover from Cloudflare Worker by Telegram ID
    if not pin:
        cf_users = await worker.find_users_by_telegram_id(user_id)
        if cf_users:
            for u in cf_users:
                p = str(u.get("pin", "")).strip()
                if p:
                    await db.link_pin_to_user(user_id, p)
                    if not pin:
                        pin = p
            all_pins = await db.get_user_all_pins(user_id)

    # 2. If no PIN is registered for this telegram user in database or worker
    if not pin:
        text = (
            "📊 <b>استعلام وضعیت و مشخصات اشتراک:</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            f"👤 <b>کاربر گرامی {user.first_name or ''}:</b>\n\n"
            "❌ <b>شما در حال حاضر هیچ اشتراکی در سیستم ربات آسان وی‌پی‌ان ندارید.</b>\n\n"
            "🎁 <b>هدیه ویژه عضویت:</b> شما می‌توانید همین حالا <b>اشتراک تست رایگان ۱ روزه (۱ گیگابایت)</b> دریافت فرمایید تا کیفیت و سرعت شبکه را بررسی کنید.\n\n"
            "یا برای خرید پلن‌های اقتصادی ۲ کاربره (با سرورهای VIP و پایداری بالا) از گزینه‌های زیر استفاده نمایید:"
        )
        keyboard = InlineKeyboardMarkup([
            [InlineKeyboardButton("🎁 دریافت اشتراک تست رایگان (۱ روزه)", callback_data="claim_free_test", style="success")],
            [InlineKeyboardButton("🛒 خرید اشتراک پرسرعت جدید", callback_data="buy_new_plan", style="danger")],
            [InlineKeyboardButton("🔍 استعلام با وارد کردن کد دستی (۱۰ یا ۸ رقمی)", callback_data="status_manual_input", style="primary")],
            [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home", style="primary")]
        ])
        if query:
            await query.edit_message_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)
        elif update.message:
            await update.message.reply_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)
        return

    # 3. Query Cloudflare Worker for realtime subscription status
    loading_text = "⏳ در حال استعلام لحظه‌ای از شبکه سرورها..."
    if query:
        msg = await query.edit_message_text(loading_text)
    else:
        msg = await update.message.reply_text(loading_text)

    user_record = await worker.get_user_by_pin(pin)

    # Auto-recovery: If PIN not found on worker, check if user has other valid pins or worker accounts
    if not user_record:
        cf_users = await worker.find_users_by_telegram_id(user_id)
        recovered = False
        for u in cf_users:
            cand_pin = str(u.get("pin", "")).strip()
            if cand_pin and cand_pin != pin:
                logger.info(f"Auto-recovered user PIN {cand_pin} for telegram user {user_id}")
                user_record = u
                pin = cand_pin
                await db.link_pin_to_user(user_id, cand_pin)
                all_pins = await db.get_user_all_pins(user_id)
                recovered = True
                break

        if not recovered:
            not_found_text = (
                f"⚠️ <b>عدم دریافت اطلاعات اشتراک {pin}</b>\n\n"
                f"در حال حاضر امکان دریافت مشخصات کد <code>{pin}</code> از سرورهای ابری میسر نشد.\n"
                "اشتراک شما در دیتابیس محفوظ است. می‌توانید مجدداً استعلام بگیرید یا از منوی زیر استفاده نمایید:"
            )
            not_found_kb = InlineKeyboardMarkup([
                [InlineKeyboardButton("🔄 استعلام مجدد", callback_data=f"status_view_pin:{pin}")],
                [InlineKeyboardButton("🔍 استعلام با کد دستی", callback_data="status_manual_input")],
                [InlineKeyboardButton("🛒 خرید اشتراک جدید", callback_data="buy_new_plan")],
                [InlineKeyboardButton("💬 پشتیبانی تلگرام", url=f"https://t.me/{support_username.lstrip('@')}")],
                [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home")]
            ])
            await msg.edit_text(not_found_text, reply_markup=not_found_kb, parse_mode=ParseMode.HTML)
            return

    now = int(time.time())
    expires_at = user_record.get("expires_at")
    if expires_at and expires_at > 0:
        days_left = max(0, (expires_at - now) // 86400)
        import datetime
        dt = datetime.datetime.fromtimestamp(expires_at, datetime.timezone.utc)
        exp_date_str = dt.strftime("%Y-%m-%d")
        exp_str = f"<b>{days_left} روز باقی‌مانده</b> (تا {exp_date_str})"
    else:
        exp_str = "<b>نامحدود / بدون تاریخ انقضا</b>"

    traffic_total = user_record.get("traffic_total_bytes", 0)
    traffic_rem = user_record.get("traffic_remaining_bytes", -1)

    if traffic_rem == -1 or traffic_total == 0:
        traffic_str = "<b>نامحدود</b>"
    else:
        rem_gb = round(traffic_rem / (1024**3), 2)
        tot_gb = round(traffic_total / (1024**3), 2)
        pct = int((traffic_rem / traffic_total) * 100) if traffic_total > 0 else 0
        traffic_str = f"<b>{rem_gb} گیگابایت</b> از {tot_gb} گیگابایت (مانده: {pct}%)"

    devices = user_record.get("devices", [])
    raw_max_dev = user_record.get("max_devices", 2)
    max_dev = 2 if raw_max_dev is None else int(raw_max_dev)
    if max_dev <= 0:
        dev_str = f"نامحدود ({len(devices)} دستگاه ثبت‌شده)" if devices else "نامحدود"
        lock_str = "بدون محدودیت تعداد دستگاه همزمان (نامحدود)"
    else:
        dev_str = f"<b>{len(devices)} از {max_dev} دستگاه</b> ({max_dev} گوشی همزمان)"
        lock_str = f"قفل اختصاصی روی {max_dev} دستگاه همزمان"

    tier_badge = _format_subscription_tier_badge(user_record.get("subscription_tier"), max_dev)

    active = user_record.get("active", True)
    status_emoji = "🟢 <b>فعال و پرسرعت</b>" if active else "🔴 <b>غیرفعال (منقضی)</b>"

    res_text = (
        "📊 <b>مشخصات و وضعیت لحظه‌ای اشتراک شما:</b>\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        "🔑 <b>کد اختصاصی اشتراک شما:</b>\n\n"
        f"👉  <code>{pin}</code>  👈\n\n"
        "👆 <b>برای کپی کردن، کافیست یک‌بار روی کد بالا ضربه بزنید.</b>\n\n"
        f"🚀 <a href=\"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={pin}\"><b>کلیک کنید تا اپلیکیشن آسان وی‌پی‌ان خودکار باز و فعال شود</b></a>\n\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n"
        f"📦 <b>نوع اشتراک:</b> <b>{tier_badge}</b>\n"
        f"⚡ <b>وضعیت اتصال:</b> {status_emoji}\n"
        f"⏳ <b>اعتبار زمانی:</b> {exp_str}\n"
        f"📈 <b>حجم باقیمانده:</b> {traffic_str}\n"
        f"📱 <b>دستگاه‌های متصل:</b> {dev_str}\n"
        f"🔒 <b>امنیت سخت‌افزاری:</b> {lock_str}\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n"
        "💡 <i>کد اختصاصی بالا را کپی کرده و در کادر ورودی نرم‌افزار <b>آسان وی‌پی‌ان (AsanVPN)</b> وارد فرمایید.</i>"
    )

    kb = [
        [InlineKeyboardButton("🚀 اتصال و فعال‌سازی مستقیم در برنامه", url=f"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={pin}")],
        [InlineKeyboardButton("🍎💻 دریافت اشتراک برای ایفون و ویندوز", url=f"https://asanvpn-worker.hi-deploy.workers.dev/ios?pin={pin}")],
        [InlineKeyboardButton("🔄 تمدید و افزایش حجم این اشتراک", callback_data=f"renew_pin_direct:{pin}", style="danger")],
        [
            InlineKeyboardButton("📥 دانلود نرم‌افزار اندروید", callback_data="download_app_post", style="primary"),
            InlineKeyboardButton("💬 پشتیبانی تلگرام", url=f"https://t.me/{support_username.lstrip('@')}", style="primary")
        ]
    ]

    other_pins = [p for p in all_pins if p != pin]
    if other_pins:
        for op in other_pins:
            kb.append([InlineKeyboardButton(f"🔑 اشتراک {op}", callback_data=f"status_view_pin:{op}", style="primary")])

    kb.append([InlineKeyboardButton("🔍 استعلام با کد دستی دیگر", callback_data="status_manual_input", style="primary")])
    kb.append([InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home", style="primary")])

    await msg.edit_text(res_text, reply_markup=InlineKeyboardMarkup(kb), parse_mode=ParseMode.HTML)

async def status_manual_input_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()
    user_id = query.from_user.id
    USER_STATES[user_id] = "waiting_for_status_pin"
    text = (
        "🔍 <b>استعلام دستی وضعیت اشتراک:</b>\n\n"
        "لطفاً <b>کد اختصاصی ۱۰ رقمی (یا ۸ رقمی)</b> مورد نظر خود را ارسال فرمایید:"
    )
    keyboard = InlineKeyboardMarkup([
        [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home", style="primary")]
    ])
    await query.edit_message_text(text, reply_markup=keyboard, parse_mode=ParseMode.HTML)

async def status_view_pin_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()
    pin = query.data.split(":")[1]
    await show_user_status_flow(update, context, target_pin=pin)

async def handle_status_pin_input(update: Update, context: ContextTypes.DEFAULT_TYPE, pin: str):
    clean_pin = str(pin).strip()
    await show_user_status_flow(update, context, target_pin=clean_pin)

# ----------------- FREE TEST PLAN (1 TIME: 1GB, 1 DAY, 2 DEVICES) -----------------

async def claim_free_test_plan(update: Update, context: ContextTypes.DEFAULT_TYPE):
    is_query = hasattr(update, "callback_query") and update.callback_query is not None
    query = update.callback_query if is_query else None
    user = query.from_user if is_query else update.effective_user
    user_id = user.id
    USER_STATES.pop(user_id, None)

    if query:
        await query.answer()

    support_username = await db.get_setting("support_username", "@Asanvpnsupport_bot")

    # Check 1: Already claimed test?
    if await db.has_claimed_test(user_id):
        test_info = await db.get_test_claim(user_id)
        claimed_pin = test_info.get("pin", "") if test_info else ""
        text = (
            "⚠️ <b>سهمیه اشتراک تست رایگان شما استفاده شده است</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            f"👤 <b>کاربر گرامی {user.first_name or ''}:</b>\n"
            "هر کاربر تلگرام مجاز به <b>تنها ۱ بار</b> دریافت اشتراک تست رایگان می‌باشد و سهمیه شما پیش‌تر ثبت شده است.\n\n"
        )
        if claimed_pin:
            text += (
                f"🔑 <b>کد تست اختصاصی ثبت‌شده شما:</b>\n\n"
                f"👉  <code>{claimed_pin}</code>  👈\n\n"
                "👆 <b>(برای کپی کردن، کافیست یک‌بار روی کد بالا ضربه بزنید)</b>\n\n"
                f"🚀 <a href=\"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={claimed_pin}\"><b>کلیک کنید تا اپلیکیشن آسان وی‌پی‌ان خودکار باز و فعال شود</b></a>\n\n"
            )
        text += (
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n"
            "💡 در صورتی که زمان یا حجم تست شما به پایان رسیده، می‌توانید یکی از پلن‌های اقتصادی و پرسرعت ۲ کاربره ما را با آی‌پی ثابت و سرورهای بدون قطعی VIP تهیه فرمایید:"
        )
        kb_buttons = []
        if claimed_pin:
            kb_buttons.append([InlineKeyboardButton("🚀 اتصال و فعال‌سازی مستقیم در برنامه", url=f"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={claimed_pin}")])
        kb_buttons.append([InlineKeyboardButton("🛒 خرید اشتراک پرسرعت جدید", callback_data="buy_new_plan", style="danger")])
        if claimed_pin:
            kb_buttons.append([InlineKeyboardButton("📊 استعلام وضعیت این اشتراک", callback_data=f"status_view_pin:{claimed_pin}", style="success")])
        kb_buttons.append([InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home", style="primary")])
        kb = InlineKeyboardMarkup(kb_buttons)
        if query:
            await query.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        elif update.message:
            await update.message.reply_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        return

    # Check 2: Already has an active subscription or existing account?
    all_pins = await db.get_user_all_pins(user_id)
    has_paid = await db.has_paid_order(user_id)
    existing_cf = await worker.find_users_by_telegram_id(user_id)

    if has_paid or all_pins or existing_cf:
        active_pin = all_pins[0] if all_pins else (str(existing_cf[0].get("pin", "")).strip() if existing_cf else "")
        text = (
            "💎 <b>شما در حال حاضر دارای حساب کاربری فعال در آسان وی‌پی‌ان هستید!</b>\n"
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
            f"👤 <b>کاربر گرامی {user.first_name or ''}:</b>\n"
            "اشتراک تست رایگان تنها مختص <b>کاربران جدیدی</b> است که تاکنون هیچ‌گونه اشتراکی در سیستم نداشته‌اند.\n"
            "شما در حال حاضر دارای حساب کاربری و اشتراک فعال در سیستم می‌باشید و نیازی به فعال‌سازی تست ندارید.\n\n"
        )
        if active_pin:
            text += (
                f"🔑 <b>کد اختصاصی اشتراک شما:</b>\n\n"
                f"👉  <code>{active_pin}</code>  👈\n\n"
                "👆 <b>(برای کپی کردن، کافیست یک‌بار روی کد بالا ضربه بزنید)</b>\n\n"
                f"🚀 <a href=\"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={active_pin}\"><b>کلیک کنید تا اپلیکیشن آسان وی‌پی‌ان خودکار باز و فعال شود</b></a>\n\n"
            )
        text += (
            "✦ ━━━━━━━━━━━━━━━━━ ✦\n"
            "جهت بررسی مشخصات، تمدید و یا افزایش حجم می‌توانید از گزینه‌های زیر استفاده فرمایید:"
        )
        kb_buttons = []
        if active_pin:
            kb_buttons.append([InlineKeyboardButton("🚀 اتصال و فعال‌سازی مستقیم در برنامه", url=f"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={active_pin}")])
        kb_buttons.append([InlineKeyboardButton("📊 استعلام وضعیت اشتراک من", callback_data="status_flow", style="success")])
        kb_buttons.append([InlineKeyboardButton("🔄 تمدید و افزایش حجم", callback_data="renew_flow", style="danger")])
        kb_buttons.append([InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home", style="primary")])
        kb = InlineKeyboardMarkup(kb_buttons)
        if query:
            await query.edit_message_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        elif update.message:
            await update.message.reply_text(text, reply_markup=kb, parse_mode=ParseMode.HTML)
        return

    # Eligible: Create 1GB 1day test plan on Cloudflare Worker (2 devices)
    loading_text = "⏳ در حال ساخت اشتراک تست رایگان ۱ روزه (۱ گیگابایت) در سرورها...\nلطفاً چند ثانیه شکیبا باشید."
    if query:
        msg = await query.edit_message_text(loading_text)
    else:
        msg = await update.message.reply_text(loading_text)

    worker_user = await worker.create_user(
        name="",
        days=1,
        traffic_gb=1,
        max_devices=2,
        telegram_id=user_id,
        is_test=True,
        source="telegram",
        idempotency_key=f"tg_test_{user_id}",
    )

    if not worker_user or not worker_user.get("pin"):
        error_text = (
            "⚠️ متأسفانه در ساخت اشتراک تست خطایی رخ داد.\n"
            "لطفاً لحظاتی دیگر مجدداً تلاش کنید یا با پشتیبانی در ارتباط باشید."
        )
        kb = InlineKeyboardMarkup([
            [InlineKeyboardButton("💬 پشتیبانی تلگرام", url=f"https://t.me/{support_username.lstrip('@')}", style="primary")],
            [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home", style="primary")]
        ])
        await msg.edit_text(error_text, reply_markup=kb, parse_mode=ParseMode.HTML)
        return

    pin = worker_user.get("pin")
    await db.record_test_claim(user_id, pin)
    logger.info(f"User {user_id} claimed 1-time free test PIN {pin}")

    success_text = (
        "🎉 <b>اشتراک تست رایگان شما با موفقیت فعال شد!</b> 🎁⚡\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        "🔑 <b>کد اختصاصی ۸ رقمی شما:</b>\n\n"
        f"👉  <code>{pin}</code>  👈\n\n"
        "👆 <b>برای کپی کردن، کافیست یک‌بار روی کد بالا ضربه بزنید.</b>\n\n"
        f"🚀 <a href=\"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={pin}\"><b>کلیک کنید تا اپلیکیشن آسان وی‌پی‌ان خودکار باز و فعال شود</b></a>\n\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n"
        "📦 <b>مشخصات پلن تست رایگان:</b>\n"
        "• <b>میزان حجم:</b> ۱ گیگابایت\n"
        "• <b>مدت زمان اعتبار:</b> ۲۴ ساعت (۱ روز کامل)\n"
        "• <b>ظرفیت مجاز:</b> ۲ گوشی همزمان (قفل سخت‌افزاری اختصاصی)\n"
        "• <b>پروتکل‌ها:</b> اتصال فوق‌سریع VLESS و Reality هوشمند ضد فیلتر\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        "📱 <b>راهنمای اتصال سریع:</b>\n"
        "۱. دکمه «اتصال و فعال‌سازی مستقیم در برنامه» زیر را لمس نمایید تا برنامه خودکار باز شود.\n"
        "۲. یا ابتدا نرم‌افزار <b>آسان وی‌پی‌ان (AsanVPN)</b> را از دکمه زیر دانلود و نصب فرمایید.\n"
        "۳. دکمه اتصال را لمس کنید و از اینترنت آزاد و بدون قطعی لذت ببرید! 🚀"
    )

    kb = InlineKeyboardMarkup([
        [InlineKeyboardButton("🚀 اتصال و فعال‌سازی مستقیم در برنامه", url=f"https://asanvpn-worker.hi-deploy.workers.dev/open?pin={pin}")],
        [InlineKeyboardButton("📥 دانلود مستقیم اپلیکیشن اندروید", callback_data="download_app_post", style="success")],
        [InlineKeyboardButton("📊 استعلام وضعیت این اشتراک", callback_data=f"status_view_pin:{pin}", style="primary")],
        [InlineKeyboardButton("🛒 خرید پلن‌های ویژه و پرحجم", callback_data="buy_new_plan", style="danger")],
        [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home", style="primary")]
    ])

    await msg.edit_text(success_text, reply_markup=kb, parse_mode=ParseMode.HTML)

# ----------------- DOWNLOAD APP GUIDE (ALL ARCHITECTURES) -----------------

def generate_download_qr(url: str) -> io.BytesIO:
    qr = qrcode.QRCode(
        version=None,
        error_correction=qrcode.constants.ERROR_CORRECT_M,
        box_size=10,
        border=2,
    )
    qr.add_data(url)
    qr.make(fit=True)
    img = qr.make_image(fill_color="#0f172a", back_color="#ffffff")
    bio = io.BytesIO()
    bio.name = "asanvpn_download_qr.png"
    img.save(bio, "PNG")
    bio.seek(0)
    return bio

async def send_download_info(update: Update, context: ContextTypes.DEFAULT_TYPE):
    is_query = hasattr(update, "callback_query") and update.callback_query is not None
    query = update.callback_query if is_query else None
    if query:
        await query.answer()

    support_username = await db.get_setting("support_username", "@Asanvpnsupport_bot")
    universal_apk_url = await db.get_setting("app_download_url", "https://asancloud.top/download")
    cdn_download_url = universal_apk_url or "https://asancloud.top/download"
    backup_download_url = "https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir/download"

    text = (
        "📱 <b>دانلود نرم‌افزار رسمی آسان وی‌پی‌ان (نسخه جدید v1.3.32)</b>\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        "✨ <b>طراحی سه‌بعدی لوکس با دو تم روشن و تاریک (Porcelain و Obsidian)</b>\n"
        "📦 <b>نسخه همگانی (Universal APK) — سازگار با ۱۰۰٪ دستگاه‌ها</b>\n\n"
        "🔹 <b>امکانات و قابلیت‌های نسخه جدید:</b>\n"
        "• <b>حالت اختصاصی تماس صوتی و کلاب‌هاوس (WebRTC/UDP):</b> انتقال بدون افت صدا در Clubhouse و تماس‌ها\n"
        "• <b>تست تاخیر واقعی (Real Delay):</b> سنجش دقیق پینگ سرورها قبل از برقراری ارتباط برای تضمین نهایت سرعت\n"
        "• <b>اتصال هوشمند آبشاری ۵ ثانیه‌ای:</b> تضمین پایداری بدون قطعی و سوئیچ خودکار بین سرورها\n"
        "• <b>تفکیک خودکار ترافیک ایران:</b> باز شدن پرسرعت و مستقیم بانک‌ها و برنامه‌های داخلی\n"
        "• <b>به‌روزرسانی خودکار داخلی:</b> دانلود و نصب نسخه‌های جدید مستقیماً از داخل اپلیکیشن بدون اسکن مجدد\n"
        "• <b>پشتیبانی از دیپ‌لینک:</b> باز شدن و فعال‌سازی خودکار برنامه با یک لمس\n\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n"
        "📷 <b>بارکد اختصاصی (QR Code):</b> با دوربین گوشی یا بارکدخوان بارکد بالا را اسکن کنید تا دانلود بلافاصله روی گوشی آغاز شود.\n\n"
        "👇 <b>یا از دکمه‌های پرسرعت زیر جهت دریافت مستقیم فایل نصبی استفاده فرمایید:</b>"
    )

    keyboard = InlineKeyboardMarkup([
        [
            InlineKeyboardButton("⚡ دانلود مستقیم نسخه جامع (Android Universal)", url=cdn_download_url, style="primary")
        ],
        [
            InlineKeyboardButton("🔄 لینک دانلود پشتیبان (Arvan Backup)", url=backup_download_url, style="primary")
        ],
        [
            InlineKeyboardButton("🛡️ راهنمای رفع اخطار اسکن در شیائومی و سامسونگ", callback_data="guide_install_scan", style="success")
        ],
        [
            InlineKeyboardButton("💬 راهنمایی و پشتیبانی", url=f"https://t.me/{support_username.lstrip('@')}", style="primary"),
            InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home", style="primary")
        ]
    ])

    target_chat_id = update.effective_chat.id

    try:
        qr_bio = generate_download_qr(cdn_download_url)
        if query and query.message:
            try:
                await query.message.delete()
            except Exception:
                pass
        await context.bot.send_photo(
            chat_id=target_chat_id,
            photo=qr_bio,
            caption=text,
            parse_mode=ParseMode.HTML,
            reply_markup=keyboard
        )
    except Exception as e:
        logger.error(f"Failed to send QR photo: {e}")
        if query:
            await query.edit_message_text(text, parse_mode=ParseMode.HTML, reply_markup=keyboard, disable_web_page_preview=True)
        elif update.message:
            await update.message.reply_text(text, parse_mode=ParseMode.HTML, reply_markup=keyboard, disable_web_page_preview=True)

async def guide_install_scan_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    if query:
        await query.answer()

    guide_text = (
        "🛡️ <b>راهنمای نصب آسان و رفع اخطار امنیتی در گوشی‌ها:</b>\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦\n\n"
        "هنگام نصب هر برنامه‌ای خارج از گوگل‌پلی، سیستم امنیتی گوشی‌ها به دلیل عدم وجود لایسنس استور، پیام بررسی یا اسکن نمایش می‌دهند که کاملاً طبیعی است:\n\n"
        "📱 <b>گوشی‌های شیائومی، پوکو و ردمی (Xiaomi / Poco / Redmi):</b>\n"
        "۱. در صفحه اسکن امنیتی (Security Scan)، چند ثانیه صبر فرمایید.\n"
        "۲. سپس دکمه <b>Install</b> (یا <b>نصب</b>) در پایین صفحه فعال می‌شود؛ آن را لمس نمایید.\n"
        "💡 <i>ترفند: با زدن آیکون چرخ‌دنده در بالای صفحه اسکن، می‌توانید گزینه Scan before installing را غیرفعال کنید.</i>\n\n"
        "📱 <b>گوشی‌های سامسونگ (Samsung One UI):</b>\n"
        "در صورت نمایش پیام مسدودکننده (Auto Blocker یا Play Protect):\n"
        "۱. روی گزینه <b>جزئیات بیشتر (More Details)</b> بزنید.\n"
        "۲. سپس گزینه <b>نصب در هر صورت (Install anyway)</b> را انتخاب نمایید.\n\n"
        "✨ <b>نکته مهم:</b>\n"
        "پس از یک‌بار نصب اولیه، تمامی نسخه‌های بعدی به صورت خودکار و امن از داخل خود اپلیکیشن آپدیت می‌شوند و دیگر با این صفحات مواجه نخواهید شد.\n\n"
        "✦ ━━━━━━━━━━━━━━━━━ ✦"
    )

    kb = InlineKeyboardMarkup([
        [InlineKeyboardButton("📥 بازگشت به لینک دانلود اپلیکیشن", callback_data="download_app_post", style="primary")],
        [InlineKeyboardButton("🔙 بازگشت به منوی اصلی", callback_data="back_to_home", style="primary")]
    ])

    if query and query.message:
        try:
            await query.message.reply_text(guide_text, parse_mode=ParseMode.HTML, reply_markup=kb)
        except Exception:
            await query.edit_message_caption(caption=guide_text, parse_mode=ParseMode.HTML, reply_markup=kb)

async def send_support_info(update: Update, context: ContextTypes.DEFAULT_TYPE):
    await tickets.show_support_hub(update, context)

# ----------------- MESSAGE ROUTER -----------------

def clean_persian_text(s: str) -> str:
    if not s:
        return ""
    # Normalize arabic chars
    s = s.replace("ي", "ی").replace("ك", "ک").replace("ة", "ه").replace("١", "1").replace("٢", "2").replace("٣", "3").replace("٤", "4").replace("٥", "5").replace("٦", "6").replace("٧", "7").replace("٨", "8").replace("٩", "9").replace("٠", "0")
    # Strip emojis and symbols
    s = re.sub(r'[\U00010000-\U0010ffff]', '', s)
    s = re.sub(r'[^\w\s]', '', s)
    return " ".join(s.split()).strip()

async def text_message_router(update: Update, context: ContextTypes.DEFAULT_TYPE):
    user_id = update.effective_user.id
    raw_text = (update.message.text or "").strip()

    # Check support ticket wizard states first (title / description / replies)
    if await tickets.handle_message_input(update, context):
        return

    # Check shop wizard states first (email activation / admin product search & price edits)
    if await shop.handle_text_input(update, context):
        return

    # Check admin wizards first
    if await handle_admin_text_inputs(update, context):
        return

    clean = clean_persian_text(raw_text)
    state = USER_STATES.get(user_id)

    # 0. Digital product shop (green button)
    if "فروشگاه" in clean or raw_text.startswith("/shop") or raw_text.lower() == "shop":
        USER_STATES.pop(user_id, None)
        await shop.show_shop_home(update, context, page=0)
        return

    # 1. Status / Subscription check
    if "وضعیت" in clean or "استعلام" in clean or raw_text.startswith("/status") or raw_text.lower() == "status":
        USER_STATES.pop(user_id, None)
        await show_user_status_flow(update, context)
        return

    # 2. Free test plan
    if "تست" in clean or raw_text.startswith("/test") or raw_text.lower() == "test":
        USER_STATES.pop(user_id, None)
        await claim_free_test_plan(update, context)
        return

    # 3. Download app
    if "دانلود" in clean or "اپلیکیشن" in clean or "برنامه" in clean or "نرم افزار" in clean or raw_text.startswith("/download") or raw_text.startswith("/app"):
        USER_STATES.pop(user_id, None)
        await send_download_info(update, context)
        return

    # 4. Buy new plan
    if "خرید" in clean or raw_text.startswith("/plans") or raw_text.startswith("/buy"):
        USER_STATES.pop(user_id, None)
        await show_plans_menu(update, context)
        return

    # 4.5 Charge / recharge another user's PIN (must come before generic "تمدید"/"شارژ" check)
    if "دیگری" in clean or "هدیه" in clean or raw_text.startswith("/charge") or raw_text.startswith("/gift"):
        USER_STATES.pop(user_id, None)
        await ask_charge_other_pin(update, context)
        return

    # 5. Renew / Extend
    if "تمدید" in clean or "شارژ" in clean or raw_text.startswith("/renew"):
        USER_STATES.pop(user_id, None)
        await ask_renew_pin(update, context)
        return

    # 6. Support
    if "پشتیبانی" in clean or "ارتباط" in clean or raw_text.startswith("/support"):
        USER_STATES.pop(user_id, None)
        await send_support_info(update, context)
        return

    # 7. Restart / Main menu
    if "شروع" in clean or "منو" in clean or "اصلی" in clean or raw_text.startswith("/start"):
        USER_STATES.pop(user_id, None)
        ADMIN_STATES.pop(user_id, None)
        await start_handler(update, context)
        return

    # 8. Admin panel
    if "مدیریت" in clean or raw_text.startswith("/admin"):
        if is_admin(user_id):
            USER_STATES.pop(user_id, None)
            ADMIN_STATES.pop(user_id, None)
            await show_admin_dashboard(update, context)
            return
        else:
            await update.message.reply_text(
                "⛔ دسترسی غیرمجاز: شما اجازه دسترسی به پنل مدیریت را ندارید.",
                reply_markup=get_main_keyboard(user_id)
            )
            return

    # 9. Handle numeric input (10-digit or 8-digit PIN; normalize Persian/Arabic digits first)
    persian_trans = str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789")
    norm_raw = raw_text.translate(persian_trans)
    digits_only = re.sub(r'[^0-9]', '', norm_raw)
    if len(digits_only) in (8, 10) and re.fullmatch(r'[\s\-\u200c0-9]+', norm_raw.strip()):
        if state in ("waiting_for_renew_pin", "waiting_for_gift_pin"):
            await handle_renew_pin_input(update, context, digits_only, is_gift_flow=(state == "waiting_for_gift_pin"))
            return
        else:
            await handle_status_pin_input(update, context, digits_only)
            return

    if state in ("waiting_for_renew_pin", "waiting_for_gift_pin"):
        await update.message.reply_text("⚠️ لطفاً یک کد ۱۰ رقمی (یا ۸ رقمی) معتبر ارسال نمایید.")
        return

    if state == "waiting_for_status_pin":
        await update.message.reply_text("⚠️ لطفاً یک کد ۱۰ رقمی (یا ۸ رقمی) معتبر ارسال نمایید.")
        return

    # Fallback
    await update.message.reply_text(
        "لطفاً از منوی زیر یکی از گزینه‌ها را انتخاب نمایید:",
        reply_markup=get_main_keyboard(user_id)
    )

# ----------------- PERIODIC JOBS (INVOICES & DAILY BACKUP) -----------------

async def auto_check_pending_invoices(context: ContextTypes.DEFAULT_TYPE):
    """Background job checking pending invoices."""
    try:
        pending_orders = await db.get_pending_orders(older_than_seconds=1800)
        for order in pending_orders:
            uid = order["hooshpay_uid"]
            if uid.startswith("ADMIN_"):
                continue
            verify_res = await hooshpay.verify_invoice(uid)
            paid_ok = bool(verify_res.get("success", True) and verify_res.get("paid", False))
            paid_amt = int((verify_res.get("data") or {}).get("amount") or verify_res.get("amount") or order.get("amount_toman") or 0)
            exp_amt = int(order.get("amount_toman") or 0)
            if paid_ok and (exp_amt <= 0 or paid_amt <= 0 or paid_amt >= exp_amt):
                tracking_code = (
                    verify_res.get("data", {}).get("tracking_code")
                    or verify_res.get("tracking_code")
                    or "HP-" + uid[-6:]
                )
                logger.info(f"Auto-checker detected paid order {uid} for user {order['telegram_id']}")
                await fulfill_paid_order(context, order, tracking_code)
    except Exception as e:
        logger.error(f"Error in auto_check_pending_invoices: {e}")

async def daily_backup_job(context: ContextTypes.DEFAULT_TYPE):
    """Dynamic background job uploading database snapshot to the backup channel according to admin settings."""
    try:
        auto_backup = await db.get_setting("auto_backup_enabled", "1")
        if auto_backup != "1":
            return

        channel_id = await db.get_setting("backup_channel_id", "-1004389472709")
        interval_hours = int(await db.get_setting("auto_backup_interval_hours", "24"))
        last_backup_ts = int(await db.get_setting("last_backup_time", "0"))

        now = int(time.time())
        if now - last_backup_ts >= (interval_hours * 3600):
            logger.info(f"Executing scheduled backup (Interval: {interval_hours}h) to channel {channel_id}...")
            success = await backup_mgr.perform_backup_and_send(context.bot, channel_id, db=db, worker=worker)
            if success:
                logger.info("Scheduled backup uploaded successfully to channel.")
            else:
                logger.warning("Scheduled backup failed to upload.")
    except Exception as e:
        logger.exception(f"Exception during scheduled backup job: {e}")

# ----------------- MAIN APP INITIALIZATION -----------------

async def setup_bot_commands(application: Application):
    """Sets bot commands and persistent Menu Button in Telegram input box."""
    user_commands = [
        BotCommand("start", "🚀 منوی اصلی و شروع مجدد (Restart)"),
        BotCommand("shop", "🛍 فروشگاه اکانت و API"),
        BotCommand("plans", "🛒 خرید اشتراک جدید"),
        BotCommand("test", "🎁 دریافت اشتراک تست رایگان (۱ روزه)"),
        BotCommand("renew", "🔄 تمدید و شارژ اشتراک"),
        BotCommand("charge", "🎁 شارژ اشتراک دیگری"),
        BotCommand("status", "📊 استعلام وضعیت اشتراک من"),
        BotCommand("download", "📥 دانلود نرم‌افزار اندروید"),
        BotCommand("support", "💬 پشتیبانی ۲۴ ساعته")
    ]
    try:
        await application.bot.set_my_commands(user_commands, scope=BotCommandScopeDefault())
        await application.bot.set_my_commands(user_commands, scope=BotCommandScopeDefault(), language_code="fa")
    except Exception as e:
        logger.error(f"Failed to set default bot commands: {e}")

    admin_commands = [
        BotCommand("start", "🚀 منوی اصلی و شروع مجدد (Restart)"),
        BotCommand("admin", "⚙️ پنل مدیریت هوشمند ربات"),
        BotCommand("shop", "🛍 فروشگاه اکانت و API"),
        BotCommand("delpin", "🗑 حذف و ابطال اشتراک کاربر"),
        BotCommand("plans", "🛒 خرید اشتراک جدید"),
        BotCommand("test", "🎁 دریافت اشتراک تست رایگان (۱ روزه)"),
        BotCommand("renew", "🔄 تمدید و شارژ اشتراک"),
        BotCommand("charge", "🎁 شارژ اشتراک دیگری"),
        BotCommand("status", "📊 استعلام وضعیت اشتراک من"),
        BotCommand("download", "📥 دانلود نرم‌افزار اندروید"),
        BotCommand("support", "💬 پشتیبانی ۲۴ ساعته")
    ]
    for aid in db.get_admin_ids():
        try:
            await application.bot.set_my_commands(admin_commands, scope=BotCommandScopeChat(chat_id=aid))
            await application.bot.set_my_commands(admin_commands, scope=BotCommandScopeChat(chat_id=aid), language_code="fa")
        except Exception:
            pass

    try:
        await application.bot.set_chat_menu_button(menu_button=MenuButtonCommands())
        for aid in db.get_admin_ids():
            try:
                await application.bot.set_chat_menu_button(chat_id=aid, menu_button=MenuButtonCommands())
            except Exception:
                pass
        logger.info("Chat menu button activated successfully.")
    except Exception as e:
        logger.error(f"Failed to set chat menu button: {e}")

async def back_to_home_callback(update: Update, context: ContextTypes.DEFAULT_TYPE):
    query = update.callback_query
    await query.answer()
    ui_style = await db.get_setting("ui_menu_style", "inline")
    if ui_style == "inline":
        await send_inline_main_menu(update, context, edit=True)
    else:
        await start_handler(update, context)

def build_app() -> Application:
    if not BOT_TOKEN:
        logger.warning("BOT_TOKEN is not configured! Please provide BOT_TOKEN in .env.")

    app = Application.builder().token(BOT_TOKEN or "DUMMY_TOKEN").post_init(setup_bot_commands).build()

    # Handlers
    app.add_handler(CommandHandler("start", start_handler))
    app.add_handler(CommandHandler("admin", show_admin_dashboard))
    app.add_handler(CommandHandler("delpin", admin_delpin_command))
    app.add_handler(CommandHandler("removesub", admin_delpin_command))
    app.add_handler(CommandHandler("settings", show_admin_dashboard))
    app.add_handler(CommandHandler("plans", show_plans_menu))
    app.add_handler(CommandHandler("shop", shop.show_shop_home))
    app.add_handler(CommandHandler("test", claim_free_test_plan))
    app.add_handler(CommandHandler("renew", ask_renew_pin))
    app.add_handler(CommandHandler(["charge", "gift"], ask_charge_other_pin))
    app.add_handler(CommandHandler("status", show_user_status_flow))
    app.add_handler(CommandHandler("support", send_support_info))
    app.add_handler(CommandHandler("download", send_download_info))

    # User callbacks
    app.add_handler(CallbackQueryHandler(show_plans_menu, pattern=r"^buy_new_plan$"))
    app.add_handler(CallbackQueryHandler(show_volume_tiers_callback, pattern=r"^buy_model:volume$"))
    app.add_handler(CallbackQueryHandler(show_tier_plans_callback, pattern=r"^buy_tier:(normal|vip)$"))
    app.add_handler(CallbackQueryHandler(claim_free_test_plan, pattern=r"^claim_free_test$"))
    app.add_handler(CallbackQueryHandler(send_download_info, pattern=r"^download_app_post$"))
    app.add_handler(CallbackQueryHandler(guide_install_scan_callback, pattern=r"^guide_install_scan$"))
    app.add_handler(CallbackQueryHandler(ask_renew_pin, pattern=r"^renew_flow$"))
    app.add_handler(CallbackQueryHandler(show_user_status_flow, pattern=r"^status_flow$"))
    app.add_handler(CallbackQueryHandler(status_manual_input_callback, pattern=r"^status_manual_input$"))
    app.add_handler(CallbackQueryHandler(status_view_pin_callback, pattern=r"^status_view_pin:"))
    app.add_handler(CallbackQueryHandler(renew_manual_input_callback, pattern=r"^renew_manual_input$"))
    app.add_handler(CallbackQueryHandler(charge_other_flow_callback, pattern=r"^charge_other_flow$"))
    app.add_handler(CallbackQueryHandler(choose_plan_action_callback, pattern=r"^choose_plan_action:"))
    app.add_handler(CallbackQueryHandler(plan_selected_callback, pattern=r"^buy_plan:"))
    app.add_handler(CallbackQueryHandler(show_plans_menu, pattern=r"^back_to_plans$"))
    app.add_handler(CallbackQueryHandler(renew_option_callback, pattern=r"^renew_opt:"))
    app.add_handler(CallbackQueryHandler(gift_option_callback, pattern=r"^gift_opt:"))
    app.add_handler(CallbackQueryHandler(verify_order_callback, pattern=r"^verify_order:"))
    app.add_handler(CallbackQueryHandler(back_to_home_callback, pattern=r"^back_to_home$"))
    app.add_handler(CallbackQueryHandler(lambda u, c: u.callback_query.message.delete(), pattern=r"^cancel_order$"))

    # Direct renewal callback from status card
    async def renew_direct(update: Update, context: ContextTypes.DEFAULT_TYPE):
        q = update.callback_query
        await q.answer()
        pin = q.data.split(":")[1]
        await handle_renew_pin_input(q, context, pin)
    app.add_handler(CallbackQueryHandler(renew_direct, pattern=r"^renew_pin_direct:"))

    # Shop callbacks (customer + admin)
    app.add_handler(CallbackQueryHandler(shop.callback_router, pattern=r"^shop_"))

    # Support ticket callbacks (customer + admin)
    app.add_handler(CallbackQueryHandler(tickets.callback_router, pattern=r"^sup_"))

    # Admin callbacks
    app.add_handler(CallbackQueryHandler(admin_callback_router, pattern=r"^(admin_|toggle_|set_backup_|prio_|test_pnl|pnl_)"))

    # Photo messages (for support ticket attachments & admin photo replies)
    app.add_handler(MessageHandler(filters.PHOTO, tickets.handle_message_input))

    # Plain text messages
    app.add_handler(MessageHandler(filters.TEXT & ~filters.COMMAND, text_message_router))

    # Job queue
    if app.job_queue:
        # Check pending invoices every 25 seconds
        app.job_queue.run_repeating(auto_check_pending_invoices, interval=25.0, first=10.0)
        # Check backup schedule every 10 minutes (600 seconds)
        app.job_queue.run_repeating(daily_backup_job, interval=600.0, first=30.0)
        # Digital shop jobs: pending HooshPay verification, email-activation polling, catalog stock refresh
        app.job_queue.run_repeating(shop.auto_check_pending_invoices, interval=30.0, first=20.0)
        app.job_queue.run_repeating(shop.auto_poll_activations, interval=120.0, first=45.0)
        app.job_queue.run_repeating(shop.auto_refresh_catalog, interval=1800.0, first=60.0)
        # Renewal reminders: <=1 day left or <=1 GB left (deduplicated per cycle)
        app.job_queue.run_repeating(reminders.check_and_send_reminders, interval=1800.0, first=90.0)

    return app

if __name__ == "__main__":
    async def main():
        await db.init_db()
        app = build_app()
        logger.info("Starting AsanVPN Telegram Sales & Renewal Bot...")
        await app.initialize()
        await setup_bot_commands(app)
        await app.start()
        await app.updater.start_polling(drop_pending_updates=True)
        while True:
            await asyncio.sleep(3600)

    try:
        asyncio.run(main())
    except (KeyboardInterrupt, SystemExit):
        logger.info("Bot stopped.")
