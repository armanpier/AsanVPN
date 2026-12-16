# 🚀 راهنمای جامع استقرار AsanVPN

این راهنما مراحل راه‌اندازی بخش‌های زیر را پوشش می‌دهد:
1. **واسط ابری (Cloudflare Worker / Arvan Edge / VPS API)**
2. **ربات فروش و مدیریت تلگرام**
3. **اپلیکیشن کلاینت اندروید**

---

## ۱. استقرار سرور واسط (Cloudflare Worker)

### پیش‌نیازها:
- حساب کاربری [Cloudflare](https://dash.cloudflare.com)
- Node.js (نسخه ۱۸ یا بالاتر)

### مراحل اجرا:
```bash
cd backend/worker

# نصب وابستگی‌ها و Wrangler CLI
npm install

# احراز هویت در کلودفلر
npx wrangler login

# ساخت فضای ذخیره‌سازی KV برای کاربران
npx wrangler kv:namespace create VPN_USERS
```

شناسه `id` دریافت‌شده را در فایل `wrangler.toml` قرار دهید:
```toml
[[kv_namespaces]]
binding = "VPN_USERS"
id = "YOUR_ACTUAL_KV_NAMESPACE_ID"
```

تنظیم توکن امنیتی ادمین:
```bash
npx wrangler secret put ADMIN_TOKEN
# توکن محرمانه خود را وارد کنید
```

استقرار ورکر:
```bash
npx wrangler deploy
```

آدرس ورکر شما به شکل زیر فعال خواهد شد:
`https://asanvpn-worker.<your-subdomain>.workers.dev`

*(نکته: می‌توانید از بخش Custom Domains در داشبورد کلودفلر دامنه اختصاصی متصل کنید.)*

---

## ۲. راه‌اندازی ربات فروش و مدیریت تلگرام

### پیش‌نیازها:
- پایتون ۳.۱۰ یا بالاتر
- توکن ربات تلگرام از [@BotFather](https://t.me/BotFather)

### پیکربندی:
```bash
cd backend/telegram-bot
pip install -r requirements.txt
cp .env.example .env
```

فایل `.env` را با اطلاعات خود ویرایش کنید:
```env
TELEGRAM_BOT_TOKEN="123456789:ABCdefGHIjklMNOpqrsTUVwxyz"
ADMIN_CHAT_IDS="YOUR_TELEGRAM_USER_ID"
WORKER_URL="http://127.0.0.1:80"
ADMIN_TOKEN="YOUR_SECURE_ADMIN_TOKEN"
```

### اجرای ربات:
```bash
python main.py
```
پس از اجرا، ربات از طریق منوهای دکمه‌ای از خرید اشتراک‌های **عادی** و **VIP**، تمدید اشتراک، تست رایگان، پرداخت و پنل ادمین (شامل تغییر قیمت هر گیگابایت برای هر دو سطح) پشتیبانی می‌کند.

---

## ۳. بیلد و تنظیم اپلیکیشن اندروید

اپلیکیشن اندروید با **Kotlin + Jetpack Compose** ساخته شده و از اندروید ۷.۰ به بالا (API 24 تا 34) پشتیبانی می‌کند.

### تنظیم پروژه:
1. پوشه `android/` را در Android Studio باز کنید.
2. فایل `android/app/src/main/java/com/asanvpn/app/data/VpnRepository.kt` را بررسی کرده و آدرس سرورهای واسط (Endpoints) را در صورت نیاز به‌روزرسانی کنید.
3. بیلد نسخه نهایی (Release APK):
   - از منوی Android Studio: **Build -> Build Bundle(s) / APK(s) -> Build APK(s)**
   - یا از خط فرمان:
     ```bash
     cd android
     ./gradlew assembleRelease
     ```

### تست جریان کار کاربر:
1. یک پین ۸ رقمی در ربات تلگرام یا داشبورد وب بسازید.
2. فایل APK را برای کاربر ارسال کنید.
3. کاربر در اولین ورود پین ۸ رقمی خود را وارد می‌کند.
4. برنامه روی دستگاه کاربر قفل شده و دکمه بزرگ **اتصال** آماده استفاده است.
