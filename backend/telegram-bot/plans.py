"""
Subscription and Renewal Plans for AsanVPN
Default rates:
- Normal: 5,000 Toman/GB (10GB=50T, 20GB=100T, 30GB=150T, 40GB=200T)
- VIP:    7,000 Toman/GB (10GB=70T, 20GB=140T, 30GB=210T, 40GB=280T)
"""

DEFAULT_PLANS_DICT = {
    "plan_10g": {
        "id": "plan_10g",
        "title": "۱۰ گیگابایت (۱ ماهه)",
        "days": 30,
        "traffic_gb": 10,
        "max_devices": 2,
        "price_toman": 50000,
        "tier": "normal",
        "description": "۳۰ روز اعتبار | ۱۰ گیگابایت ترافیک | ۲ دستگاه همزمان (۲ کاربر)"
    },
    "plan_20g": {
        "id": "plan_20g",
        "title": "۲۰ گیگابایت (۱ ماهه)",
        "days": 30,
        "traffic_gb": 20,
        "max_devices": 2,
        "price_toman": 100000,
        "tier": "normal",
        "description": "۳۰ روز اعتبار | ۲۰ گیگابایت ترافیک | ۲ دستگاه همزمان (۲ کاربر)"
    },
    "plan_30g": {
        "id": "plan_30g",
        "title": "۳۰ گیگابایت (۱ ماهه)",
        "days": 30,
        "traffic_gb": 30,
        "max_devices": 2,
        "price_toman": 150000,
        "tier": "normal",
        "description": "۳۰ روز اعتبار | ۳۰ گیگابایت ترافیک | ۲ دستگاه همزمان (۲ کاربر)"
    },
    "plan_40g": {
        "id": "plan_40g",
        "title": "۴۰ گیگابایت (۱ ماهه)",
        "days": 30,
        "traffic_gb": 40,
        "max_devices": 2,
        "price_toman": 200000,
        "tier": "normal",
        "description": "۳۰ روز اعتبار | ۴۰ گیگابایت ترافیک | ۲ دستگاه همزمان (۲ کاربر)"
    },
    "plan_vip_10g": {
        "id": "plan_vip_10g",
        "title": "۱۰ گیگابایت VIP (۱ ماهه)",
        "days": 30,
        "traffic_gb": 10,
        "max_devices": 2,
        "price_toman": 70000,
        "tier": "vip",
        "description": "۳۰ روز اعتبار | ۱۰ گیگابایت ترافیک VIP | ۲ دستگاه همزمان"
    },
    "plan_vip_20g": {
        "id": "plan_vip_20g",
        "title": "۲۰ گیگابایت VIP (۱ ماهه)",
        "days": 30,
        "traffic_gb": 20,
        "max_devices": 2,
        "price_toman": 140000,
        "tier": "vip",
        "description": "۳۰ روز اعتبار | ۲۰ گیگابایت ترافیک VIP | ۲ دستگاه همزمان"
    },
    "plan_vip_30g": {
        "id": "plan_vip_30g",
        "title": "۳۰ گیگابایت VIP (۱ ماهه)",
        "days": 30,
        "traffic_gb": 30,
        "max_devices": 2,
        "price_toman": 210000,
        "tier": "vip",
        "description": "۳۰ روز اعتبار | ۳۰ گیگابایت ترافیک VIP | ۲ دستگاه همزمان"
    },
    "plan_vip_40g": {
        "id": "plan_vip_40g",
        "title": "۴۰ گیگابایت VIP (۱ ماهه)",
        "days": 30,
        "traffic_gb": 40,
        "max_devices": 2,
        "price_toman": 280000,
        "tier": "vip",
        "description": "۳۰ روز اعتبار | ۴۰ گیگابایت ترافیک VIP | ۲ دستگاه همزمان"
    },
    "plan_unlimited_2u": {
        "id": "plan_unlimited_2u",
        "title": "نامحدود دو کاربره (۱ ماهه)",
        "days": 30,
        "traffic_gb": 0,
        "max_devices": 2,
        "price_toman": 350000,
        "tier": "unlimited",
        "description": "۳۰ روز اعتبار | ترافیک نامحدود | ۲ دستگاه همزمان (۲ کاربر)"
    }
}

RENEWAL_OPTIONS = {
    "renew_10g": {
        "id": "renew_10g",
        "title": "تمدید ۱۰ گیگابایت (۱ ماهه)",
        "days": 30,
        "traffic_gb": 10,
        "price_toman": 50000,
        "description": "افزایش ۳۰ روز اعتبار و ۱۰ گیگ حجم"
    },
    "renew_20g": {
        "id": "renew_20g",
        "title": "تمدید ۲۰ گیگابایت (۱ ماهه)",
        "days": 30,
        "traffic_gb": 20,
        "price_toman": 100000,
        "description": "افزایش ۳۰ روز اعتبار و ۲۰ گیگ حجم"
    },
    "renew_30g": {
        "id": "renew_30g",
        "title": "تمدید ۳۰ گیگابایت (۱ ماهه)",
        "days": 30,
        "traffic_gb": 30,
        "price_toman": 150000,
        "description": "افزایش ۳۰ روز اعتبار و ۳۰ گیگ حجم"
    },
    "renew_40g": {
        "id": "renew_40g",
        "title": "تمدید ۴۰ گیگابایت (۱ ماهه)",
        "days": 30,
        "traffic_gb": 40,
        "price_toman": 200000,
        "description": "افزایش ۳۰ روز اعتبار و ۴۰ گیگ حجم"
    }
}
