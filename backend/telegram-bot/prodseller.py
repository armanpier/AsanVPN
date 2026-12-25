import logging
import math
import re
import time
from typing import Optional
import httpx

from config import PRODSELLER_API_KEY, PRODSELLER_BASE_URL

logger = logging.getLogger("ProdSeller")

PERSIAN_ARABIC_DIGITS = str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789")


class ProdSellerError(Exception):
    def __init__(self, message: str, status_code: int = 0, user_message_fa: str = ""):
        super().__init__(message)
        self.status_code = status_code
        self.user_message_fa = user_message_fa or "خطا در ارتباط با تامین‌کننده محصول. لطفاً کمی بعد دوباره تلاش کنید."


class ProdSellerAuthError(ProdSellerError):
    pass


class ProdSellerInsufficientBalanceError(ProdSellerError):
    pass


class ProdSellerOutOfStockError(ProdSellerError):
    pass


class ProdSellerBadRequestError(ProdSellerError):
    pass


class ProdSellerNotFoundError(ProdSellerError):
    pass


class ProdSellerRateLimitError(ProdSellerError):
    pass


def compute_sell_price_toman(
    cost_usd: float,
    usdt_rate: int,
    markup_pct: float = 100.0,
    round_to: int = 1000,
    min_profit_toman: int = 0,
    custom_price_toman: Optional[int] = None,
) -> dict:
    """
    Computes live cost, final Toman selling price, and profit margin.
    If `custom_price_toman` is set (> 0), it is used directly.
    Otherwise: cost_toman * (1 + markup_pct / 100), rounded UP to `round_to`,
    and floored at `cost_toman + min_profit_toman`.
    """
    safe_cost_usd = max(0.0, float(cost_usd or 0.0))
    safe_rate = max(1, int(usdt_rate or 290500))
    cost_toman = int(math.ceil(safe_cost_usd * safe_rate))

    if custom_price_toman is not None and int(custom_price_toman) > 0:
        sell_toman = int(custom_price_toman)
    else:
        raw_sell = safe_cost_usd * safe_rate * (1.0 + float(markup_pct) / 100.0)
        step = max(1, int(round_to or 1000))
        sell_toman = int(math.ceil(raw_sell / step) * step)
        floor_sell = cost_toman + max(0, int(min_profit_toman or 0))
        if sell_toman < floor_sell:
            sell_toman = int(math.ceil(floor_sell / step) * step)

    profit_toman = sell_toman - cost_toman
    return {
        "cost_usd": round(safe_cost_usd, 4),
        "cost_toman": cost_toman,
        "sell_toman": sell_toman,
        "profit_toman": profit_toman,
    }


def _parse_arzdigital_toman_html(html: str) -> Optional[int]:
    """Extracts the live USDT->Toman price from arzdigital.com/coins/tether/ HTML."""
    if not html:
        return None
    patterns = [
        r'pulser-toman-tether[^>]*>\s*<span[^>]*class="arz-irt-price"[^>]*>\s*<span[^>]*>([0-9۰-۹٠-٩,٬]+)</span>',
        r'pulser-toman-tether[\s\S]{0,200}?<span[^>]*dir="auto"[^>]*>([0-9۰-۹٠-٩,٬]+)</span>',
    ]
    for pat in patterns:
        m = re.search(pat, html, re.I)
        if m:
            raw = m.group(1).translate(PERSIAN_ARABIC_DIGITS)
            digits = re.sub(r"[^0-9]", "", raw)
            if digits.isdigit():
                val = int(digits)
                if 30_000 <= val <= 2_000_000:
                    return val
    return None


async def fetch_arzdigital_usdt_toman(timeout: float = 12.0) -> Optional[int]:
    """Fetches live Tether (USDT) price in Iranian Toman from arzdigital.com."""
    try:
        async with httpx.AsyncClient(
            timeout=timeout,
            headers={"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/124.0"},
            follow_redirects=True,
        ) as client:
            resp = await client.get("https://arzdigital.com/coins/tether/")
            if resp.status_code != 200:
                logger.warning(f"[ArzDigital] Unexpected status {resp.status_code}")
                return None
            rate = _parse_arzdigital_toman_html(resp.text)
            if rate:
                logger.info(f"[ArzDigital] Live USDT rate: {rate:,} Toman")
            return rate
    except Exception as e:
        logger.warning(f"[ArzDigital] Failed fetching live USDT rate: {e}")
        return None


class ProdSellerClient:
    """Async client for ProdSeller Public API v1 (https://prodseller.com/api-docs/)."""

    def __init__(
        self,
        api_key: Optional[str] = None,
        base_url: Optional[str] = None,
        cache_ttl_sec: int = 300,
    ):
        self.api_key = (api_key if api_key is not None else PRODSELLER_API_KEY).strip()
        self.base_url = (base_url or PRODSELLER_BASE_URL).rstrip("/")
        self.cache_ttl_sec = max(30, int(cache_ttl_sec))
        self._products_cache: list = []
        self._products_cache_at: float = 0.0

    @property
    def is_configured(self) -> bool:
        return bool(self.api_key)

    def _headers(self, idempotency_key: Optional[str] = None) -> dict:
        headers = {
            "X-API-Key": self.api_key,
            "Accept": "application/json",
            "Content-Type": "application/json",
            "User-Agent": "AsanVPN-ShopBot/1.0",
        }
        if idempotency_key:
            headers["Idempotency-Key"] = str(idempotency_key)[:100]
        return headers

    def _raise_for_status(self, resp: httpx.Response):
        if 200 <= resp.status_code < 300:
            return
        err_msg = ""
        try:
            data = resp.json()
            err_msg = str(data.get("error") or data.get("message") or "")
        except Exception:
            err_msg = (resp.text or "")[:200]
        code = resp.status_code
        if code == 401:
            raise ProdSellerAuthError(
                err_msg or "Unauthorized",
                code,
                "کلید API فروشگاه نامعتبر یا غیرفعال است.",
            )
        if code == 402:
            raise ProdSellerInsufficientBalanceError(
                err_msg or "Insufficient balance",
                code,
                "موجودی ارزی فروشگاه کافی نیست. این سفارش برای بررسی به مدیر ارجاع داده شد.",
            )
        if code == 409:
            raise ProdSellerOutOfStockError(
                err_msg or "Out of stock",
                code,
                "موجودی این محصول در لحظه خرید به پایان رسید.",
            )
        if code == 404:
            raise ProdSellerNotFoundError(
                err_msg or "Not found",
                code,
                "محصول یا سفارش مورد نظر یافت نشد.",
            )
        if code == 400:
            raise ProdSellerBadRequestError(
                err_msg or "Bad request",
                code,
                f"اطلاعات سفارش ناقص است ({err_msg or '400'}).",
            )
        if code == 429:
            raise ProdSellerRateLimitError(
                err_msg or "Rate limit exceeded",
                code,
                "تعداد درخواست‌ها موقتاً زیاد است. لطفاً چند دقیقه دیگر تلاش کنید.",
            )
        raise ProdSellerError(err_msg or f"HTTP {code}", code)

    async def _request(
        self,
        method: str,
        path: str,
        json_body: Optional[dict] = None,
        params: Optional[dict] = None,
        idempotency_key: Optional[str] = None,
        timeout: float = 15.0,
    ) -> dict:
        if not self.is_configured:
            raise ProdSellerAuthError(
                "PRODSELLER_API_KEY not configured",
                401,
                "فروشگاه هنوز به کلید API متصل نشده است.",
            )
        url = f"{self.base_url}{path}"
        async with httpx.AsyncClient(timeout=timeout) as client:
            resp = await client.request(
                method,
                url,
                headers=self._headers(idempotency_key=idempotency_key),
                json=json_body,
                params=params,
            )
            self._raise_for_status(resp)
            return resp.json()

    async def get_balance(self) -> dict:
        """Returns {telegramId, username, balance, membership}."""
        return await self._request("GET", "/balance")

    async def list_products(self, force_refresh: bool = False) -> list:
        """Returns list of active products (5-min in-memory cache)."""
        now = time.time()
        if not force_refresh and self._products_cache and (now - self._products_cache_at) < self.cache_ttl_sec:
            return list(self._products_cache)
        data = await self._request("GET", "/products")
        products = data.get("products") if isinstance(data, dict) else []
        if not isinstance(products, list):
            products = []
        self._products_cache = products
        self._products_cache_at = now
        return list(products)

    async def get_product(self, product_id: str) -> dict:
        """Fetches fresh single-product details (live stock & price)."""
        return await self._request("GET", f"/products/{product_id}")

    async def create_order(
        self,
        product_id: str,
        quantity: int = 1,
        email: Optional[str] = None,
        emails: Optional[list] = None,
        idempotency_key: Optional[str] = None,
    ) -> dict:
        """Creates an order deducted from the ProdSeller USDT balance."""
        payload: dict = {"productId": product_id, "quantity": int(quantity)}
        if emails:
            payload["emails"] = [str(e).strip() for e in emails]
        elif email:
            payload["email"] = str(email).strip()
        return await self._request(
            "POST",
            "/orders",
            json_body=payload,
            idempotency_key=idempotency_key,
            timeout=25.0,
        )

    async def get_order(self, order_id: str) -> dict:
        """Fetches order status & deliveredKey(s)."""
        return await self._request("GET", f"/orders/{order_id}")

    async def list_orders(self, page: int = 1, limit: int = 50, status: Optional[str] = None) -> dict:
        params = {"page": int(page), "limit": min(200, int(limit))}
        if status:
            params["status"] = status
        return await self._request("GET", "/orders", params=params)
