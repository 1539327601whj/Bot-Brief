# -*- coding: utf-8 -*-
"""
ETF 市场数据简报脚本
用于汇总沪深300ETF、纳指100ETF与标普500ETF的行情、估值、来源和数据风险。
"""

import calendar
import json
import math
import os
import re
import sys
import time
from bisect import bisect_left, bisect_right, insort
from datetime import date, datetime, timezone, timedelta
from typing import Any, Literal, Optional, TypedDict

import requests
from requests.adapters import HTTPAdapter
from urllib3.util.retry import Retry

_SCRIPTS_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

from etf_allocation_analyst import analyze_snapshot

from logging_setup import setup_logging  # noqa: E402

logger = setup_logging(__name__)

BEIJING_TZ = timezone(timedelta(hours=8))

ETF_LIST = [
    {
        "name": "沪深300ETF 华泰柏瑞",
        "code": "510300",
        "eastmoney_secid": "1.510300",
        "sina_code": "sh510300",
        "index_name": "沪深300指数",
        "valuation_index_code": "SH000300",
        # 口径来源写死在这里：中证官网自算滚动分位。见 stock_screening_rules.md §5.3
        "valuation_source": "csindex",
        "csindex_code": "000300",
        "valuation_env_prefix": "CSI300",
        "percentile_method": "CSI_PE_TTM_ROLLING_10Y",
        "qdii": False,
    },
    {
        "name": "纳指100ETF 国泰",
        "code": "513100",
        "eastmoney_secid": "1.513100",
        "sina_code": "sh513100",
        "index_name": "纳斯达克100指数",
        "valuation_index_code": "NDX",
        "valuation_source": "danjuan",
        "valuation_env_prefix": "NASDAQ100",
        "percentile_method": "DANJUAN_PE_TTM_PROVIDER",
        "qdii": True,
    },
    {
        "name": "标普500ETF 博时",
        "code": "513500",
        "eastmoney_secid": "1.513500",
        "sina_code": "sh513500",
        "index_name": "标普500指数",
        "valuation_index_code": "SP500",
        "valuation_source": "danjuan",
        "valuation_env_prefix": "SP500",
        "percentile_method": "DANJUAN_PE_TTM_PROVIDER",
        "qdii": True,
    },
]


def etf_is_qdii(etf: dict[str, Any]) -> bool:
    return bool(etf.get("qdii")) or etf.get("code") in {"513100", "513500"}

A_SHARE_PICK_COUNT = 2
# 取「按成交额降序的前 N 只」。这是 A 股候选这一路的**口径**，不是随便一个页大小：
# 新浪这条链路必须与它保持一致，见 fetch_a_share_candidate_pool 的说明。
A_SHARE_PAGE_SIZE = 100
A_SHARE_SINA_HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    ),
    "Referer": "https://vip.stock.finance.sina.com.cn/",
    "Accept": "application/json, text/javascript, */*;q=0.01",
}
A_SHARE_MIN_AMOUNT = 300000000
A_SHARE_MIN_MARKET_CAP = 10000000000
A_SHARE_MAX_ABS_PCT_CHANGE = 6
A_SHARE_BANNED_NAME_KEYWORDS = ("ST", "*ST", "退")
A_SHARE_SINA_MARKET_CAP_UNIT = 10000
CSI300_PE_WINDOW_YEARS = 10
CURRENT_VALUATION_MAX_STALENESS_DAYS = 15
VALUATION_ARCHIVE_URL = "https://raw.githubusercontent.com/caibingcheng/djeva/master/json/{date}.json"
CSI_PE_TTM_ROLLING_10Y = "CSI_PE_TTM_ROLLING_10Y"
DANJUAN_PE_TTM_PROVIDER = "DANJUAN_PE_TTM_PROVIDER"
# 估值口径来源。**每个指数只钉一个**：两个源在中证500 上差 22%、科创50 上差 75%，
# 同一个指数换来换去会让分位跳变而页面上看不出来。见 stock_screening_rules.md §5.3。
VALUATION_SOURCE_CSINDEX = "csindex"
VALUATION_SOURCE_DANJUAN = "danjuan"
CSI_PE_SOURCE_LABEL = "中证指数官网PE(TTM)"
DANJUAN_PE_SOURCE_LABEL = "蛋卷基金指数估值"
PRICE_ADJUSTMENT_TYPE = "QFQ"
PRICE_HISTORY_LIMIT = 800
# 腾讯日线的两个入口。实测 `web.ifzq.gtimg.cn` 会对机房 IP 回 WAF 拦截页
# （HTML，不是 JSON），而 `proxy.finance.qq.com` 是同一套接口的另一个域名，
# 参数与返回结构完全一致（`qfqday` / `day`）。两个都试，不能因为一个域名
# 被拦就把整池 ETF 的日线判成「没有数据」。
TENCENT_KLINE_URLS = (
    "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get",
    "https://proxy.finance.qq.com/ifzqgtimg/appstock/app/fqkline/get",
)
PRICE_CACHE_QUERY_LIMIT = 1600
PRICE_INGEST_BATCH_SIZE = 250
VALUATION_HISTORY_LIMIT = 800
PRICE_MAX_STALENESS_DAYS = 15
PE_LOOKBACK_DAYS = 15
NAV_HISTORY_PAGES = 50
NAV_PAGE_SIZE = 50
NAV_HISTORY_LOOKBACK_DAYS = 365 * 3 + 90
UNADJUSTED_CLOSE_LIMIT = 1000
PREMIUM_HISTORY_STALENESS_DAYS = 15
PREMIUM_LONG_LOOKBACK_STALENESS_DAYS = 40
SIGNED_CHANGE_TOKEN = re.compile(
    r"(?<![.\d])((?:[↑↓]\s*)?(?:\+[\d.]+(?:%|pt|点)|-[\d.]+(?:%|pt|点)|0(?:\.00)?(?:%|pt|点)))(?!\d)"
)
EASTMONEY_FUND_HEADERS = {
    "User-Agent": "Mozilla/5.0",
    "Referer": "https://fundf10.eastmoney.com/",
}
RETRYABLE_STATUS_CODES = (408, 500, 502, 503, 504)
WECHAT_RETRYABLE_ERRCODES = (-1, 45009)


class AShareObservationResult(TypedDict):
    status: Literal["available", "empty", "provider_error"]
    items: list[dict[str, str]]
    source: str
    error: Optional[str]


import threading

_HTTP_SESSION_LOCAL = threading.local()
_HTTP_SESSION: Optional[requests.Session] = None
_JSON_UNSET = object()

_EASTMONEY_NO_RETRY_PREFIXES = (
    "https://push2.eastmoney.com/",
    "https://push2his.eastmoney.com/",
    "https://datacenter-web.eastmoney.com/",
    "https://api.fund.eastmoney.com/",
    "https://fundf10.eastmoney.com/",
    "https://search-api-web.eastmoney.com/",
    "https://np-anotice-stock.eastmoney.com/",
    "http://push2.eastmoney.com/",
    "http://push2his.eastmoney.com/",
    "http://datacenter-web.eastmoney.com/",
    "http://api.fund.eastmoney.com/",
    "http://fundf10.eastmoney.com/",
    "http://search-api-web.eastmoney.com/",
    "http://np-anotice-stock.eastmoney.com/",
)

DISCLAIMER = "数据说明：本报告汇总公开市场数据，仅用于核对数据、市场状态与风险；不同估值口径不可直接横向比较，不构成投资建议或买卖依据。"
ETF_REFRESH_MARKER = "<!-- ETF_DATA_REFRESH:IOPV -->"


def _redact_webhook_url(text: Any) -> str:
    return re.sub(r"([?&]key=)[^&\s'\"\\]+", r"\1***", str(text), flags=re.IGNORECASE)


def now_beijing() -> datetime:
    return datetime.now(BEIJING_TZ)


def build_http_session() -> requests.Session:
    session = requests.Session()
    # 国内行情/估值链路禁止继承本机代理（如 7890），避免开发环境请求失败。
    session.trust_env = False
    retry = Retry(
        total=2,
        connect=2,
        read=2,
        status=2,
        allowed_methods=frozenset(("GET",)),
        status_forcelist=RETRYABLE_STATUS_CODES,
        backoff_factor=0.25,
        raise_on_status=False,
        respect_retry_after_header=True,
    )
    adapter = HTTPAdapter(max_retries=retry)
    session.mount("https://", adapter)
    session.mount("http://", adapter)
    # 东财按 IP 限流，绝不自动重试；requests 按最长前缀匹配适配器。
    no_retry = HTTPAdapter(max_retries=0)
    for prefix in _EASTMONEY_NO_RETRY_PREFIXES:
        session.mount(prefix, no_retry)
    return session


def http_get(url: str, **kwargs: Any) -> requests.Response:
    """统一 GET（线程隔离 Session，默认关闭系统代理）；注入或 mock 本函数即可离线测试。"""
    session = getattr(_HTTP_SESSION_LOCAL, "session", None)
    if session is None:
        session = build_http_session()
        _HTTP_SESSION_LOCAL.session = session
    return session.get(url, **kwargs)


def http_post(url: str, **kwargs: Any) -> requests.Response:
    """统一 POST（复用 trust_env=False 隔离 Session，避免国内/本地回环入库被系统代理 7890 劫持）。"""
    session = getattr(_HTTP_SESSION_LOCAL, "session", None)
    if session is None:
        session = build_http_session()
        _HTTP_SESSION_LOCAL.session = session
    return session.post(url, **kwargs)


def finite_positive(value: Any, maximum: Optional[float] = None) -> Optional[float]:
    number = to_optional_float(value)
    if number is None or not math.isfinite(number) or number <= 0:
        return None
    if maximum is not None and number > maximum:
        return None
    return number


def parse_data_time(value: Any) -> Optional[datetime]:
    text = str(value or "").strip()
    if not text:
        return None
    try:
        parsed = datetime.fromisoformat(text.replace("Z", "+00:00"))
    except ValueError:
        try:
            parsed = datetime.strptime(text, "%Y-%m-%d %H:%M:%S")
        except ValueError:
            return None
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=BEIJING_TZ)
    return parsed.astimezone(BEIJING_TZ)


def validate_ohlc(open_price: Any, high: Any, low: Any, close: Any) -> bool:
    values = [finite_positive(value) for value in (open_price, high, low, close)]
    if any(value is None for value in values):
        return False
    open_value, high_value, low_value, close_value = values
    return low_value <= min(open_value, close_value) <= max(open_value, close_value) <= high_value


def validate_quote(quote: dict[str, Any], etf: dict[str, str]) -> dict[str, Any]:
    if str(quote.get("code") or "") != etf["code"]:
        raise RuntimeError(f"行情代码不匹配: {quote.get('code')} != {etf['code']}")
    latest = finite_positive(quote.get("latest_price"))
    previous_close = finite_positive(quote.get("previous_close"))
    data_time = parse_data_time(quote.get("data_time"))
    if latest is None or previous_close is None:
        raise RuntimeError("行情最新价或昨收不是有限正数")
    if data_time is None:
        raise RuntimeError("行情缺少可解析的真实时间戳")
    reference_time = now_beijing()
    if data_time > reference_time + timedelta(minutes=5):
        raise RuntimeError("行情时间戳位于未来")
    if (reference_time.date() - data_time.date()).days > PRICE_MAX_STALENESS_DAYS:
        raise RuntimeError("行情时间戳过旧")
    if not validate_ohlc(quote.get("open"), quote.get("high"), quote.get("low"), latest):
        raise RuntimeError("行情 OHLC 关系异常")
    quote["latest_price"] = latest
    quote["previous_close"] = previous_close
    quote["data_time"] = data_time.strftime("%Y-%m-%d %H:%M:%S")
    return quote


def detect_edition() -> str:
    manual = os.environ.get("EDITION", "evening").lower()
    if manual in ("evening", "market_watch_evening", "etf_evening", "auto"):
        return "market_watch_evening"
    if manual in ("morning", "market_watch_morning", "etf_morning"):
        raise RuntimeError("ETF 早间版已停用，仅生成工作日 18:00 日报")
    raise RuntimeError(f"不支持的 ETF 日报版本: {manual}")


def edition_label(edition: str) -> str:
    return "晚间版"


def to_optional_float(value: Any) -> Optional[float]:
    if value in (None, "", "-"):
        return None
    try:
        n = float(value)
        if n == -1:
            return None
        return n
    except (TypeError, ValueError):
        return None


def scaled(value: Any, divisor: float) -> Optional[float]:
    n = to_optional_float(value)
    return None if n is None else n / divisor


def fmt_number(value: Optional[float], digits: int = 3, suffix: str = "") -> str:
    if value is None:
        return "不可确认"
    return f"{value:.{digits}f}{suffix}"


def fmt_price(value: Optional[float]) -> str:
    return "不可确认" if value is None else f"{value:.3f} 元"


def fetch_quote_from_eastmoney(etf: dict[str, str]) -> dict[str, Any]:
    url = "https://push2.eastmoney.com/api/qt/stock/get"
    params = {
        "secid": etf["eastmoney_secid"],
        "fields": "f43,f44,f45,f46,f47,f48,f57,f58,f60,f86,f169,f170",
    }
    resp = http_get(url, params=params, timeout=12, headers={"User-Agent": "Mozilla/5.0"})
    resp.raise_for_status()
    data = resp.json().get("data") or {}
    if not data:
        raise RuntimeError("东方财富未返回行情数据")

    ts = data.get("f86")
    data_time = None
    if ts:
        try:
            data_time = datetime.fromtimestamp(int(ts), BEIJING_TZ).strftime("%Y-%m-%d %H:%M:%S")
        except (TypeError, ValueError):
            data_time = str(ts)

    return validate_quote({
        "name": data.get("f58") or etf["name"],
        "code": str(data.get("f57") or ""),
        "latest_price": scaled(data.get("f43"), 1000),
        "change_amount": scaled(data.get("f169"), 1000),
        "pct_change": scaled(data.get("f170"), 100),
        "open": scaled(data.get("f46"), 1000),
        "high": scaled(data.get("f44"), 1000),
        "low": scaled(data.get("f45"), 1000),
        "previous_close": scaled(data.get("f60"), 1000),
        "volume": data.get("f47"),
        "amount": scaled(data.get("f48"), 1),
        "data_time": data_time,
        "source": "东方财富",
    }, etf)


def fetch_quote_from_sina(etf: dict[str, str]) -> dict[str, Any]:
    url = f"https://hq.sinajs.cn/list={etf['sina_code']}"
    headers = {"User-Agent": "Mozilla/5.0", "Referer": "https://finance.sina.com.cn/"}
    resp = http_get(url, timeout=12, headers=headers)
    resp.raise_for_status()
    text = resp.content.decode("gbk", errors="replace")
    match = re.search(r'var\s+hq_str_([a-z]{2}\d+)="(.*)";', text, re.IGNORECASE)
    if not match:
        raise RuntimeError("新浪未返回行情数据")
    if match.group(1).lower() != etf["sina_code"].lower():
        raise RuntimeError(f"新浪行情代码不匹配: {match.group(1)}")
    parts = match.group(2).split(",")
    if len(parts) < 32 or not parts[0]:
        raise RuntimeError("新浪行情格式异常")

    def to_float(i: int) -> Optional[float]:
        try:
            return float(parts[i])
        except (IndexError, ValueError):
            return None

    latest = to_float(3)
    previous_close = to_float(2)
    change_amount = latest - previous_close if latest is not None and previous_close else None
    pct_change = change_amount / previous_close * 100 if change_amount is not None and previous_close else None

    return validate_quote({
        "name": parts[0],
        "code": etf["code"],
        "latest_price": latest,
        "change_amount": change_amount,
        "pct_change": pct_change,
        "open": to_float(1),
        "high": to_float(4),
        "low": to_float(5),
        "previous_close": previous_close,
        "volume": to_float(8),
        "amount": to_float(9),
        "data_time": f"{parts[30]} {parts[31]}" if len(parts) > 31 else None,
        "source": "新浪财经",
    }, etf)


def fetch_etf_quote(etf: dict[str, str]) -> dict[str, Any]:
    errors = []
    for fetcher in (fetch_quote_from_eastmoney, fetch_quote_from_sina):
        try:
            quote = fetcher(etf)
            logger.info("  ✅ %s 行情来自 %s", etf['name'], quote['source'])
            return quote
        except Exception as e:
            errors.append(f"{getattr(fetcher, '__name__', '行情适配器')}: {e}")
            logger.warning("  ⚠️ %s 行情源失败: %s", etf['name'], e)
    raise RuntimeError(f"{etf['name']} 所有实时行情源均失败: {'; '.join(errors)}")


def normalize_daily_prices(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    today = now_beijing().date()
    by_date: dict[str, dict[str, Any]] = {}
    for item in items:
        trade_date = parse_iso_date(item.get("date") or item.get("tradeDate"))
        open_price = finite_positive(item.get("open"))
        close = finite_positive(item.get("close"))
        high = finite_positive(item.get("high"))
        low = finite_positive(item.get("low"))
        if trade_date is None or trade_date > today or not validate_ohlc(open_price, high, low, close):
            continue
        source = str(item.get("source") or "未知来源")
        adjustment = str(item.get("adjustmentType") or item.get("adjustment_type") or "").upper()
        if adjustment != PRICE_ADJUSTMENT_TYPE:
            continue
        by_date[trade_date.isoformat()] = {
            "date": trade_date.isoformat(),
            "open": open_price,
            "close": close,
            "high": high,
            "low": low,
            "source": source,
            "adjustmentType": PRICE_ADJUSTMENT_TYPE,
        }
    return [by_date[key] for key in sorted(by_date)][-PRICE_HISTORY_LIMIT:]


def fetch_etf_daily_prices_from_eastmoney(etf: dict[str, str]) -> list[dict[str, Any]]:
    resp = http_get(
        "https://push2his.eastmoney.com/api/qt/stock/kline/get",
        params={
            "secid": etf["eastmoney_secid"],
            "klt": 101,
            "fqt": 1,
            "lmt": PRICE_HISTORY_LIMIT,
            "end": "20500101",
            "fields1": "f1,f2,f3,f4,f5,f6",
            "fields2": "f51,f52,f53,f54,f55,f56",
        },
        timeout=(5, 15),
        headers={"User-Agent": "Mozilla/5.0"},
    )
    resp.raise_for_status()
    body = resp.json()
    data = body.get("data") or {}
    if str(data.get("code") or etf["code"]) != etf["code"]:
        raise RuntimeError("东方财富日线代码不匹配")
    raw_items = []
    for line in data.get("klines") or []:
        parts = line.split(",") if isinstance(line, str) else []
        if len(parts) >= 6:
            raw_items.append({
                "date": parts[0], "open": parts[1], "close": parts[2],
                "high": parts[3], "low": parts[4], "source": "东方财富前复权日线",
                "adjustmentType": PRICE_ADJUSTMENT_TYPE,
            })
    prices = normalize_daily_prices(raw_items)
    if len(prices) < 20 or not is_fresh_date(
        prices[-1]["date"], now_beijing().date(), PRICE_MAX_STALENESS_DAYS
    ):
        raise RuntimeError("东方财富 ETF 前复权日线数量不足或数据过旧")
    return prices


def _extract_tencent_rows(body: Any, code: str) -> list[Any]:
    """从腾讯日线响应里取行。带 `qfq` 参数时**没有复权事件的标的只给 `day`**。

    实测（2026-10-03，服务器直连腾讯，三种 fq 参数各打一次）：

    | 标的 | `,qfq` | `,hfq` | 空档 | 事实 |
    |---|---|---|---|---|
    | `sh512000` 券商ETF | `qfqday` 0.432… | `hfqday` 0.864… | `day` 0.864… | 有复权事件，三种各自不同 |
    | `sh512660` 军工ETF | `day` | `day` | `day` | 三串**逐字相同**，没有可复权的量 |
    | `sh512980` 传媒ETF | `day` | `day` | `day` | 同上 |

    腾讯**要么给一条 `qfqday`，要么给一条 `day`，从不同时给两条**；回 `day` 的含义就是
    「该标的没有复权事件，前复权与不复权是同一条序列」——所以这里接受它，不是拿不复权顶前复权。
    `hfq` 那一列是关键证据：真有事件的标的，腾讯连后复权都算得出来（512000 就是），
    不会只剩一条裸 `day`。

    池子里 42 只 ETF 有 25 只走 `day` 这一支（军工/传媒/环保/主题/行业这些常年不分红的），
    只认 `qfqday` 会把它们全判成「数量不足或数据过旧」，日线一天都补不进库。
    低估精选那一整片「行情源限流，价格位置未能更新」就是这么来的。

    两者同时存在时**只用 `qfqday`**：有复权序列就不用裸的那条。
    """
    data = body.get("data") if isinstance(body, dict) else None
    if not isinstance(data, dict):
        return []
    node = data.get(code) or data.get(f"sh{code}") or data.get(f"sz{code}")
    if not isinstance(node, dict):
        return []
    rows = node.get("qfqday")
    if not isinstance(rows, list):
        rows = node.get("day")
    return rows if isinstance(rows, list) else []


def fetch_etf_daily_prices_from_tencent(
    etf: dict[str, str],
    end_date: Optional[str] = None,
    limit: int = PRICE_HISTORY_LIMIT,
) -> list[dict[str, Any]]:
    """腾讯前复权日线，依次尝试主域名与备用域名。

    ``qfq`` 参数下没有复权事件的标的回的是 ``day``，见 ``_extract_tencent_rows``。
    不是换源：两个入口的参数和返回结构完全一致，只是域名不同。
    支持可选 ``end_date``（``YYYY-MM-DD``）往前翻旧页补齐 5 年长历史。
    """
    symbol = etf["sina_code"]
    end_part = str(end_date or "").strip()
    param = f"{symbol},day,,{end_part},{limit},qfq"
    errors: list[str] = []
    for url in TENCENT_KLINE_URLS:
        try:
            resp = http_get(
                url,
                params={"param": param},
                timeout=(5, 15),
                headers={"User-Agent": "Mozilla/5.0", "Referer": "https://gu.qq.com/"},
            )
            resp.raise_for_status()
            body = resp.json()
            if not isinstance(body, dict) or str(body.get("code", 0)) not in ("0", "200"):
                raise RuntimeError(
                    f"腾讯日线业务错误: {body.get('code') if isinstance(body, dict) else 'invalid'}")
            raw_items = []
            for row in _extract_tencent_rows(body, symbol):
                if isinstance(row, list) and len(row) >= 5:
                    raw_items.append({
                        "date": row[0], "open": row[1], "close": row[2],
                        "high": row[3], "low": row[4], "source": "腾讯前复权日线",
                        "adjustmentType": PRICE_ADJUSTMENT_TYPE,
                    })
            prices = normalize_daily_prices(raw_items)
            if end_part:
                return prices
            if len(prices) < 20 or not is_fresh_date(
                prices[-1]["date"], now_beijing().date(), PRICE_MAX_STALENESS_DAYS
            ):
                raise RuntimeError("腾讯 ETF 前复权日线数量不足或数据过旧")
            return prices
        except Exception as e:
            errors.append(f"{url}: {e}")
            logger.warning("  ⚠️ 腾讯日线入口失败 %s: %s", url, e)
    raise RuntimeError("腾讯 ETF 前复权日线两个入口都失败: " + "; ".join(errors))


def fetch_etf_daily_prices(etf: dict[str, str]) -> list[dict[str, Any]]:
    errors = []
    for fetcher in (fetch_etf_daily_prices_from_eastmoney, fetch_etf_daily_prices_from_tencent):
        try:
            return fetcher(etf)
        except Exception as e:
            errors.append(f"{getattr(fetcher, '__name__', '行情适配器')}: {e}")
            logger.warning("  ⚠️ %s 历史源失败: %s", etf['name'], e)
    raise RuntimeError("外部历史双源失败: " + "; ".join(errors))


def pct_return(current: Optional[float], baseline: Optional[float]) -> Optional[float]:
    if current is None or baseline is None or baseline <= 0:
        return None
    return (current / baseline - 1) * 100


def parse_iso_date(value: Any) -> Optional[date]:
    text = str(value or "")[:10]
    try:
        return datetime.strptime(text, "%Y-%m-%d").date()
    except ValueError:
        return None


def subtract_calendar_months(value: date, months: int) -> date:
    year = value.year
    month = value.month - months
    while month <= 0:
        month += 12
        year -= 1
    day = min(value.day, calendar.monthrange(year, month)[1])
    return date(year, month, day)


def subtract_calendar_month(value: date) -> date:
    return subtract_calendar_months(value, 1)


def is_fresh_date(value: Any, reference_date: date, max_staleness_days: int) -> bool:
    parsed = parse_iso_date(value)
    return (
        parsed is not None
        and parsed <= reference_date
        and (reference_date - parsed).days <= max_staleness_days
    )


def latest_observation_on_or_before(
    observations: list[dict[str, Any]],
    target_date: date,
    date_key: str = "date",
    max_staleness_days: Optional[int] = None,
) -> Optional[dict[str, Any]]:
    candidates = []
    for item in observations:
        item_date = parse_iso_date(item.get(date_key))
        if item_date is None or item_date > target_date:
            continue
        if max_staleness_days is not None and (target_date - item_date).days > max_staleness_days:
            continue
        candidates.append((item_date, item))
    return max(candidates, key=lambda pair: pair[0])[1] if candidates else None


def backend_headers() -> dict[str, str]:
    token = os.environ.get("REPORT_INGEST_TOKEN", "")
    return {"X-Ingest-Token": token} if token else {}


def fetch_cached_etf_prices(etf: dict[str, str]) -> list[dict[str, Any]]:
    backend_url = os.environ.get("BACKEND_API_URL", "").rstrip("/")
    if not backend_url:
        return []
    try:
        resp = http_get(
            f"{backend_url}/api/etf-prices/{etf['code']}/latest",
            params={"limit": PRICE_CACHE_QUERY_LIMIT, "adjustmentType": PRICE_ADJUSTMENT_TYPE},
            headers=backend_headers(),
            timeout=(4, 10),
        )
        body = backend_result(resp, f"{etf['name']}价格缓存查询")
        data = body.get("data") if body else []
        if not isinstance(data, list):
            raise RuntimeError("价格缓存响应 data 必须是数组")
        return data
    except Exception as e:
        logger.warning("  ⚠️ %s 价格缓存查询失败: %s", etf['name'], e)
        return []


def select_cached_price_series(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    groups: dict[str, list[dict[str, Any]]] = {}
    for item in items:
        source = str(item.get("source") or "后端价格缓存")
        groups.setdefault(source, []).append({**item, "source": source})
    candidates = []
    for source, values in groups.items():
        values = normalize_daily_prices(values)
        if not values:
            continue
        run = 1
        dates = [parse_iso_date(item["date"]) for item in values]
        for index in range(len(dates) - 1, 0, -1):
            gap = (dates[index] - dates[index - 1]).days
            if 1 <= gap <= 4:
                run += 1
            else:
                break
        candidates.append((values[-1]["date"], run, len(values), source, values))
    if not candidates:
        return []
    latest_date = max(candidate[0] for candidate in candidates)
    latest_candidates = [candidate for candidate in candidates if candidate[0] == latest_date]
    return max(latest_candidates, key=lambda candidate: (candidate[1], candidate[2]))[4]


def quote_from_cached_prices(
    etf: dict[str, str],
    cached_items: list[dict[str, Any]],
) -> Optional[dict[str, Any]]:
    prices = select_cached_price_series(cached_items)
    if len(prices) < 2:
        return None
    latest = prices[-1]
    latest_date = parse_iso_date(latest.get("date"))
    if (
        latest_date is None
        or (now_beijing().date() - latest_date).days > PRICE_MAX_STALENESS_DAYS
    ):
        return None
    previous_close = prices[-2]["close"] if len(prices) > 1 else None
    latest_close = latest["close"]
    return validate_quote({
        "name": etf["name"],
        "code": etf["code"],
        "latest_price": latest_close,
        "change_amount": (
            latest_close - previous_close if previous_close is not None else None
        ),
        "pct_change": pct_return(latest_close, previous_close),
        "open": latest["open"],
        "high": latest["high"],
        "low": latest["low"],
        "previous_close": previous_close,
        "volume": None,
        "amount": None,
        "data_time": f"{latest_date.isoformat()} 15:00:00",
        "source": f"{latest['source']}（后端缓存最近确认收盘）",
        "data_status": "cached_close",
    }, etf)


def push_etf_price_history(
    etf: dict[str, str],
    prices: list[dict[str, Any]],
    quote: dict[str, Any],
    cached_items: Optional[list[dict[str, Any]]] = None,
) -> bool:
    backend_url = os.environ.get("BACKEND_API_URL", "").rstrip("/")
    token = os.environ.get("REPORT_INGEST_TOKEN", "")
    quote_date = parse_iso_date(quote.get("data_time"))
    if not backend_url or not token or quote_date is None:
        return False
    cached_by_identity = {
        (str(item.get("tradeDate") or item.get("date")), str(item.get("source") or "")): item
        for item in (cached_items or [])
        if str(item.get("adjustmentType") or "").upper() == PRICE_ADJUSTMENT_TYPE
    }
    completed = []
    for item in prices:
        trade_date = parse_iso_date(item.get("date"))
        if trade_date is None or trade_date >= quote_date:
            continue
        cached = cached_by_identity.get((item["date"], item["source"]))
        if cached and all(
            to_optional_float(cached.get(field)) == to_optional_float(item.get(field))
            for field in ("open", "high", "low", "close")
        ):
            continue
        completed.append(item)
    if not completed:
        return True
    fetched_at = now_beijing().replace(tzinfo=None).isoformat(timespec="seconds")
    payload = [{
        "fundCode": etf["code"],
        "fundName": etf["name"],
        "tradeDate": item["date"],
        "open": item["open"],
        "close": item["close"],
        "high": item["high"],
        "low": item["low"],
        "source": item["source"],
        "adjustmentType": PRICE_ADJUSTMENT_TYPE,
        "fetchedAt": fetched_at,
    } for item in completed]
    try:
        for start in range(0, len(payload), PRICE_INGEST_BATCH_SIZE):
            batch = payload[start:start + PRICE_INGEST_BATCH_SIZE]
            resp = requests.post(
                f"{backend_url}/api/etf-prices/ingest",
                json=batch,
                headers=backend_headers(),
                timeout=(4, 12),
            )
            if backend_result(resp, f"{etf['name']}价格缓存同步") is None:
                return False
        return True
    except Exception as e:
        logger.warning("  ⚠️ %s 价格缓存同步失败: %s", etf['name'], e)
        return False


def build_price_context(
    quote: dict[str, Any],
    daily_prices: list[dict[str, Any]],
    data_status: str = "live",
    error: Optional[str] = None,
) -> dict[str, Any]:
    current = quote["latest_price"]
    quote_date_text = str(quote.get("data_time") or "")[:10]
    quote_date = parse_iso_date(quote_date_text)
    if quote_date is None:
        raise RuntimeError("实时行情日期格式异常")
    completed = [item for item in daily_prices if item["date"] < quote_date_text]
    current_values = [value for value in (current, quote.get("high"), quote.get("low")) if value is not None]
    if not current_values:
        raise RuntimeError("实时价格不可确认")
    recent_month = (completed + [{
        "date": quote_date_text,
        "close": current,
        "high": max(current_values),
        "low": min(current_values),
    }])[-20:]
    previous_item = latest_observation_on_or_before(
        completed, quote_date - timedelta(days=1), max_staleness_days=15
    )
    week_item = latest_observation_on_or_before(
        completed, quote_date - timedelta(days=7), max_staleness_days=15
    )
    month_item = latest_observation_on_or_before(
        completed, subtract_calendar_month(quote_date), max_staleness_days=15
    )
    half_year_item = latest_observation_on_or_before(
        completed, subtract_calendar_months(quote_date, 6), max_staleness_days=15
    )
    year_item = latest_observation_on_or_before(
        completed, subtract_years(quote_date, 1), max_staleness_days=15
    )
    three_year_item = latest_observation_on_or_before(
        completed, subtract_years(quote_date, 3), max_staleness_days=15
    )
    previous_close = to_optional_float(quote.get("previous_close"))
    if previous_close is None and previous_item:
        previous_close = previous_item["close"]
    week_baseline = week_item["close"] if week_item else None
    month_baseline = month_item["close"] if month_item else None
    half_year_baseline = half_year_item["close"] if half_year_item else None
    year_baseline = year_item["close"] if year_item else None
    three_year_baseline = three_year_item["close"] if three_year_item else None
    month_high = max((item["high"] for item in recent_month), default=None)
    month_low = min((item["low"] for item in recent_month), default=None)
    range_position = None
    if current is not None and month_high is not None and month_low is not None and month_high > month_low:
        range_position = (current - month_low) / (month_high - month_low) * 100
    return {
        "previous_close": previous_close,
        "previous_date": previous_item["date"] if previous_item else None,
        "week_baseline": week_baseline,
        "week_baseline_date": week_item["date"] if week_item else None,
        "month_baseline": month_baseline,
        "month_baseline_date": month_item["date"] if month_item else None,
        "half_year_baseline": half_year_baseline,
        "half_year_baseline_date": half_year_item["date"] if half_year_item else None,
        "year_baseline": year_baseline,
        "year_baseline_date": year_item["date"] if year_item else None,
        "three_year_baseline": three_year_baseline,
        "three_year_baseline_date": three_year_item["date"] if three_year_item else None,
        "week_pct_change": pct_return(current, week_baseline),
        "month_pct_change": pct_return(current, month_baseline),
        "half_year_pct_change": pct_return(current, half_year_baseline),
        "year_pct_change": pct_return(current, year_baseline),
        "three_year_pct_change": pct_return(current, three_year_baseline),
        "month_high": month_high,
        "month_low": month_low,
        "distance_from_month_high": pct_return(current, month_high),
        "month_range_position": range_position,
        "history_days": len(completed),
        "source": daily_prices[-1].get("source") if daily_prices else "不可确认",
        "adjustmentType": PRICE_ADJUSTMENT_TYPE,
        "data_status": data_status,
        "error": error,
        "as_of": completed[-1]["date"] if completed else None,
    }


def empty_price_context(
    error: str,
    previous_close: Optional[float] = None,
) -> dict[str, Any]:
    return {
        "previous_close": previous_close,
        "previous_date": None,
        "week_baseline": None,
        "week_baseline_date": None,
        "month_baseline": None,
        "month_baseline_date": None,
        "half_year_baseline": None,
        "half_year_baseline_date": None,
        "year_baseline": None,
        "year_baseline_date": None,
        "three_year_baseline": None,
        "three_year_baseline_date": None,
        "week_pct_change": None,
        "month_pct_change": None,
        "half_year_pct_change": None,
        "year_pct_change": None,
        "three_year_pct_change": None,
        "month_high": None,
        "month_low": None,
        "distance_from_month_high": None,
        "month_range_position": None,
        "history_days": 0,
        "source": "不可确认",
        "adjustmentType": PRICE_ADJUSTMENT_TYPE,
        "data_status": "unavailable",
        "error": error,
        "as_of": None,
    }


def fetch_price_context(
    etf: dict[str, str],
    quote: dict[str, Any],
    cached_items: Optional[list[dict[str, Any]]] = None,
) -> dict[str, Any]:
    if cached_items is None:
        cached_items = fetch_cached_etf_prices(etf)
    external_error = None
    try:
        prices = fetch_etf_daily_prices(etf)
        context = build_price_context(quote, prices, "external")
        if push_etf_price_history(etf, prices, quote, cached_items):
            context["data_status"] = "external_cached"
        logger.info("  ✅ %s 价格趋势来自 %s", etf['name'], context['source'])
        return context
    except Exception as e:
        external_error = str(e)
        logger.warning("  ⚠️ %s 外部价格历史失败: %s", etf['name'], e)
    cached = select_cached_price_series(cached_items)
    if cached:
        context = build_price_context(quote, cached, "cache", external_error)
        context["source"] = f"{context['source']}（后端缓存）"
        logger.info("  ✅ %s 价格趋势使用单一来源后端缓存", etf['name'])
        return context
    return empty_price_context(
        f"外部历史失败且无可用单一来源缓存: {external_error}",
        to_optional_float(quote.get("previous_close")),
    )


def premium_level(premium_rate: Optional[float]) -> str:
    if premium_rate is None:
        return "不可确认"
    if premium_rate > 2:
        return "溢价偏高"
    if premium_rate > 0.5:
        return "小幅溢价"
    if premium_rate < -0.5:
        return "折价"
    return "接近净值"


def fetch_etf_premium(etf: dict[str, str], quote: dict[str, Any]) -> dict[str, Any]:
    try:
        resp = http_get(
            "https://push2.eastmoney.com/api/qt/stock/get",
            params={
                "secid": etf["eastmoney_secid"],
                "fields": "f2,f57,f58,f124,f402,f441",
            },
            timeout=(4, 8),
            headers={"User-Agent": "Mozilla/5.0", "Referer": "https://quote.eastmoney.com/"},
        )
        resp.raise_for_status()
        data = resp.json().get("data") or {}
        if str(data.get("f57") or "") != etf["code"]:
            raise RuntimeError("东方财富ETF溢价数据代码不匹配")
        ts = data.get("f124")
        data_time = "不可确认"
        premium_date = None
        if ts:
            premium_datetime = datetime.fromtimestamp(int(ts), BEIJING_TZ)
            premium_date = premium_datetime.date()
            data_time = premium_datetime.strftime("%Y-%m-%d %H:%M:%S")
        quote_date = parse_iso_date(quote.get("data_time"))
        if premium_date is None or quote_date is None or premium_date != quote_date:
            return {
                "premium_rate": None,
                "level": "IOPV未与行情同步",
                "estimated_nav": None,
                "data_time": data_time,
                "source": "东方财富ETF实时IOPV",
                "reference_only": etf_is_qdii(etf),
                "data_status": "stale_source",
                "error": "IOPV日期与行情日期不一致",
            }
        estimated_nav = to_optional_float(data.get("f441"))
        listed_rate = None
        try:
            raw_listed_rate = data.get("f402")
            listed_rate = float(raw_listed_rate) if raw_listed_rate not in (None, "", "-") else None
        except (TypeError, ValueError):
            listed_rate = None
        latest_price = to_optional_float(data.get("f2")) or to_optional_float(quote.get("latest_price"))
        calculated_rate = pct_return(latest_price, estimated_nav)
        premium_rate = calculated_rate if calculated_rate is not None else (
            -listed_rate if listed_rate is not None else None
        )
        if listed_rate is not None and calculated_rate is not None and abs(listed_rate + calculated_rate) > 0.2:
            logger.warning(
                "  ⚠️ %s 折价率字段与IOPV计算差异 %.2f 个百分点",
                etf['name'], abs(listed_rate + calculated_rate)
            )
        if premium_rate is None:
            raise RuntimeError("东方财富ETF溢价响应缺少有效IOPV和折价率")
        return {
            "premium_rate": premium_rate,
            "level": premium_level(premium_rate),
            "estimated_nav": estimated_nav,
            "data_time": data_time,
            "source": "东方财富ETF实时IOPV",
            "reference_only": etf_is_qdii(etf),
            "data_status": "available",
            "error": None,
        }
    except Exception as e:
        logger.warning("  ⚠️ %s 溢价率抓取失败: %s", etf['name'], e)
        return {
            "premium_rate": None,
            "level": "不可确认",
            "estimated_nav": None,
            "data_time": "不可确认",
            "source": "东方财富ETF实时IOPV",
            "reference_only": etf_is_qdii(etf),
            "data_status": "provider_error",
            "error": f"东方财富ETF实时IOPV不可用: {e}",
        }


def empty_premium_history_fields() -> dict[str, Any]:
    return {
        "display_rate": None,
        "display_date": None,
        "previous_rate": None,
        "previous_date": None,
        "week_rate": None,
        "week_date": None,
        "month_rate": None,
        "month_date": None,
        "half_year_rate": None,
        "half_year_date": None,
        "year_rate": None,
        "year_date": None,
        "three_year_rate": None,
        "three_year_date": None,
        "history_source": None,
        "history_error": None,
    }


def normalize_nav_rows(rows: list[Any]) -> list[dict[str, Any]]:
    today = now_beijing().date()
    by_date: dict[str, dict[str, Any]] = {}
    for row in rows:
        if not isinstance(row, dict):
            continue
        trade_date = parse_iso_date(row.get("FSRQ") or row.get("date"))
        nav = finite_positive(row.get("DWJZ") or row.get("nav"))
        if trade_date is None or trade_date > today or nav is None:
            continue
        by_date[trade_date.isoformat()] = {"date": trade_date.isoformat(), "nav": nav}
    return [by_date[key] for key in sorted(by_date)]


def normalize_unadjusted_closes(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    today = now_beijing().date()
    by_date: dict[str, dict[str, Any]] = {}
    for item in items:
        trade_date = parse_iso_date(item.get("date"))
        close = finite_positive(item.get("close"))
        if trade_date is None or trade_date > today or close is None:
            continue
        by_date[trade_date.isoformat()] = {
            "date": trade_date.isoformat(),
            "close": close,
            "source": str(item.get("source") or "不复权收盘"),
        }
    return [by_date[key] for key in sorted(by_date)]


def nav_history_covers_lookback(navs: list[dict[str, Any]], lookback_days: int = NAV_HISTORY_LOOKBACK_DAYS) -> bool:
    if not navs:
        return False
    oldest = parse_iso_date(navs[0].get("date"))
    return oldest is not None and (now_beijing().date() - oldest).days >= lookback_days


def fetch_etf_nav_history_from_eastmoney(etf: dict[str, str]) -> list[dict[str, Any]]:
    rows: list[Any] = []
    navs: list[dict[str, Any]] = []
    for page in range(1, NAV_HISTORY_PAGES + 1):
        resp = http_get(
            "https://api.fund.eastmoney.com/f10/lsjz",
            params={"fundCode": etf["code"], "pageIndex": page, "pageSize": NAV_PAGE_SIZE},
            timeout=(5, 15),
            headers=EASTMONEY_FUND_HEADERS,
        )
        resp.raise_for_status()
        body = resp.json()
        data = body.get("Data") if isinstance(body, dict) else None
        page_rows = data.get("LSJZList") if isinstance(data, dict) else None
        if not isinstance(page_rows, list) or not page_rows:
            break
        rows.extend(page_rows)
        navs = normalize_nav_rows(rows)
        if nav_history_covers_lookback(navs):
            break
    if len(navs) < 5:
        raise RuntimeError("东方财富单位净值数量不足")
    return navs


def fetch_etf_unadjusted_closes_from_eastmoney(etf: dict[str, str]) -> list[dict[str, Any]]:
    resp = http_get(
        "https://push2his.eastmoney.com/api/qt/stock/kline/get",
        params={
            "secid": etf["eastmoney_secid"],
            "klt": 101,
            "fqt": 0,
            "lmt": UNADJUSTED_CLOSE_LIMIT,
            "end": "20500101",
            "fields1": "f1,f2,f3,f4,f5,f6",
            "fields2": "f51,f52,f53,f54,f55,f56",
        },
        timeout=(5, 15),
        headers={"User-Agent": "Mozilla/5.0"},
    )
    resp.raise_for_status()
    data = resp.json().get("data") or {}
    if str(data.get("code") or etf["code"]) != etf["code"]:
        raise RuntimeError("东方财富不复权日线代码不匹配")
    raw_items = []
    for line in data.get("klines") or []:
        parts = line.split(",") if isinstance(line, str) else []
        if len(parts) >= 3:
            raw_items.append({
                "date": parts[0],
                "close": parts[2],
                "source": "东方财富不复权日线",
            })
    closes = normalize_unadjusted_closes(raw_items)
    if len(closes) < 10:
        raise RuntimeError("东方财富不复权收盘数量不足")
    return closes


def fetch_etf_unadjusted_closes_from_tencent(etf: dict[str, str]) -> list[dict[str, Any]]:
    symbol = etf["sina_code"]
    errors: list[str] = []
    for url in TENCENT_KLINE_URLS:
        try:
            resp = http_get(
                url,
                params={"param": f"{symbol},day,,,{UNADJUSTED_CLOSE_LIMIT},"},
                timeout=(5, 15),
                headers={"User-Agent": "Mozilla/5.0", "Referer": "https://gu.qq.com/"},
            )
            resp.raise_for_status()
            body = resp.json()
            data = body.get("data") if isinstance(body, dict) else None
            node = ((data.get(symbol) or data.get(f"sh{etf['code']}")
                     or data.get(f"sz{etf['code']}")) if isinstance(data, dict) else None)
            rows = node.get("day") if isinstance(node, dict) else None
            if not isinstance(rows, list):
                raise RuntimeError("腾讯不复权日线缺少 day 列表")
            raw_items = []
            for row in rows:
                if isinstance(row, list) and len(row) >= 3:
                    raw_items.append({
                        "date": row[0],
                        "close": row[2],
                        "source": "腾讯不复权日线",
                    })
            closes = normalize_unadjusted_closes(raw_items)
            if len(closes) < 10:
                raise RuntimeError("腾讯不复权收盘数量不足")
            return closes
        except Exception as e:
            errors.append(f"{url}: {e}")
            logger.warning("  ⚠️ 腾讯不复权日线入口失败 %s: %s", url, e)
    raise RuntimeError("腾讯不复权日线两个入口都失败: " + "; ".join(errors))


def fetch_etf_unadjusted_closes(etf: dict[str, str]) -> list[dict[str, Any]]:
    errors = []
    for fetcher in (fetch_etf_unadjusted_closes_from_eastmoney, fetch_etf_unadjusted_closes_from_tencent):
        try:
            return fetcher(etf)
        except Exception as e:
            errors.append(f"{getattr(fetcher, '__name__', '收盘适配器')}: {e}")
    raise RuntimeError("不复权收盘双源失败: " + "; ".join(errors))


def pair_premium_observations(
    closes: list[dict[str, Any]],
    navs: list[dict[str, Any]],
) -> list[dict[str, Any]]:
    nav_by_date = {item["date"]: item["nav"] for item in navs}
    observations = []
    for item in closes:
        close = finite_positive(item.get("close"))
        nav = nav_by_date.get(item["date"])
        rate = pct_return(close, nav)
        if rate is None:
            continue
        observations.append({
            "date": item["date"],
            "close": close,
            "nav": nav,
            "premium_rate": rate,
        })
    return observations


def premium_history_anchor(premium: dict[str, Any], quote: dict[str, Any]) -> date:
    if premium.get("premium_rate") is not None:
        iopv_date = parse_iso_date(premium.get("data_time"))
        if iopv_date is not None:
            return iopv_date
    quote_date = parse_iso_date(quote.get("data_time"))
    if quote_date is not None:
        return quote_date
    return now_beijing().date()


def enrich_premium_with_history(
    etf: dict[str, str],
    premium: dict[str, Any],
    quote: dict[str, Any],
) -> dict[str, Any]:
    fields = empty_premium_history_fields()
    try:
        navs = fetch_etf_nav_history_from_eastmoney(etf)
        closes = fetch_etf_unadjusted_closes(etf)
        observations = pair_premium_observations(closes, navs)
        if not observations:
            raise RuntimeError("净值与不复权收盘没有同一天可配对")
        anchor = premium_history_anchor(premium, quote)
        latest = latest_observation_on_or_before(
            observations, anchor, max_staleness_days=PREMIUM_HISTORY_STALENESS_DAYS
        )
        history_anchor = parse_iso_date(latest["date"]) if latest and premium.get("premium_rate") is None else anchor
        if history_anchor is None:
            history_anchor = anchor
        previous = latest_observation_on_or_before(
            observations, history_anchor - timedelta(days=1), max_staleness_days=PREMIUM_HISTORY_STALENESS_DAYS
        )
        week = latest_observation_on_or_before(
            observations, history_anchor - timedelta(days=7), max_staleness_days=PREMIUM_HISTORY_STALENESS_DAYS
        )
        month = latest_observation_on_or_before(
            observations, subtract_calendar_month(history_anchor), max_staleness_days=PREMIUM_HISTORY_STALENESS_DAYS
        )
        half_year = latest_observation_on_or_before(
            observations, subtract_calendar_months(history_anchor, 6), max_staleness_days=PREMIUM_HISTORY_STALENESS_DAYS
        )
        year = latest_observation_on_or_before(
            observations, subtract_years(history_anchor, 1), max_staleness_days=PREMIUM_HISTORY_STALENESS_DAYS
        )
        three_year = latest_observation_on_or_before(
            observations,
            subtract_years(history_anchor, 3),
            max_staleness_days=PREMIUM_LONG_LOOKBACK_STALENESS_DAYS,
        )
        fields.update({
            "display_rate": latest["premium_rate"] if latest else None,
            "display_date": latest["date"] if latest else None,
            "previous_rate": previous["premium_rate"] if previous else None,
            "previous_date": previous["date"] if previous else None,
            "week_rate": week["premium_rate"] if week else None,
            "week_date": week["date"] if week else None,
            "month_rate": month["premium_rate"] if month else None,
            "month_date": month["date"] if month else None,
            "half_year_rate": half_year["premium_rate"] if half_year else None,
            "half_year_date": half_year["date"] if half_year else None,
            "year_rate": year["premium_rate"] if year else None,
            "year_date": year["date"] if year else None,
            "three_year_rate": three_year["premium_rate"] if three_year else None,
            "three_year_date": three_year["date"] if three_year else None,
            "history_source": "东方财富单位净值+不复权收盘",
        })
    except Exception as e:
        fields["history_error"] = str(e)
        logger.warning("  ⚠️ %s 历史溢价失败: %s", etf['name'], e)
    return {**premium, **fields}


def valuation_level(percentile_value: Optional[float]) -> str:
    if percentile_value is None:
        return "已提供 PE，未提供分位"
    if percentile_value < 30:
        return "偏低"
    if percentile_value <= 70:
        return "合理"
    return "偏高"


def normalize_percentile(value: Any) -> Optional[float]:
    number = to_optional_float(value)
    return number if number is not None and math.isfinite(number) and 0 <= number <= 100 else None


def validate_valuation(
    valuation: dict[str, Any],
    expected_method: Optional[str] = None,
    reference_date: Optional[date] = None,
) -> dict[str, Any]:
    pe_value = finite_positive(valuation.get("pe_ttm"), 300)
    percentile = normalize_percentile(valuation.get("pe_percentile"))
    updated_at = parse_iso_date(valuation.get("updated_at"))
    method = valuation.get("percentile_method") or valuation.get("percentileMethod")
    reference = reference_date or now_beijing().date()
    if pe_value is None:
        raise RuntimeError("PE 必须是有限正数且不超过 300")
    if percentile is None:
        raise RuntimeError("PE 分位必须在 0-100")
    if updated_at is None or updated_at > reference:
        raise RuntimeError("估值日期无效或位于未来")
    if not method:
        raise RuntimeError("估值缺少 percentile_method")
    if expected_method and method != expected_method:
        raise RuntimeError(f"估值口径不匹配: {method} != {expected_method}")
    valuation["pe_ttm"] = pe_value
    valuation["pe_percentile"] = percentile
    valuation["percentile_method"] = method
    valuation["percentileMethod"] = method
    valuation["updated_at"] = updated_at.isoformat()
    return valuation


def danjuan_headers() -> dict[str, str]:
    return {
        "User-Agent": (
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        ),
        "Accept": "application/json, text/plain, */*",
        "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
        "Referer": "https://danjuanfunds.com/djmodule/value-center",
    }


def valuation_from_danjuan_item(
    etf: dict[str, str],
    item: dict[str, Any],
    source: str = DANJUAN_PE_SOURCE_LABEL,
) -> dict[str, Any]:
    pe_value = to_optional_float(item.get("pe"))
    raw_percentile = to_optional_float(item.get("pe_percentile"))
    percentile_value = raw_percentile * 100 if raw_percentile is not None and 0 <= raw_percentile <= 1 else None
    ts = item.get("ts")
    updated_at = None
    if ts:
        try:
            updated_at = datetime.fromtimestamp(int(ts) / 1000, BEIJING_TZ).strftime("%Y-%m-%d")
        except (TypeError, ValueError):
            updated_at = None
    if updated_at is None:
        raw_date = str(item.get("date") or "")
        if re.fullmatch(r"\d{4}-\d{2}-\d{2}", raw_date):
            updated_at = raw_date
    return validate_valuation({
        "index_name": item.get("name") or etf["index_name"],
        "pe_ttm": pe_value,
        "pe_percentile": percentile_value,
        "percentile_method": DANJUAN_PE_TTM_PROVIDER,
        "percentileMethod": DANJUAN_PE_TTM_PROVIDER,
        "valuation_level": valuation_level(percentile_value),
        "source": source,
        "updated_at": updated_at,
    }, DANJUAN_PE_TTM_PROVIDER)


_DANJUAN_ITEMS_CACHE: dict[str, dict[str, dict[str, Any]]] = {}


def fetch_danjuan_items() -> dict[str, dict[str, Any]]:
    """一次拿回蛋卷**全部**指数估值，返回 ``index_code.upper() -> item``，按当天日期缓存。

    蛋卷那个接口**一次就回 63 个指数**。逐个指数各发一次请求是纯浪费，而且池子一扩到
    60+ 条，请求数会线性涨上去——对一个按 IP 限流的源来说这是在自找封禁。
    缓存键是日期：估值本身就是一天一个数，同一天内重复用同一份快照没有精度损失。
    """
    cache_key = now_beijing().date().isoformat()
    cached = _DANJUAN_ITEMS_CACHE.get(cache_key)
    if cached is not None:
        return cached

    resp = http_get(
        "https://danjuanfunds.com/djapi/index_eva/dj",
        timeout=15,
        headers=danjuan_headers(),
    )
    resp.raise_for_status()
    body = resp.json()
    if not isinstance(body, dict):
        raise RuntimeError("蛋卷估值响应格式异常")
    if str(body.get("result_code", 0)) not in ("0", "200"):
        raise RuntimeError(f"蛋卷估值业务错误: {body.get('result_code')} {body.get('result_msg', '')}")
    raw_items = (body.get("data") or {}).get("items") or []
    by_code = {
        str(item.get("index_code", "")).upper(): item
        for item in raw_items
        if item.get("index_code")
    }
    if not by_code:
        raise RuntimeError("蛋卷估值未返回任何指数")

    # 只留当天这一份：进程（poll_loop）会跑一整天，别让旧日期的快照一直堆着
    _DANJUAN_ITEMS_CACHE.clear()
    _DANJUAN_ITEMS_CACHE[cache_key] = by_code
    return by_code


def fetch_valuation_from_danjuan(etf: dict[str, str]) -> dict[str, Any]:
    item = fetch_danjuan_items().get(etf["valuation_index_code"].upper())
    if not item:
        raise RuntimeError(f"蛋卷估值未找到 {etf['valuation_index_code']}")
    valuation = valuation_from_danjuan_item(etf, item)
    if valuation["pe_ttm"] is None or valuation["pe_percentile"] is None or not valuation["updated_at"]:
        raise RuntimeError("蛋卷估值缺少PE、分位或有效日期")
    return valuation


def subtract_years(value: date, years: int) -> date:
    try:
        return value.replace(year=value.year - years)
    except ValueError:
        return value.replace(year=value.year - years, day=28)


def rolling_percentiles(
    points: list[tuple[date, float]],
    window_years: int = CSI300_PE_WINDOW_YEARS,
) -> list[float]:
    """对**升序**的 ``(日期, 值)`` 序列逐点算滚动窗口分位（0–100）。

    这是本项目分位口径的**单一真源**：中证指数历史、回填脚本、以及 Java 侧的
    ``RollingPercentile.java`` 都必须与它一致。Java 那边有一份跨语言对照
    （``automation/tests/fixtures/pe_percentile_parity.json``），它是从这个函数**生成**的，
    并且 ``automation/tests/test_rolling_percentile.py`` 每次都会验证它还对得上——
    所以改了这里，那个测试会红，Java 那侧的测试也会红。

    三条容易写错的地方，逐条钉住：

    * 窗口左端是 ``subtract_years(当日, window_years)``，**按日期**而不是按条数。
      「最近 10 年」和「最近 2500 个交易日」在长假、停牌之后不是一回事。
    * 窗口里放**所有**落在区间内的值，含当日自己、含重复值。
    * 分位是「窗口内 **≤ 当日值** 的个数 ÷ 窗口大小 × 100」（``bisect_right`` 就是「小于等于」）。
      写成严格小于会让每个重复值都掉一档，而日频 PE 里重复值很常见。

    因此当日值是窗口最大值时得 100，最小的一批得 ``100/窗口大小``，**永远得不到 0**——
    看到 0 就意味着「没有数据」，不是「极度低估」。历史不足 ``window_years`` 时窗口
    天然变短（左端取不到更早的点），所以科创50 的「10 年分位」实际是约 6 年窗口的。
    """
    window_values: list[float] = []
    window_start_index = 0
    percentiles: list[float] = []
    for trade_date, value in points:
        minimum_date = subtract_years(trade_date, window_years)
        while window_start_index < len(points) and points[window_start_index][0] < minimum_date:
            expired_value = points[window_start_index][1]
            value_index = bisect_left(window_values, expired_value)
            if value_index < len(window_values) and window_values[value_index] == expired_value:
                window_values.pop(value_index)
            window_start_index += 1
        insort(window_values, value)
        percentiles.append(bisect_right(window_values, value) / len(window_values) * 100)
    return percentiles


def fetch_csindex_pe_history(csindex_code: str) -> list[dict[str, Any]]:
    """中证/国证系指数的 PE(TTM) 日频历史，分位由本项目按滚动窗口自算。

    实测对任意中证/国证代码都可用（000300/000905/000852/000688/000016/000015/930740/H30533）。
    **代价是每次约 320KB、0.5–1.2 秒**，所以调用方必须自己控频，见 index_pool_sync.py。

    滚动窗口是 ``min(CSI300_PE_WINDOW_YEARS 年, 该指数实际可用的历史长度)``——
    科创50 只有约 6 年，它的分位就是 6 年窗口的，不是 10 年。方法名仍写 10Y，
    所以卡片上必须能看出该指数的历史长度。
    """
    resp = http_get(
        "https://www.csindex.com.cn/csindex-home/perf/indexCsiDsPe",
        params={"indexCode": csindex_code},
        headers={"User-Agent": "Mozilla/5.0", "Referer": "https://www.csindex.com.cn/"},
        timeout=20,
    )
    resp.raise_for_status()
    body = resp.json()
    if str(body.get("code")) != "200" or not body.get("success"):
        raise RuntimeError(f"中证指数PE接口业务错误({csindex_code}): {body.get('code')} {body.get('msg', '')}")

    points = []
    today = now_beijing().date()
    for item in body.get("data") or []:
        trade_date = str(item.get("tradeDate") or "")
        pe_value = finite_positive(item.get("peg"), 300)
        if not re.fullmatch(r"\d{8}", trade_date) or pe_value is None:
            continue
        parsed_date = datetime.strptime(trade_date, "%Y%m%d").date()
        if parsed_date <= today:
            points.append((parsed_date, pe_value))
    points.sort(key=lambda point: point[0])
    if not points:
        raise RuntimeError(f"中证指数 {csindex_code} 未返回有效PE历史")

    history = []
    for (trade_date, pe_value), percentile in zip(points, rolling_percentiles(points)):
        history.append({
            "tradeDate": trade_date.isoformat(),
            "peTtm": pe_value,
            "pePercentile": percentile,
            "percentileMethod": CSI_PE_TTM_ROLLING_10Y,
            "percentile_method": CSI_PE_TTM_ROLLING_10Y,
            "source": f"{CSI_PE_SOURCE_LABEL}，滚动{CSI300_PE_WINDOW_YEARS}年分位",
        })
    return history


def fetch_csi300_pe_history() -> list[dict[str, Any]]:
    """沪深300 的薄包装。新代码请直接用 :func:`fetch_csindex_pe_history`。"""
    return fetch_csindex_pe_history("000300")


_VALUATION_ARCHIVE_CACHE: dict[str, Optional[list[dict[str, Any]]]] = {}


def fetch_valuation_archive(snapshot_date: date) -> dict[str, Any]:
    date_text = snapshot_date.isoformat()
    if date_text in _VALUATION_ARCHIVE_CACHE:
        return {"status": "ok" if _VALUATION_ARCHIVE_CACHE[date_text] is not None else "missing", "items": _VALUATION_ARCHIVE_CACHE[date_text]}
    try:
        resp = http_get(
            VALUATION_ARCHIVE_URL.format(date=date_text),
            timeout=(4, 8),
            headers={"User-Agent": "Mozilla/5.0", "Accept": "application/json"},
        )
        if resp.status_code == 404:
            _VALUATION_ARCHIVE_CACHE[date_text] = None
            return {"status": "missing", "items": None, "error": "HTTP 404"}
        resp.raise_for_status()
        body = resp.json()
        if isinstance(body, list):
            items = body
        elif isinstance(body, dict) and isinstance(body.get("data"), dict):
            items = body["data"].get("items") or []
        else:
            raise ValueError("估值快照响应格式异常")
        if not isinstance(items, list):
            raise ValueError("估值快照 items 格式异常")
        _VALUATION_ARCHIVE_CACHE[date_text] = items
        return {"status": "ok", "items": items}
    except (requests.RequestException, ValueError) as e:
        logger.warning("  ⚠️ %s 蛋卷估值公开快照传输失败: %s", date_text, e)
        return {"status": "transport_error", "items": None, "error": str(e)}


def fetch_archived_valuation_on_or_before(
    etf: dict[str, str],
    target_date: date,
    max_lookback_days: int = PE_LOOKBACK_DAYS,
) -> Optional[dict[str, Any]]:
    target_code = etf["valuation_index_code"].upper()
    best = None
    consecutive_transport_failures = 0
    for offset in range(max_lookback_days + 1):
        snapshot_date = target_date - timedelta(days=offset)
        result = fetch_valuation_archive(snapshot_date)
        if result.get("status") == "transport_error":
            consecutive_transport_failures += 1
            if consecutive_transport_failures >= 3:
                break
            continue
        consecutive_transport_failures = 0
        items = result.get("items") or []
        item = next(
            (item for item in items if str(item.get("index_code", "")).upper() == target_code),
            None,
        )
        if not item:
            continue
        try:
            valuation = valuation_from_danjuan_item(etf, item, "蛋卷估值每日公开快照")
        except RuntimeError as e:
            logger.warning("  ⚠️ %s 蛋卷估值快照字段无效: %s", snapshot_date.isoformat(), e)
            continue
        effective_date = parse_iso_date(valuation.get("updated_at"))
        if effective_date is not None and effective_date <= target_date:
            if best is None or effective_date > parse_iso_date(best["updated_at"]):
                best = valuation
        if best is not None and parse_iso_date(best["updated_at"]) == target_date:
            break
    return best


def valuation_to_history_item(valuation: dict[str, Any]) -> Optional[dict[str, Any]]:
    trade_date = str(valuation.get("updated_at") or "")
    if parse_iso_date(trade_date) is None:
        return None
    percentile = to_optional_float(valuation.get("pe_percentile"))
    if percentile is None:
        return None
    return {
        "tradeDate": trade_date,
        "peTtm": to_optional_float(valuation.get("pe_ttm")),
        "pePercentile": percentile,
        "percentileMethod": valuation.get("percentile_method") or valuation.get("percentileMethod"),
        "percentile_method": valuation.get("percentile_method") or valuation.get("percentileMethod"),
        "source": valuation.get("source"),
    }


def valuation_source_of(etf: dict[str, Any]) -> str:
    """该指数的估值口径来源，**必填**。

    不许缺省成蛋卷：沪深300 用中证官网自算是 48.8%，用蛋卷是 60.6%，同一天。
    默默地换了源，页面上只会看到一个变了的分位，没有任何报错。
    """
    source = etf.get("valuation_source")
    if source not in (VALUATION_SOURCE_CSINDEX, VALUATION_SOURCE_DANJUAN):
        raise RuntimeError(
            f"{etf.get('name') or etf.get('code')} 的 valuation_source 缺失或非法: {source!r}；"
            f"只能是 {VALUATION_SOURCE_CSINDEX} 或 {VALUATION_SOURCE_DANJUAN}"
        )
    return source


def fetch_source_valuation(
    etf: dict[str, str],
    backend_history: Optional[list[dict[str, Any]]] = None,
) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    if valuation_source_of(etf) == VALUATION_SOURCE_CSINDEX:
        csindex_code = etf.get("csindex_code")
        if not csindex_code:
            raise RuntimeError(f"{etf['name']} 的 valuation_source=csindex 但缺 csindex_code")
        history = fetch_csindex_pe_history(csindex_code)
        latest = history[-1]
        percentile = latest["pePercentile"]
        valuation = validate_valuation({
            "index_name": etf["index_name"],
            "pe_ttm": latest["peTtm"],
            "pe_percentile": percentile,
            "percentile_method": CSI_PE_TTM_ROLLING_10Y,
            "percentileMethod": CSI_PE_TTM_ROLLING_10Y,
            "valuation_level": valuation_level(percentile),
            "source": latest["source"],
            "updated_at": latest["tradeDate"],
        }, CSI_PE_TTM_ROLLING_10Y)
        if not is_fresh_date(
            valuation["updated_at"],
            now_beijing().date(),
            CURRENT_VALUATION_MAX_STALENESS_DAYS,
        ):
            raise RuntimeError("中证指数PE数据过旧")
        return valuation, history

    valuation = None
    try:
        realtime = fetch_valuation_from_danjuan(etf)
        if (
            to_optional_float(realtime.get("pe_ttm")) is not None
            and to_optional_float(realtime.get("pe_percentile")) is not None
            and is_fresh_date(
                valuation_trade_date(realtime),
                now_beijing().date(),
                CURRENT_VALUATION_MAX_STALENESS_DAYS,
            )
        ):
            valuation = realtime
        else:
            logger.warning("  ⚠️ %s 蛋卷实时估值数据过旧，改用公开快照", etf['name'])
    except Exception as e:
        logger.warning("  ⚠️ %s 蛋卷实时估值抓取失败: %s", etf['name'], e)
    if valuation is None:
        valuation = fetch_archived_valuation_on_or_before(etf, now_beijing().date())
        if valuation is None:
            raise RuntimeError(f"{etf['name']} 蛋卷实时估值和公开快照均不可用")
        if valuation.get("source"):
            valuation["source"] += "（最近有效值）"
    if (
        to_optional_float(valuation.get("pe_ttm")) is None
        or to_optional_float(valuation.get("pe_percentile")) is None
        or not is_fresh_date(
            valuation_trade_date(valuation),
            now_beijing().date(),
            CURRENT_VALUATION_MAX_STALENESS_DAYS,
        )
    ):
        raise RuntimeError(f"{etf['name']} 实时估值和公开快照均不可用或数据过旧")

    history = merge_pe_history(
        backend_history or [],
        percentile_method=valuation_percentile_method(etf),
    )
    current_date = parse_iso_date(valuation.get("updated_at"))
    if current_date is not None:
        targets = {
            current_date - timedelta(days=1),
            current_date - timedelta(days=7),
            subtract_calendar_month(current_date),
            subtract_calendar_months(current_date, 6),
            subtract_years(current_date, 1),
            subtract_years(current_date, 3),
        }
        for target in sorted(targets, reverse=True):
            if pe_observation_on_or_before(history, target) is not None:
                continue
            archived = fetch_archived_valuation_on_or_before(etf, target)
            item = valuation_to_history_item(archived) if archived else None
            if item:
                history.append(item)
    current_item = valuation_to_history_item(valuation)
    if current_item:
        history.append(current_item)
    return valuation, history


def fetch_valuation_from_env(etf: dict[str, str]) -> dict[str, Any]:
    prefix = etf["valuation_env_prefix"]
    pe = os.environ.get(f"{prefix}_PE")
    percentile = os.environ.get(f"{prefix}_PE_PERCENTILE")
    method = os.environ.get(f"{prefix}_PE_PERCENTILE_METHOD")
    valuation_date = os.environ.get(f"{prefix}_VALUATION_DATE")
    source = os.environ.get(f"{prefix}_VALUATION_SOURCE", "手动环境变量")
    expected_method = valuation_percentile_method(etf)

    try:
        return validate_valuation({
            "index_name": etf["index_name"],
            "pe_ttm": pe,
            "pe_percentile": percentile,
            "percentile_method": method,
            "percentileMethod": method,
            "valuation_level": valuation_level(normalize_percentile(percentile)),
            "source": source,
            "updated_at": valuation_date,
        }, expected_method)
    except RuntimeError as e:
        return {
            "index_name": etf["index_name"],
            "pe_ttm": None,
            "pe_percentile": None,
            "percentile_method": expected_method,
            "percentileMethod": expected_method,
            "valuation_level": "估值数据不可确认",
            "source": "未获取到稳定估值源",
            "updated_at": None,
            "error": f"环境变量估值无效: {e}",
        }


def fmt_signed_pct(value: Optional[float]) -> str:
    if value is None:
        return "不可确认"
    return f"{value:+.2f}%"


def fmt_compact_price(value: Optional[float]) -> Optional[str]:
    return None if value is None else f"{value:.3f}"


def fmt_compact_pct_change(value: Optional[float]) -> Optional[str]:
    if value is None:
        return None
    if abs(value) < 0.005:
        return "0.00%"
    if value > 0:
        return f"↑ {value:+.2f}%"
    return f"↓ {value:+.2f}%"


def fmt_plain_pct(value: Optional[float], digits: int = 2) -> Optional[str]:
    return None if value is None else f"{value:.{digits}f}%"


def join_compact_lookbacks(
    today_text: Optional[str],
    items: list[tuple[str, Optional[str], Optional[str]]],
) -> str:
    parts = [f"今 {today_text or '不可确认'}"]
    for label, value_text, change_text in items:
        if not value_text:
            continue
        parts.append(f"{label} {value_text} {change_text}" if change_text else f"{label} {value_text}")
    return "｜".join(parts)


def fmt_change_pct(value: Optional[float]) -> str:
    if value is None:
        return "不可确认"
    if value > 0:
        return f"↑ {value:+.2f}%"
    if value < 0:
        return f"↓ {value:.2f}%"
    return "— 0.00%"


def format_premium_rate(rate: Optional[float]) -> str:
    return "不可确认" if rate is None else f"{rate:+.2f}%"


def current_premium_rate(premium: dict[str, Any]) -> Optional[float]:
    rate = premium.get("premium_rate")
    if rate is not None:
        return rate
    return premium.get("display_rate")


def format_premium_amount(rate: Optional[float]) -> str:
    if rate is None:
        return "不可确认"
    if rate < 0:
        return f"折价 {abs(rate):.2f}%"
    return f"{rate:.2f}%"


def fmt_premium_vs_today(current: Optional[float], baseline: Optional[float]) -> str:
    if current is None or baseline is None:
        return ""
    diff = current - baseline
    if abs(diff) < 0.05:
        return "，和当天几乎一样"
    if diff > 0:
        return f"，当天比那天高 {diff:.2f} 个百分点"
    return f"，当天比那天低 {abs(diff):.2f} 个百分点"


def format_premium(premium: dict[str, Any]) -> str:
    rate = premium.get("premium_rate")
    if rate is not None:
        level = premium.get("level")
        if level and "IOPV" not in str(level) and level != "不可确认":
            return f"{rate:+.2f}%（{level}）"
        return f"{rate:+.2f}%"
    display = premium.get("display_rate")
    if display is not None:
        level = premium_level(display)
        return f"{display:+.2f}%{fmt_baseline_date(premium.get('display_date'))}（{level}）"
    return "不可确认"


def format_premium_with_lookbacks(premium: dict[str, Any], etf: dict[str, Any]) -> str:
    today = format_premium(premium)
    if not etf_is_qdii(etf):
        return today
    return (
        f"{today}；一天前{fmt_baseline_date(premium.get('previous_date'))} "
        f"{format_premium_rate(premium.get('previous_rate'))}；"
        f"一周前{fmt_baseline_date(premium.get('week_date'))} "
        f"{format_premium_rate(premium.get('week_rate'))}；"
        f"一月前{fmt_baseline_date(premium.get('month_date'))} "
        f"{format_premium_rate(premium.get('month_rate'))}"
    )


def valuation_trade_date(valuation: dict[str, Any]) -> Optional[str]:
    updated_at = str(valuation.get("updated_at") or "")
    return updated_at if parse_iso_date(updated_at) is not None else None


def history_field(item: dict[str, Any], camel: str, snake: str) -> Any:
    value = item.get(camel)
    return value if value is not None else item.get(snake)


def merge_pe_history(
    *histories: list[dict[str, Any]],
    percentile_method: Optional[str] = None,
) -> list[dict[str, Any]]:
    by_date: dict[str, dict[str, Any]] = {}
    for history in histories:
        for item in history:
            trade_date = str(history_field(item, "tradeDate", "trade_date") or "")
            pe_value = finite_positive(history_field(item, "peTtm", "pe_ttm"), 300)
            percentile = normalize_percentile(history_field(item, "pePercentile", "pe_percentile"))
            method = history_field(item, "percentileMethod", "percentile_method")
            parsed_date = parse_iso_date(trade_date)
            if (
                parsed_date is None or parsed_date > now_beijing().date()
                or pe_value is None or percentile is None or not method
                or (percentile_method and method != percentile_method)
            ):
                continue
            normalized = dict(item)
            normalized.update({
                "tradeDate": parsed_date.isoformat(),
                "peTtm": pe_value,
                "pePercentile": percentile,
                "percentileMethod": method,
                "percentile_method": method,
            })
            by_date[parsed_date.isoformat()] = normalized
    return [by_date[key] for key in sorted(by_date)]


def fmt_pe_percentile(value: Optional[float]) -> str:
    return "不可确认" if value is None else f"{value:.0f}"


def fmt_pe_rank(value: Optional[float]) -> Optional[str]:
    return None if value is None else f"{value:.0f}"


def fmt_baseline_date(value: Optional[str]) -> str:
    parsed = parse_iso_date(value)
    return f"（{parsed.strftime('%m-%d')}）" if parsed else ""


def fmt_pe_change(current: Optional[float], baseline: Optional[float]) -> str:
    if current is None or baseline is None:
        return "不可确认"
    diff = current - baseline
    if abs(diff) < 0.5:
        return "— 0 个百分点"
    if diff > 0:
        return f"↑ +{diff:.0f} 个百分点"
    return f"↓ {diff:.0f} 个百分点"


def pe_observation_on_or_before(
    history: list[dict[str, Any]],
    target_date: date,
) -> Optional[dict[str, Any]]:
    return latest_observation_on_or_before(
        history,
        target_date,
        "tradeDate",
        max_staleness_days=PE_LOOKBACK_DAYS,
    )


def build_pe_context(snapshot: dict[str, Any]) -> dict[str, Any]:
    valuation = snapshot["valuation"]
    current = to_optional_float(valuation.get("pe_percentile"))
    current_date_text = valuation_trade_date(valuation)
    current_date = parse_iso_date(current_date_text)
    if current is None or current_date is None:
        return {
            "current": current,
            "current_date": current_date_text,
            "previous": None,
            "previous_date": None,
            "week_baseline": None,
            "week_baseline_date": None,
            "month_baseline": None,
            "month_baseline_date": None,
            "half_year_baseline": None,
            "half_year_baseline_date": None,
            "year_baseline": None,
            "year_baseline_date": None,
            "three_year_baseline": None,
            "three_year_baseline_date": None,
        }

    method = valuation.get("percentile_method") or valuation.get("percentileMethod")
    history = merge_pe_history(snapshot.get("pe_history", []), percentile_method=method)
    previous = pe_observation_on_or_before(history, current_date - timedelta(days=1))
    week = pe_observation_on_or_before(history, current_date - timedelta(days=7))
    month = pe_observation_on_or_before(history, subtract_calendar_month(current_date))
    half_year = pe_observation_on_or_before(history, subtract_calendar_months(current_date, 6))
    year = pe_observation_on_or_before(history, subtract_years(current_date, 1))
    three_year = pe_observation_on_or_before(history, subtract_years(current_date, 3))

    def value(item: Optional[dict[str, Any]]) -> Optional[float]:
        return to_optional_float(item.get("pePercentile")) if item else None

    def trade_date(item: Optional[dict[str, Any]]) -> Optional[str]:
        return str(item.get("tradeDate")) if item else None

    return {
        "current": current,
        "current_date": current_date_text,
        "previous": value(previous),
        "previous_date": trade_date(previous),
        "week_baseline": value(week),
        "week_baseline_date": trade_date(week),
        "month_baseline": value(month),
        "month_baseline_date": trade_date(month),
        "half_year_baseline": value(half_year),
        "half_year_baseline_date": trade_date(half_year),
        "year_baseline": value(year),
        "year_baseline_date": trade_date(year),
        "three_year_baseline": value(three_year),
        "three_year_baseline_date": trade_date(three_year),
    }


def backend_result(
    resp: requests.Response,
    operation: str,
    parsed_body: Any = _JSON_UNSET,
) -> Optional[dict[str, Any]]:
    if resp.status_code != 200:
        logger.warning("  ⚠️ %s失败: HTTP %s %s", operation, resp.status_code, resp.text[:300])
        return None
    try:
        body = resp.json() if parsed_body is _JSON_UNSET else parsed_body
    except ValueError:
        logger.warning("  ⚠️ %s失败: 后端未返回JSON", operation)
        return None
    if not isinstance(body, dict):
        logger.warning("  ⚠️ %s失败: 后端JSON不是对象", operation)
        return None
    if body.get("code") != 200:
        logger.warning("  ⚠️ %s失败: 业务码 %s %s", operation, body.get('code'), body.get('message', ''))
        return None
    return body


def valuation_percentile_method(etf: dict[str, str]) -> str:
    return etf["percentile_method"]


def fetch_valuation_history(etf: dict[str, str]) -> list[dict[str, Any]]:
    backend_url = os.environ.get("BACKEND_API_URL", "")
    ingest_token = os.environ.get("REPORT_INGEST_TOKEN", "")
    if not backend_url:
        logger.warning("  ⚠️ %s 未配置 BACKEND_API_URL，跳过估值缓存查询", etf['index_name'])
        return []
    if not ingest_token:
        logger.warning("  ⚠️ %s 未配置 REPORT_INGEST_TOKEN，跳过估值缓存查询", etf['index_name'])
        return []
    try:
        resp = http_get(
            f"{backend_url}/api/market-valuations/{etf['valuation_index_code']}/latest",
            params={
                "limit": VALUATION_HISTORY_LIMIT,
                "percentileMethod": valuation_percentile_method(etf),
            },
            headers={"X-Ingest-Token": ingest_token},
            timeout=20,
        )
        body = backend_result(resp, f"{etf['index_name']}估值历史查询")
        return (body.get("data") or []) if body else []
    except Exception as e:
        logger.warning("  ⚠️ %s 估值历史查询失败: %s", etf['index_name'], e)
        return []


def push_valuation_history(snapshot: dict[str, Any]) -> bool:
    backend_url = os.environ.get("BACKEND_API_URL", "")
    ingest_token = os.environ.get("REPORT_INGEST_TOKEN", "")
    if not backend_url or not ingest_token:
        return False
    etf = snapshot["etf"]
    valuation = snapshot["valuation"]
    current_date = valuation_trade_date(valuation)
    current_item = {
        "tradeDate": current_date,
        "peTtm": valuation.get("pe_ttm"),
        "pePercentile": valuation.get("pe_percentile"),
        "percentileMethod": valuation.get("percentile_method") or valuation.get("percentileMethod"),
        "source": valuation.get("source"),
    }
    context = build_pe_context(snapshot)
    wanted_dates = {
        current_date,
        context.get("previous_date"),
        context.get("week_baseline_date"),
        context.get("month_baseline_date"),
        context.get("half_year_baseline_date"),
        context.get("year_baseline_date"),
        context.get("three_year_baseline_date"),
    }
    method = valuation.get("percentile_method") or valuation.get("percentileMethod")
    source_items = merge_pe_history(
        snapshot.get("pe_history", []), [current_item], percentile_method=method
    )
    items = [item for item in source_items if item.get("tradeDate") in wanted_dates]
    if not items:
        logger.warning("  ⚠️ %s 当前估值不完整，跳过历史写入", etf['index_name'])
        return False

    saved = 0
    for item in items:
        trade_date = str(item.get("tradeDate") or "")
        pe_ttm = to_optional_float(item.get("peTtm"))
        percentile = to_optional_float(item.get("pePercentile"))
        if parse_iso_date(trade_date) is None or pe_ttm is None or percentile is None:
            continue
        payload = {
            "indexCode": etf["valuation_index_code"],
            "indexName": valuation["index_name"],
            "peTtm": pe_ttm,
            "pePercentile": percentile,
            "percentileMethod": method,
            "valuationLevel": valuation_level(percentile),
            "tradeDate": trade_date,
            "source": item.get("source") or valuation["source"],
        }
        try:
            resp = requests.post(
                f"{backend_url}/api/market-valuations/ingest",
                json=payload,
                headers={"X-Ingest-Token": ingest_token},
                timeout=30,
            )
            if backend_result(resp, f"{etf['index_name']}估值历史同步"):
                saved += 1
        except Exception as e:
            logger.warning("  ⚠️ %s 估值历史同步失败: %s", etf['index_name'], e)
    if saved:
        logger.info("  ✅ %s 已同步 %s 个估值基准", etf['index_name'], saved)
    return saved == len(items)


def build_snapshot(etf: dict[str, str]) -> dict[str, Any]:
    backend_history = fetch_valuation_history(etf)
    expected_method = valuation_percentile_method(etf)
    valuation_error = None
    try:
        valuation, source_history = fetch_source_valuation(etf, backend_history)
        valuation = validate_valuation(valuation, expected_method)
        valuation["data_status"] = "external"
        valuation["error"] = None
        logger.info("  ✅ %s 估值来自 %s", etf['name'], valuation['source'])
    except Exception as e:
        valuation_error = str(e)
        logger.warning("  ⚠️ %s 主估值源失败: %s", etf['name'], e)
        source_history = []
        cached = merge_pe_history(backend_history, percentile_method=expected_method)
        latest = next((item for item in reversed(cached) if is_fresh_date(
            item.get("tradeDate"), now_beijing().date(), CURRENT_VALUATION_MAX_STALENESS_DAYS
        )), None)
        env_valuation = fetch_valuation_from_env(etf)
        if latest:
            percentile = latest["pePercentile"]
            valuation = validate_valuation({
                "index_name": etf["index_name"],
                "pe_ttm": latest["peTtm"],
                "pe_percentile": percentile,
                "percentile_method": latest["percentileMethod"],
                "valuation_level": valuation_level(percentile),
                "source": f"{latest.get('source') or '后端估值缓存'}（后端缓存）",
                "updated_at": latest["tradeDate"],
            }, expected_method)
            valuation["data_status"] = "cache"
            valuation["error"] = valuation_error
        elif env_valuation.get("pe_ttm") is not None and is_fresh_date(
            valuation_trade_date(env_valuation), now_beijing().date(), CURRENT_VALUATION_MAX_STALENESS_DAYS
        ):
            valuation = validate_valuation(env_valuation, expected_method)
            valuation["data_status"] = "environment"
            valuation["error"] = valuation_error
        else:
            env_error = env_valuation.get("error") or "环境变量不可用"
            valuation = {
                "index_name": etf["index_name"],
                "pe_ttm": None,
                "pe_percentile": None,
                "percentile_method": expected_method,
                "percentileMethod": expected_method,
                "valuation_level": "估值数据不可确认",
                "source": "不可确认",
                "updated_at": None,
                "data_status": "unavailable",
                "error": f"主源: {valuation_error}；后端无同口径有效缓存；{env_error}",
            }
    cached_prices = fetch_cached_etf_prices(etf)
    try:
        quote = fetch_etf_quote(etf)
        quote["data_status"] = "external"
        quote_error = None
    except Exception as e:
        quote_error = str(e)
        quote = quote_from_cached_prices(etf, cached_prices)
        if quote is None:
            raise RuntimeError(f"{etf['name']} 实时行情失败且无新鲜缓存收盘价: {e}") from e
        quote["error"] = quote_error
        logger.info("  ✅ %s 行情使用后端缓存最近确认收盘价", etf['name'])
    premium = (
        fetch_etf_premium(etf, quote)
        if quote.get("data_status") != "cached_close"
        else {
            "premium_rate": None,
            "level": "缓存收盘不计算实时溢价",
            "estimated_nav": None,
            "data_time": "不可确认",
            "source": "不可确认",
            "reference_only": etf_is_qdii(etf),
            "data_status": "stale_source",
            "error": "实时行情失败，缓存收盘不能与实时IOPV比较",
        }
    )
    if etf_is_qdii(etf):
        premium = enrich_premium_with_history(etf, premium, quote)
    return {
        "etf": etf,
        "quote": quote,
        "price_context": fetch_price_context(etf, quote, cached_prices),
        "premium": premium,
        "valuation": valuation,
        "pe_history": merge_pe_history(
            backend_history, source_history, percentile_method=expected_method
        ),
    }


def sanitize_report(report: str) -> str:
    report = report.replace(f"> {DISCLAIMER}", "").replace(DISCLAIMER, "")
    return re.sub(r"\n{3,}", "\n\n", report).rstrip()


def summarize_a_share_error(error: Any) -> str:
    text = str(error or "").strip()
    if re.search(r"\b(502|Bad Gateway)\b", text, re.I):
        return "行情列表源网关繁忙（502）"
    if re.search(r"\b(429|503|504)\b", text):
        return "行情列表源暂时不可用"
    cleaned = re.sub(r"https?://\S+", "", text)
    cleaned = re.sub(r"\s+", " ", cleaned).strip(" :;,.。")
    if len(cleaned) > 60:
        cleaned = cleaned[:57] + "..."
    return cleaned or "行情列表源暂不可用"


def sina_row_to_stock(row: dict[str, Any]) -> dict[str, Any]:
    """新浪一行 → 打分用的标准形态。

    新浪的 `mktcap` 单位是**万元**，其余价格/金额字段都是元，所以市值要乘一万。
    量比、主力净流入、60 日涨幅这几个键新浪不提供，**保留为 None 而不是删掉**：
    下游打分对它们的写法是「缺了按最低档算」（`(stock["volume_ratio"] or 0)`），
    键一旦不存在就会变成 KeyError。
    """
    market_cap = finite_positive(row.get("mktcap"))
    return {
        "code": str(row.get("code") or ""),
        "name": str(row.get("name") or ""),
        "latest_price": finite_positive(row.get("trade")),
        "pct_change": to_optional_float(row.get("changepercent")),
        "amount": finite_positive(row.get("amount")),
        "turnover_rate": to_optional_float(row.get("turnoverratio")),
        "pe_dynamic": finite_positive(row.get("per")),
        "volume_ratio": None,
        "high": finite_positive(row.get("high")),
        "low": finite_positive(row.get("low")),
        "total_market_cap": (
            market_cap * A_SHARE_SINA_MARKET_CAP_UNIT if market_cap is not None else None
        ),
        "pb": finite_positive(row.get("pb")),
        "pct_change_60d": None,
        "pct_change_ytd": None,
        "main_net_inflow": None,
    }


def fetch_a_share_candidates_from_sina() -> list[dict[str, Any]]:
    resp = http_get(
        "https://vip.stock.finance.sina.com.cn/quotes_service/api/json_v2.php/Market_Center.getHQNodeData",
        params={
            "page": 1,
            "num": A_SHARE_PAGE_SIZE,
            "sort": "amount",
            "asc": 0,
            "node": "hs_a",
            "symbol": "",
            "_s_r_a": "page",
        },
        timeout=(3, 10),
        headers=A_SHARE_SINA_HEADERS,
    )
    resp.raise_for_status()
    try:
        body = resp.json()
    except ValueError:
        body = json.loads(resp.content.decode("gbk", errors="replace"))
    if not isinstance(body, list):
        raise RuntimeError("新浪A股候选响应不是列表")
    items = [sina_row_to_stock(row) for row in body if isinstance(row, dict)]
    if body and not items:
        raise RuntimeError("新浪A股候选响应无法识别")
    return items


A_SHARE_SOURCE_SINA = "新浪财经A股行情"


def fetch_a_share_candidate_pool() -> tuple[list[dict[str, Any]], str]:
    """A 股候选的来源。**现在只有新浪一个。**

    <h2>东财那条路为什么删了</h2>

    原来首选东财 clist（`push2*.eastmoney.com/api/qt/clist/get`），失败再退到新浪。
    实测下来它有两个问题叠在一起：

    1. **它会被封。** 东财按 IP、按接口限流这个接口族；同一台机器上「低估精选」
       用的正是这族接口，两边互相把封禁推得更深。
    2. **它的取数形态天然放大调用量。** 一次要「3 个域名轮流试组合请求，
       全失败再按 3 个板块各拉一页」，单次最多十几次外呼，而且**每天都打**——
       即使每次都失败。封禁期间这些请求换不来任何数据，只是在续期。

    新浪这条路的**口径与之完全相同**：`node=hs_a&sort=amount&asc=0&num=100`，
    同样是「按成交额降序的前 100 只」，所以结果口径不变，不需要改任何筛选或打分。
    代价是量比、主力净流入、60 日涨幅这三个字段新浪不提供——它们本来就只影响
    打分里的小权重项，按缺失处理，行为与之前走新浪兜底时一致。

    保留这个函数（而不是让调用方直接调新浪）是为了保住「来源」这个标签：
    报告要写明数据来自哪里，这比一个能省掉的间接层重要。
    """
    try:
        items = fetch_a_share_candidates_from_sina()
    except Exception as e:
        logger.warning("  ⚠️ %s失败: %s", A_SHARE_SOURCE_SINA, e)
        raise RuntimeError(f"{A_SHARE_SOURCE_SINA}: {e}") from e
    logger.info("  ✅ A股候选列表来自 %s（%s 条）", A_SHARE_SOURCE_SINA, len(items))
    return items, A_SHARE_SOURCE_SINA


def fetch_a_share_candidates() -> list[dict[str, Any]]:
    items, _source = fetch_a_share_candidate_pool()
    return items


def is_a_share_candidate(stock: dict[str, Any]) -> bool:
    name = stock["name"].upper()
    return bool(
        stock["code"] and stock["name"]
        and not any(keyword in name for keyword in A_SHARE_BANNED_NAME_KEYWORDS)
        and stock["latest_price"] is not None and stock["latest_price"] > 2
        and stock["pct_change"] is not None and abs(stock["pct_change"]) <= A_SHARE_MAX_ABS_PCT_CHANGE
        and stock["amount"] is not None and stock["amount"] >= A_SHARE_MIN_AMOUNT
        and stock["total_market_cap"] is not None and stock["total_market_cap"] >= A_SHARE_MIN_MARKET_CAP
        and stock["pe_dynamic"] is not None and stock["pe_dynamic"] <= 80
        and stock["pb"] is not None and stock["pb"] <= 10
        and stock["turnover_rate"] is not None and 0.3 <= stock["turnover_rate"] <= 8
    )


def score_a_share(stock: dict[str, Any]) -> float:
    liquidity = min(stock["amount"] / 2_000_000_000, 1) * 30
    size = min(stock["total_market_cap"] / 80_000_000_000, 1) * 20
    stability = max(0, 1 - abs(stock["pct_change"]) / A_SHARE_MAX_ABS_PCT_CHANGE) * 15
    valuation = max(0, 1 - stock["pe_dynamic"] / 80) * 10 + max(0, 1 - stock["pb"] / 10) * 5
    volume = 10 if 0.8 <= (stock["volume_ratio"] or 0) <= 2.5 else 3
    inflow = 5 if (stock["main_net_inflow"] or 0) > 0 else 0
    trend_60d = stock["pct_change_60d"]
    trend = 10 if trend_60d is not None and -10 <= trend_60d <= 30 else 3
    return liquidity + size + stability + valuation + volume + inflow + trend


def a_share_observation(stock: dict[str, Any]) -> dict[str, str]:
    reasons = [
        f"成交额 {stock['amount'] / 100_000_000:.1f} 亿",
        f"PE {stock['pe_dynamic']:.1f}、PB {stock['pb']:.1f}",
    ]
    if (stock["main_net_inflow"] or 0) > 0:
        reasons.append(f"主力流入 {stock['main_net_inflow'] / 10_000:.0f} 万")
    day_change = stock["pct_change"] or 0
    trend_60d = stock["pct_change_60d"]
    if day_change > 0 and trend_60d is not None and trend_60d > 0:
        trend = "量价偏强，若站稳低点或延续。"
    elif day_change < 0 and trend_60d is not None and trend_60d < 0:
        trend = "短中期偏弱，需放量收复高点。"
    else:
        trend = "短期偏震荡，看量能与高低点。"
    risks = []
    if stock["pe_dynamic"] > 50 or stock["pb"] > 6:
        risks.append("估值偏高")
    if abs(day_change) >= 4:
        risks.append("单日波动较大")
    if (stock["main_net_inflow"] or 0) < 0:
        risks.append("主力资金净流出")
    if trend_60d is not None and trend_60d > 30:
        risks.append("近60日涨幅较大")
    if not risks:
        risks.append("未覆盖基本面与公告")
    return {
        "name": stock["name"],
        "code": stock["code"],
        "reason": "；".join(reasons) + "。",
        "trend": trend,
        "risk": "；".join(risks) + "。",
    }


def build_a_share_observations() -> AShareObservationResult:
    try:
        stocks, source = fetch_a_share_candidate_pool()
        candidates = [stock for stock in stocks if is_a_share_candidate(stock)]
        candidates.sort(key=score_a_share, reverse=True)
        picks = candidates[:A_SHARE_PICK_COUNT]
        status = "available" if picks else "empty"
        logger.info("  ✅ A股观察候选筛选完成：%s 只，来源 %s", len(picks), source)
        return {
            "status": status,
            "items": [a_share_observation(stock) for stock in picks],
            "source": source,
            "error": None,
        }
    except Exception as e:
        logger.warning("  ⚠️ A股观察候选抓取失败: %s", e)
        return {
            "status": "provider_error",
            "items": [],
            "source": "不可确认",
            "error": summarize_a_share_error(e),
        }


def etf_short_name(snapshot: dict[str, Any]) -> str:
    return snapshot["etf"]["name"].split()[0]


def data_status_label(status: Optional[str]) -> str:
    return {
        "external": "外部数据已校验",
        "live": "外部数据已校验",
        "external_cached": "外部数据已校验并写入缓存",
        "cache": "后端缓存",
        "cached_close": "后端缓存最近确认收盘",
        "environment": "显式配置数据",
        "unavailable": "不可确认",
    }.get(status or "", status or "未知")


def percentile_method_label(method: Optional[str]) -> str:
    return {
        CSI_PE_TTM_ROLLING_10Y: "中证 PE(TTM) 滚动10年分位",
        DANJUAN_PE_TTM_PROVIDER: "蛋卷提供方 PE(TTM) 分位",
    }.get(method or "", method or "不可确认")


def valuation_revision_note(snapshot: dict[str, Any]) -> Optional[str]:
    valuation = snapshot["valuation"]
    current_date = parse_iso_date(valuation_trade_date(valuation))
    current_pe = finite_positive(valuation.get("pe_ttm"), 300)
    current_percentile = normalize_percentile(valuation.get("pe_percentile"))
    method = valuation.get("percentile_method") or valuation.get("percentileMethod")
    if current_date is None or current_pe is None or current_percentile is None or not method:
        return None
    history = merge_pe_history(snapshot.get("pe_history", []), percentile_method=method)
    previous = pe_observation_on_or_before(history, current_date - timedelta(days=1))
    if not previous:
        return None
    previous_pe = finite_positive(previous.get("peTtm"), 300)
    previous_percentile = normalize_percentile(previous.get("pePercentile"))
    if previous_pe is None or previous_percentile is None:
        return None
    pe_change = (current_pe / previous_pe - 1) * 100
    percentile_change = current_percentile - previous_percentile
    if abs(pe_change) < 10 and abs(percentile_change) < 20:
        return None
    return (
        f"相较 {previous['tradeDate']}，PE变化 {pe_change:+.1f}%、分位变化 "
        f"{percentile_change:+.0f} 个百分点；幅度较大，可能包含数据源成分、盈利或历史样本修订，"
        "需结合后续同口径数据复核。"
    )


def snapshot_data_issues(snapshot: dict[str, Any]) -> list[str]:
    issues = []
    for label, item in (
        ("行情", snapshot["quote"]),
        ("价格历史", snapshot["price_context"]),
        ("估值", snapshot["valuation"]),
        ("溢折价", snapshot["premium"]),
    ):
        if item.get("error"):
            issues.append(f"{label}：{item['error']}")
        elif item.get("data_status") == "unavailable":
            issues.append(f"{label}：不可确认")
    revision = valuation_revision_note(snapshot)
    if revision:
        issues.append(f"估值异常：{revision}")
    return issues


def format_conclusion_line(snapshot: dict[str, Any], memo: Any) -> str:
    quote = snapshot["quote"]
    valuation = snapshot["valuation"]
    note = ""
    if memo["action"] == "无法判断":
        note = "，主数据不足不下动作"
    elif memo["vetoes"]:
        note = f"，{memo['vetoes'][0]}"
    return (
        f"- {etf_short_name(snapshot)}：{memo['action']}｜"
        f"{fmt_compact_price(quote.get('latest_price')) or '不可确认'}｜"
        f"PE {fmt_number(valuation.get('pe_ttm'), 2)}｜"
        f"分位 {fmt_pe_percentile(valuation.get('pe_percentile'))}{note}"
    )


def format_lead_conclusion(snapshots: list[dict[str, Any]], memos: list[Any]) -> list[str]:
    lines = ["## 先看结论"]
    lines.extend(format_conclusion_line(snapshot, memo) for snapshot, memo in zip(snapshots, memos))
    return lines


def format_price_change_section(snapshots: list[dict[str, Any]]) -> list[str]:
    lines = ["## ETF变化"]
    for snapshot in snapshots:
        quote = snapshot["quote"]
        context = snapshot["price_context"]
        current = quote.get("latest_price")
        lines.extend([
            f"### {etf_short_name(snapshot)}",
            "- " + join_compact_lookbacks(fmt_compact_price(current), [
                ("昨", fmt_compact_price(context.get("previous_close")), fmt_compact_pct_change(
                    quote.get("pct_change") if quote.get("pct_change") is not None
                    else pct_return(current, context.get("previous_close"))
                )),
                ("周", fmt_compact_price(context.get("week_baseline")), fmt_compact_pct_change(context.get("week_pct_change"))),
                ("月", fmt_compact_price(context.get("month_baseline")), fmt_compact_pct_change(context.get("month_pct_change"))),
                ("半年", fmt_compact_price(context.get("half_year_baseline")), fmt_compact_pct_change(context.get("half_year_pct_change"))),
                ("一年", fmt_compact_price(context.get("year_baseline")), fmt_compact_pct_change(context.get("year_pct_change"))),
                ("三年", fmt_compact_price(context.get("three_year_baseline")), fmt_compact_pct_change(context.get("three_year_pct_change"))),
            ]),
        ])
    return lines


def _pct_delta(current: Optional[float], baseline: Optional[float]) -> Optional[str]:
    if current is None or baseline is None:
        return None
    return fmt_compact_pct_change(current - baseline)


def format_pe_change_section(snapshots: list[dict[str, Any]]) -> list[str]:
    lines = ["## PE分位变化"]
    for snapshot in snapshots:
        pe_context = build_pe_context(snapshot)
        current = pe_context["current"]
        lines.extend([
            f"### {etf_short_name(snapshot)}",
            "- " + join_compact_lookbacks(fmt_pe_percentile(current), [
                ("昨", fmt_pe_rank(pe_context.get("previous")), _pct_delta(current, pe_context.get("previous"))),
                ("周", fmt_pe_rank(pe_context.get("week_baseline")), _pct_delta(current, pe_context.get("week_baseline"))),
                ("月", fmt_pe_rank(pe_context.get("month_baseline")), _pct_delta(current, pe_context.get("month_baseline"))),
                ("半年", fmt_pe_rank(pe_context.get("half_year_baseline")), _pct_delta(current, pe_context.get("half_year_baseline"))),
                ("一年", fmt_pe_rank(pe_context.get("year_baseline")), _pct_delta(current, pe_context.get("year_baseline"))),
                ("三年", fmt_pe_rank(pe_context.get("three_year_baseline")), _pct_delta(current, pe_context.get("three_year_baseline"))),
            ]),
        ])
    return lines


def format_premium_change_section(snapshots: list[dict[str, Any]]) -> list[str]:
    qdii_snapshots = [snapshot for snapshot in snapshots if etf_is_qdii(snapshot["etf"])]
    if not qdii_snapshots:
        return []
    lines = ["## 溢价变化"]
    for snapshot in qdii_snapshots:
        premium = snapshot["premium"]
        current = current_premium_rate(premium)
        lines.extend([
            f"### {etf_short_name(snapshot)}",
            "- " + join_compact_lookbacks(fmt_plain_pct(current), [
                ("昨", fmt_plain_pct(premium.get("previous_rate")), _pct_delta(current, premium.get("previous_rate"))),
                ("周", fmt_plain_pct(premium.get("week_rate")), _pct_delta(current, premium.get("week_rate"))),
                ("月", fmt_plain_pct(premium.get("month_rate")), _pct_delta(current, premium.get("month_rate"))),
                ("半年", fmt_plain_pct(premium.get("half_year_rate")), _pct_delta(current, premium.get("half_year_rate"))),
                ("一年", fmt_plain_pct(premium.get("year_rate")), _pct_delta(current, premium.get("year_rate"))),
                ("三年", fmt_plain_pct(premium.get("three_year_rate")), _pct_delta(current, premium.get("three_year_rate"))),
            ]),
        ])
    return lines


def report_needs_iopv_refresh(snapshots: list[dict[str, Any]]) -> bool:
    for snapshot in snapshots:
        premium = snapshot.get("premium") or {}
        if premium.get("error"):
            return True
        if premium.get("data_status") in ("provider_error", "stale_source", "unavailable"):
            return True
        if "IOPV" in str(premium.get("level") or ""):
            return True
    return False


def format_a_share_section(stock_observations: Optional[AShareObservationResult]) -> list[str]:
    lines = ["## A股观察候选"]
    observation_result = stock_observations or {
        "status": "provider_error", "items": [], "source": "不可确认", "error": "未取得候选数据"
    }
    if observation_result.get("status") == "available":
        for stock in observation_result.get("items", []):
            lines.append(
                f"- **{stock['name']}（{stock['code']}）**：{stock['reason']}"
                f" 趋势：{stock['trend']} 风险：{stock['risk']}"
            )
    elif observation_result.get("status") == "empty":
        lines.append("- 数据源正常，未筛出合格候选。")
    else:
        error = summarize_a_share_error(observation_result.get("error") or "候选数据源不可用")
        lines.append(f"- 候选数据源异常：{error}。")
    return lines


def report_title(edition: str) -> str:
    today = now_beijing().strftime("%Y-%m-%d")
    return f"> **ETF 行情日报 · {today}（{edition_label(edition)}）**"


def build_programmatic_report(
    snapshots: list[dict[str, Any]],
    edition: str,
    stock_observations: Optional[AShareObservationResult] = None,
) -> str:
    memos = [analyze_snapshot(snapshot) for snapshot in snapshots]
    premium_section = format_premium_change_section(snapshots)
    lines = [
        report_title(edition),
        "",
        *format_lead_conclusion(snapshots, memos),
        "",
        *format_price_change_section(snapshots),
        "",
        *format_pe_change_section(snapshots),
    ]
    if premium_section:
        lines.extend(["", *premium_section])
    lines.extend(["", *format_a_share_section(stock_observations)])
    body = "\n".join(lines)
    if report_needs_iopv_refresh(snapshots):
        body += f"\n\n{ETF_REFRESH_MARKER}"
    return sanitize_report(body)


def build_wechat_report(
    snapshots: list[dict[str, Any]],
    edition: str,
    stock_observations: Optional[AShareObservationResult] = None,
) -> str:
    memos = [analyze_snapshot(snapshot) for snapshot in snapshots]
    premium_section = format_premium_change_section(snapshots)
    lines = [
        report_title(edition),
        "",
        *format_lead_conclusion(snapshots, memos),
        "",
        *format_price_change_section(snapshots),
        "",
        *format_pe_change_section(snapshots),
    ]
    if premium_section:
        lines.extend(["", *premium_section])
    lines.extend(["", *format_a_share_section(stock_observations)])
    return sanitize_report("\n".join(lines))


def build_fallback_report(snapshots: list[dict[str, Any]], edition: str, reason: str) -> str:
    degraded = [dict(snapshot) for snapshot in snapshots]
    if degraded:
        degraded[0] = dict(degraded[0])
        degraded[0]["price_context"] = dict(degraded[0]["price_context"])
        degraded[0]["price_context"]["error"] = reason
    return build_programmatic_report(degraded, edition)


def colorize_wework_changes(text: str) -> str:
    def paint(match: re.Match[str]) -> str:
        token = match.group(1)
        body = token.replace("↑", "").replace("↓", "").strip()
        if body.startswith("+"):
            return f'<font color="warning">{token}</font>'
        if body.startswith("-"):
            return f'<font color="info">{token}</font>'
        return f'<font color="comment">{token}</font>'
    return SIGNED_CHANGE_TOKEN.sub(paint, text)


def _is_wework_lead_title(stripped: str) -> bool:
    if stripped.startswith("# "):
        return True
    return bool(re.match(r"^>\s*\*\*.+\*\*\s*$", stripped) and ("日报" in stripped or "简报" in stripped))


def _shorten_wework_trend_clause(text: str) -> str:
    label = "趋势："
    start = text.find(label)
    if start < 0:
        return text
    from_ = start + len(label)
    risk = text.find("风险：", from_)
    end = risk if risk >= 0 else len(text)
    body = text[from_:end].strip()
    if "；" in body:
        body = body.split("；", 1)[0] + "。"
    suffix = text[risk:] if risk >= 0 else ""
    gap = "" if body.endswith("。") or body.endswith(" ") or not suffix else " "
    return text[:from_] + body + gap + suffix


def compact_wework_a_share_line(line: str, tight: bool = False) -> str:
    text = (
        line.replace("动态PE ", "PE ")
        .replace("亿元", "亿")
        .replace("万元", "万")
        .replace("主力净流入", "主力流入")
    )
    text = _shorten_wework_trend_clause(text)
    text = text.replace(
        "风险：机械筛选未覆盖基本面、公告和行业事件。",
        "风险：未覆盖基本面与公告。",
    )
    if tight:
        text = re.sub(r"趋势：[^。]*。\s*", "", text)
        text = re.sub(r"风险：.*$", "", text).rstrip()
    return text


def _render_wework_lines(md_text: str, tight_a_share: bool = False) -> list[str]:
    out = []
    leading = True
    section = ""
    for line in md_text.split("\n"):
        stripped = line.strip()
        if not stripped:
            if not leading:
                out.append("")
            continue
        if stripped.startswith("### "):
            converted = f"**{stripped[4:]}**"
        elif stripped.startswith("## "):
            section = stripped[3:]
            converted = f"> **{section}**"
        elif stripped.startswith("# "):
            converted = f"> **{stripped[2:]}**"
        elif stripped.startswith("|") and stripped.endswith("|"):
            continue
        else:
            converted = stripped
            if "A股观察" in section:
                converted = compact_wework_a_share_line(converted, tight_a_share)
        if leading and _is_wework_lead_title(stripped):
            continue
        leading = False
        out.append(colorize_wework_changes(converted))
    return out


def convert_to_wework_markdown(md_text: str) -> str:
    md_text = re.sub(r"<!--.*?-->", "", md_text, flags=re.S)
    out = _render_wework_lines(md_text, tight_a_share=False)
    result = "\n".join(out)
    max_bytes = 4096
    if len(result.encode("utf-8")) <= max_bytes:
        return result

    out = _render_wework_lines(md_text, tight_a_share=True)
    result = "\n".join(out)
    if len(result.encode("utf-8")) <= max_bytes:
        return result

    marker = "> ...(内容已截断)"
    prefix = list(out)
    truncated = "\n".join([*prefix, "", marker])
    while len(truncated.encode("utf-8")) > max_bytes and prefix:
        prefix.pop()
        truncated = "\n".join([*prefix, "", marker] if prefix else [marker])
    return truncated


def push_to_wechat(content: str, webhook_url: str, max_attempts: int = 3) -> bool:
    payload = {"msgtype": "markdown", "markdown": {"content": content}}
    headers = {"Content-Type": "application/json; charset=utf-8"}
    for attempt in range(max_attempts):
        try:
            resp = requests.post(webhook_url, json=payload, headers=headers, timeout=15)
            try:
                data = resp.json()
            except ValueError:
                data = None
            errcode = data.get("errcode") if isinstance(data, dict) else None
            if resp.status_code == 200 and errcode == 0:
                logger.info("✅ ETF 企业微信推送成功 (%s bytes)", len(content.encode('utf-8')))
                return True
            logger.error("❌ ETF 企业微信推送失败: HTTP %s, errcode=%s", resp.status_code, errcode)
            if resp.status_code not in RETRYABLE_STATUS_CODES and errcode not in WECHAT_RETRYABLE_ERRCODES:
                return False
        except (requests.ConnectionError, requests.Timeout) as e:
            logger.warning("⚠️ ETF 企业微信推送失败: %s", _redact_webhook_url(e))
        except requests.RequestException as e:
            logger.error("❌ ETF 企业微信推送失败且不可重试: %s: %s", type(e).__name__, _redact_webhook_url(e))
            return False
        if attempt < max_attempts - 1:
            time.sleep(attempt + 1)
    return False


def record_ops_delivery(edition, report_date, success=True, channel_type="wechat", error_message=None):
    backend_url = os.environ.get("BACKEND_API_URL", "")
    ingest_token = os.environ.get("REPORT_INGEST_TOKEN", "")
    if not backend_url or not ingest_token:
        return False
    try:
        resp = requests.post(
            f"{backend_url.rstrip('/')}/api/reports/record-delivery",
            json={
                "edition": edition,
                "reportDate": report_date,
                "channelType": channel_type,
                "success": success,
                "errorMessage": error_message,
            },
            headers={"X-Ingest-Token": ingest_token},
            timeout=(5, 15),
        )
        try:
            body = resp.json()
        except ValueError:
            body = None
        ok = resp.status_code == 200 and isinstance(body, dict) and body.get("code") == 200
        if ok:
            logger.info("  📝 已记入投递记录 %s", body.get('data'))
        else:
            logger.warning("  ⚠️ 投递记录写入失败: HTTP %s", resp.status_code)
        return ok
    except requests.RequestException as e:
        logger.warning("  ⚠️ 投递记录写入失败: %s", e)
        return False


def push_to_backend(
    edition: str,
    report_date: str,
    title: str,
    content: str,
    summary: str,
    run_id: str,
) -> bool:
    backend_url = os.environ.get("BACKEND_API_URL", "")
    ingest_token = os.environ.get("REPORT_INGEST_TOKEN", "")
    if not backend_url:
        logger.warning("  ⚠️ 未配置 BACKEND_API_URL，跳过后端存储")
        return False
    if not ingest_token:
        logger.warning("  ⚠️ 未配置 REPORT_INGEST_TOKEN，跳过后端存储")
        return False

    payload = {
        "edition": edition,
        "reportDate": report_date,
        "title": title,
        "content": content[:30000],
        "summary": summary,
        "runId": run_id,
    }
    for attempt in range(3):
        try:
            resp = requests.post(
                f"{backend_url}/api/reports/ingest",
                json=payload,
                headers={"X-Ingest-Token": ingest_token},
                timeout=(4, 15),
            )
            try:
                parsed_body = resp.json()
            except ValueError:
                parsed_body = None
            body = backend_result(resp, "ETF报告同步", parsed_body)
            if body is not None:
                logger.info("  ✅ ETF 报告已同步到后端（第 %s 次尝试）", attempt + 1)
                return True
            business_code = parsed_body.get("code") if isinstance(parsed_body, dict) else None
            retryable = resp.status_code in RETRYABLE_STATUS_CODES or (
                resp.status_code == 200 and isinstance(business_code, int) and business_code >= 500
            )
            if not retryable:
                return False
        except (requests.ConnectionError, requests.Timeout) as e:
            logger.warning("  ⚠️ 后端 API 同步失败: %s", e)
        except requests.RequestException as e:
            logger.warning("  ⚠️ 后端 API 同步失败且不可重试: %s", e)
            return False
        if attempt < 2:
            time.sleep(attempt + 1)
    return False


def build_summary(snapshots: list[dict[str, Any]]) -> str:
    parts = []
    for snapshot in snapshots:
        quote = snapshot["quote"]
        valuation = snapshot["valuation"]
        memo = analyze_snapshot(snapshot)
        parts.append(
            f"{etf_short_name(snapshot)}截至{quote.get('data_time') or '不可确认'} "
            f"{fmt_change_pct(quote.get('pct_change'))}，PE {fmt_number(valuation.get('pe_ttm'), 2)}，"
            f"分位 {fmt_pe_percentile(valuation.get('pe_percentile'))}，"
            f"估值状态 {data_status_label(valuation.get('data_status'))}，"
            f"仓位备忘 {memo['action']}"
        )
    return "；".join(parts) + "。"


def unavailable_snapshot(etf: dict[str, str], error: str) -> dict[str, Any]:
    method = valuation_percentile_method(etf)
    return {
        "etf": etf,
        "quote": {
            "latest_price": None,
            "previous_close": None,
            "pct_change": None,
            "data_time": "不可确认",
            "source": "不可确认",
            "data_status": "unavailable",
            "error": error,
        },
        "price_context": empty_price_context(error),
        "premium": {
            "premium_rate": None,
            "level": "不可确认",
            "estimated_nav": None,
            "data_time": "不可确认",
            "source": "不可确认",
            "reference_only": etf_is_qdii(etf),
            "data_status": "unavailable",
            "error": error,
        },
        "valuation": {
            "index_name": etf["index_name"],
            "pe_ttm": None,
            "pe_percentile": None,
            "percentile_method": method,
            "percentileMethod": method,
            "valuation_level": "估值数据不可确认",
            "source": "不可确认",
            "updated_at": None,
            "data_status": "unavailable",
            "error": error,
        },
        "pe_history": [],
    }


def sync_price_history() -> bool:
    if not os.environ.get("BACKEND_API_URL") or not os.environ.get("REPORT_INGEST_TOKEN"):
        logger.error("❌ sync_only 需要 BACKEND_API_URL 和 REPORT_INGEST_TOKEN")
        return False
    success = True
    completed_cutoff = {"data_time": now_beijing().strftime("%Y-%m-%d %H:%M:%S")}
    for etf in ETF_LIST:
        try:
            prices = fetch_etf_daily_prices(etf)
            if not push_etf_price_history(etf, prices, completed_cutoff):
                raise RuntimeError("后端批量写入失败")
            cached = select_cached_price_series(fetch_cached_etf_prices(etf))
            completed = [
                item for item in prices
                if parse_iso_date(item.get("date")) < now_beijing().date()
            ]
            expected_dates = {item["date"] for item in completed}
            cached_dates = {item["date"] for item in cached}
            if (
                not completed
                or not cached
                or cached[-1]["date"] != completed[-1]["date"]
                or cached[-1]["source"] != completed[-1]["source"]
                or not expected_dates.issubset(cached_dates)
            ):
                raise RuntimeError("回读缓存未覆盖本次同来源回填数据")
            logger.info(
                "  ✅ %s 已回填并确认 %s 条价格，截至 %s，来源 %s",
                etf['name'], len(completed), cached[-1]['date'], cached[-1]['source']
            )
        except Exception as e:
            success = False
            logger.exception("  ❌ %s 价格历史回填失败: %s", etf['name'], e)
    return success


def env_enabled(name: str) -> bool:
    return os.environ.get(name, "").lower() in ("1", "true", "yes")


def should_skip_weekend_report(current_time: datetime, dry_run: bool) -> bool:
    return current_time.weekday() >= 5 and not dry_run and not env_enabled("ETF_FORCE_RUN")


def main() -> None:
    current_time = now_beijing()
    today = current_time.strftime("%Y-%m-%d")
    edition = detect_edition()
    label = edition_label(edition)
    report_file = f"ETF市场数据简报_{today}（{label}）.md"

    logger.info("\n%s", "=" * 50)
    logger.info("📈 ETF 市场数据简报 · %s（%s）", today, label)
    logger.info("%s\n", "=" * 50)

    webhook_url = os.environ.get("ETF_WECHAT_WEBHOOK", "")
    backend_configured = bool(os.environ.get("BACKEND_API_URL") and os.environ.get("REPORT_INGEST_TOKEN"))
    dry_run = env_enabled("ETF_DRY_RUN")
    sync_only = env_enabled("ETF_SYNC_ONLY")
    if sync_only:
        logger.info("📡 正在回填 ETF 价格历史...")
        if not sync_price_history():
            sys.exit(1)
        logger.info("\n✅ ETF 价格历史回填完成！(%s)", now_beijing().strftime('%H:%M:%S'))
        return
    if env_enabled("ETF_POOL_SYNC_ONLY"):
        # 指数池的手动入口。放在这里是为了跟 ETF_SYNC_ONLY 一样能用手动工作流触发；
        # 生产上的每日触发在 poll_loop，**不能挂在下面的订阅到期分支上**——没订阅的
        # 部署也要刷新池子，否则「低估精选」整天拿的都是昨天的数。
        import index_pool_sync
        logger.info("📡 正在同步指数池（估值 + 代表 ETF 日线）...")
        if not index_pool_sync.sync_index_pool(force=env_enabled("INDEX_POOL_FORCE")):
            logger.error("❌ 指数池同步失败")
            sys.exit(1)
        return
    if should_skip_weekend_report(current_time, dry_run):
        # 周末休市是设计内的正常路径，不是降级，所以给 info：error.log 只留真正的问题
        logger.info("ℹ️ 周末无交易，默认跳过 ETF 日报抓取与推送")
        return
    if not webhook_url and not backend_configured and not dry_run:
        logger.error("❌ 缺少 ETF_WECHAT_WEBHOOK，且未配置后端入库")
        sys.exit(1)

    logger.info("📡 正在抓取 ETF 行情...")
    snapshots = []
    for etf in ETF_LIST:
        try:
            snapshots.append(build_snapshot(etf))
        except Exception as e:
            logger.exception("  ❌ %s 数据不可确认，保留降级报告: %s", etf['name'], e)
            snapshots.append(unavailable_snapshot(etf, str(e)))

    if dry_run:
        logger.warning("🧪 ETF_DRY_RUN 已开启，跳过估值历史写入")
    else:
        logger.info("📡 正在同步估值历史...")
        for snapshot in snapshots:
            if push_valuation_history(snapshot):
                snapshot["pe_history"] = merge_pe_history(
                    snapshot.get("pe_history", []),
                    fetch_valuation_history(snapshot["etf"]),
                )

    logger.info("📡 正在筛选两只 A 股观察候选...")
    stock_observations = build_a_share_observations()
    report = build_programmatic_report(snapshots, edition, stock_observations)

    if dry_run:
        logger.warning("🧪 ETF_DRY_RUN 已开启，跳过本地报告文件写入")
    else:
        try:
            with open(report_file, "w", encoding="utf-8") as f:
                f.write(report)
            logger.info("💾 已保存: %s", report_file)
        except OSError as e:
            logger.warning("⚠️ 本地报告文件保存失败（不影响后续入库与推送）: %s", e)

    wx_content = convert_to_wework_markdown(build_wechat_report(snapshots, edition, stock_observations))
    run_id = os.environ.get("GITHUB_RUN_ID", "local")
    title = f"【ETF市场数据简报{label}】沪深300ETF / 纳指100ETF / 标普500ETF {today}"
    if dry_run:
        logger.warning("🧪 ETF_DRY_RUN 已开启，跳过后端报告存储和企业微信推送")
        logger.info("%s", wx_content)
    elif backend_configured:
        if not push_to_backend(edition, today, title, report, build_summary(snapshots), run_id):
            logger.error("❌ ETF 报告同步到后端失败，本次不继续推送")
            sys.exit(1)
        logger.warning("📬 推送由后端订阅渠道负责，跳过脚本直推企业微信")
    else:
        if not push_to_wechat(wx_content, webhook_url):
            logger.error("❌ ETF 企业微信推送失败")
            sys.exit(1)
        record_ops_delivery(edition, today, success=True)

    logger.info("\n✅ 市场观察完成！(%s)", now_beijing().strftime('%H:%M:%S'))


def generate_and_ingest() -> bool:
    """poller 入口：生成并入库公共 ETF 报。有后端时不直推企业微信。"""
    try:
        main()
    except SystemExit as exc:
        return exc.code in (0, None)
    return True


if __name__ == "__main__":
    main()
