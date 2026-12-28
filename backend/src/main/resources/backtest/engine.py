# -*- coding: utf-8 -*-
"""BriefMind ETF 日频策略沙箱回测撮合引擎。

核心纪律：
1. **严格防未来函数**：``StrategyContext`` 中所有行情与估值查询均通过 ``bisect_right``
   硬截断至当前回测交易日 ``<= today``，策略代码在物理上无法读取未来任何一天的数据。
2. **A 股 ETF 真实撮合**：
   - 支持 ``NEXT_OPEN``（T 日收盘出信号 -> T+1 开盘价 ± 滑点成交，默认推荐）与
     ``SAME_CLOSE``（T 日收盘价 ± 滑点成交）两种模式；
   - 买入按 ``lot_size``（默认 100 份）向下取整；
   - 默认启用 ``T+1``（当日新买份额次一交易日方可卖出；跨境/黄金 ETF 可在面板切 ``T+0``）；
   - 停牌日（当日无成交数据）与一字涨跌停（``high == low`` 且触及涨跌停阈值）自动拦截无法成交方向；
   - 组合调仓 ``order_weights`` 自动**先卖超配回收现金，再买低配**，并对满仓权重预留手续费+滑点安全垫。
3. **三维净值对照**：同步计算「策略净值」「选定基准 ETF 净值」「标的池等权买入并持有净值」。
"""

from __future__ import annotations

import bisect
import builtins
import math
import traceback
from dataclasses import dataclass, field
from types import SimpleNamespace
from typing import Any

from . import indicators
from .sandbox_ast import (
    ALLOWED_IMPORT_ROOTS,
    FORBIDDEN_IMPORT_SUBMODULES,
    SandboxSecurityError,
    validate_and_extract_meta,
)

MAX_LOG_LINES = 500
MAX_LOG_LINE_CHARS = 320
RISK_FREE_ANNUAL = 0.02
TRADING_DAYS_PER_YEAR = 252


class StrategyRuntimeError(RuntimeError):
    """用户策略代码在运行期抛出的错误（附带清洗后的行号提示）。"""


@dataclass
class Position:
    code: str
    name: str
    shares: int = 0
    sellable_shares: int = 0
    total_cost: float = 0.0  # 含买入手续费的移动平均持仓总成本

    @property
    def avg_cost(self) -> float:
        return (self.total_cost / self.shares) if self.shares > 0 else 0.0


@dataclass
class OrderIntent:
    kind: str  # "TARGET_WEIGHT" | "TARGET_VALUE" | "DELTA_VALUE" | "DELTA_SHARES" | "CLOSE"
    code: str
    value: float = 0.0
    reason: str = ""
    signal_date: str = ""
    replace_all: bool = False


@dataclass
class SymbolFeed:
    code: str
    name: str
    dates: list[str]
    bars: list[dict[str, Any]]
    closes: list[float]
    opens: list[float]
    highs: list[float]
    lows: list[float]
    volumes: list[float | None]
    amounts: list[float | None]
    date_to_idx: dict[str, int]
    val_dates: list[str] = field(default_factory=list)
    val_rows: list[dict[str, Any]] = field(default_factory=list)
    dropped_non_positive_bars: int = 0


_SAFE_NUMPY_EXPORTS = (
    "array", "asarray", "asanyarray", "zeros", "ones", "full", "empty",
    "zeros_like", "ones_like", "full_like", "arange", "linspace", "logspace",
    "clip", "abs", "fabs", "sqrt", "exp", "log", "log2", "log10", "log1p", "expm1",
    "power", "sign", "floor", "ceil", "round", "around", "trunc", "maximum", "minimum",
    "sin", "cos", "tan", "tanh", "mean", "average", "median", "std", "var",
    "min", "max", "amin", "amax", "argmin", "argmax", "argsort", "sort", "ptp",
    "sum", "cumsum", "prod", "cumprod", "diff", "percentile", "quantile",
    "corrcoef", "cov", "dot", "matmul", "polyfit", "polyval", "where", "select",
    "isnan", "isfinite", "isinf", "nan_to_num", "nanmean", "nanstd", "nanmedian",
    "nanmin", "nanmax", "nansum", "nanpercentile", "nanquantile", "all", "any",
    "concatenate", "stack", "vstack", "hstack", "reshape", "transpose", "diag", "eye",
    "ndarray", "float64", "float32", "int64", "int32", "bool_", "pi", "e", "inf", "nan",
)


def _build_safe_numpy_proxy() -> SimpleNamespace:
    real_np = builtins.__import__("numpy")
    attrs = {k: getattr(real_np, k) for k in _SAFE_NUMPY_EXPORTS if hasattr(real_np, k)}
    return SimpleNamespace(**attrs)


def _safe_import(
    name: str,
    globals_dict: dict[str, Any] | None = None,
    locals_dict: dict[str, Any] | None = None,
    fromlist: tuple[str, ...] = (),
    level: int = 0,
) -> Any:
    if level and level > 0:
        raise ImportError("安全沙箱禁止相对路径导入")
    root = (name or "").split(".", 1)[0]
    if root not in ALLOWED_IMPORT_ROOTS or name in FORBIDDEN_IMPORT_SUBMODULES:
        raise ImportError(f"安全沙箱禁止导入模块 '{name}'")
    if root == "numpy":
        if name != "numpy":
            raise ImportError(f"安全沙箱禁止导入 numpy 子模块 '{name}'")
        proxy = _build_safe_numpy_proxy()
        if fromlist:
            for item in fromlist:
                if not hasattr(proxy, item):
                    raise ImportError(f"安全沙箱禁止从 numpy 导入受限成员 '{item}'")
        return proxy
    return builtins.__import__(name, globals_dict, locals_dict, fromlist, level)


def _build_restricted_builtins(log_fn: Any) -> dict[str, Any]:
    def _safe_print(*args: Any, **kwargs: Any) -> None:
        sep = kwargs.get("sep", " ")
        text = str(sep).join(str(a) for a in args)
        log_fn(text)

    allowed_names = (
        "abs", "all", "any", "bool", "dict", "divmod", "enumerate", "filter",
        "float", "frozenset", "int", "isinstance", "issubclass", "iter", "len",
        "list", "map", "max", "min", "next", "pow", "range", "reversed", "round",
        "set", "slice", "sorted", "str", "sum", "tuple", "zip",
        "ArithmeticError", "AssertionError", "Exception", "IndexError",
        "KeyError", "LookupError", "RuntimeError", "StopIteration",
        "TypeError", "ValueError", "ZeroDivisionError",
    )
    safe: dict[str, Any] = {k: getattr(builtins, k) for k in allowed_names}
    safe["True"] = True
    safe["False"] = False
    safe["None"] = None
    safe["print"] = _safe_print
    safe["__import__"] = _safe_import
    return safe


def _build_feed(symbol_data: dict[str, Any]) -> SymbolFeed:
    code = str(symbol_data.get("code") or "").strip()
    name = str(symbol_data.get("name") or code).strip()
    raw_bars = symbol_data.get("bars") or []
    dropped_non_positive = 0
    valid_raw_bars: list[dict[str, Any]] = []
    for b in raw_bars:
        if not b.get("date") or b.get("close") is None:
            continue
        if float(b["close"]) <= 0:
            dropped_non_positive += 1
            continue
        valid_raw_bars.append(b)
    sorted_bars = sorted(valid_raw_bars, key=lambda x: str(x["date"]))
    dates: list[str] = []
    bars: list[dict[str, Any]] = []
    closes: list[float] = []
    opens: list[float] = []
    highs: list[float] = []
    lows: list[float] = []
    volumes: list[float | None] = []
    amounts: list[float | None] = []
    date_to_idx: dict[str, int] = {}

    for row in sorted_bars:
        d = str(row["date"])
        if d in date_to_idx:
            continue
        c = float(row["close"])
        o = float(row["open"]) if row.get("open") is not None and float(row["open"]) > 0 else c
        h = float(row["high"]) if row.get("high") is not None and float(row["high"]) > 0 else max(o, c)
        l = float(row["low"]) if row.get("low") is not None and float(row["low"]) > 0 else min(o, c)
        h = max(h, o, c)
        l = min(l, o, c)
        vol = float(row["volume"]) if row.get("volume") is not None else None
        amt = float(row["amount"]) if row.get("amount") is not None else None
        clean_bar = {
            "date": d,
            "open": o,
            "high": h,
            "low": l,
            "close": c,
            "volume": vol,
            "amount": amt,
        }
        date_to_idx[d] = len(dates)
        dates.append(d)
        bars.append(clean_bar)
        closes.append(c)
        opens.append(o)
        highs.append(h)
        lows.append(l)
        volumes.append(vol)
        amounts.append(amt)

    raw_vals = symbol_data.get("valuations") or []
    sorted_vals = sorted(
        (v for v in raw_vals if v.get("date")),
        key=lambda x: str(x["date"]),
    )
    val_dates: list[str] = []
    val_rows: list[dict[str, Any]] = []
    seen_val: set[str] = set()
    for v in sorted_vals:
        vd = str(v["date"])
        if vd in seen_val:
            continue
        seen_val.add(vd)
        val_dates.append(vd)
        val_rows.append({
            "date": vd,
            "pe": float(v["pe"]) if v.get("pe") is not None else None,
            "pb": float(v["pb"]) if v.get("pb") is not None else None,
            "dividendYield": float(v["dividendYield"]) if v.get("dividendYield") is not None else None,
            "pePercentile": float(v["pePercentile"]) if v.get("pePercentile") is not None else None,
        })

    return SymbolFeed(
        code=code,
        name=name,
        dates=dates,
        bars=bars,
        closes=closes,
        opens=opens,
        highs=highs,
        lows=lows,
        volumes=volumes,
        amounts=amounts,
        date_to_idx=date_to_idx,
        val_dates=val_dates,
        val_rows=val_rows,
        dropped_non_positive_bars=dropped_non_positive,
    )


class StrategyContext:
    """暴露给用户策略 ``init(ctx)`` 与 ``on_bar(ctx)`` 的唯一受控上下文。"""

    def __init__(
        self,
        *,
        symbols: list[str],
        benchmark: str,
        params: dict[str, Any],
        feeds: dict[str, SymbolFeed],
        initial_capital: float,
    ) -> None:
        self._symbols = list(symbols)
        self._benchmark = benchmark
        self._params = dict(params)
        self._feeds = feeds
        self.state: dict[str, Any] = {}
        self._today: str = ""
        self._bar_index: int = 0
        self._cash: float = initial_capital
        self._total_value: float = initial_capital
        self._positions: dict[str, Position] = {}
        self._day_intents: list[OrderIntent] = []
        self._logs: list[str] = []
        self._log_truncated = False

    # ---------------- 只读基础属性 ----------------

    @property
    def symbols(self) -> list[str]:
        return list(self._symbols)

    @property
    def benchmark(self) -> str:
        return self._benchmark

    @property
    def params(self) -> dict[str, Any]:
        return self._params

    @property
    def today(self) -> str:
        return self._today

    @property
    def date(self) -> str:
        """兼容外部 AI 常用的 ``ctx.date`` 写法。"""
        return self._today

    @property
    def bar_index(self) -> int:
        return self._bar_index

    @property
    def cash(self) -> float:
        return round(self._cash, 4)

    @property
    def total_value(self) -> float:
        return round(self._total_value, 4)

    @property
    def portfolio_value(self) -> float:
        """兼容外部 AI 常用的 ``ctx.portfolio_value`` 写法。"""
        return round(self._total_value, 4)

    @property
    def positions(self) -> dict[str, dict[str, Any]]:
        out: dict[str, dict[str, Any]] = {}
        for code, pos in self._positions.items():
            if pos.shares <= 0:
                continue
            px = self.price(code) or pos.avg_cost
            mv = pos.shares * px
            pnl = mv - pos.total_cost
            pnl_pct = (pnl / pos.total_cost) if pos.total_cost > 0 else 0.0
            weight = (mv / self._total_value) if self._total_value > 0 else 0.0
            out[code] = {
                "code": code,
                "name": pos.name,
                "shares": pos.shares,
                "sellable_shares": pos.sellable_shares,
                "avg_cost": round(pos.avg_cost, 6),
                "market_value": round(mv, 2),
                "weight": round(weight, 6),
                "unrealized_pnl": round(pnl, 2),
                "unrealized_pnl_pct": round(pnl_pct, 6),
            }
        return out

    def position_weight(self, code: str) -> float:
        pos = self._positions.get(str(code))
        if not pos or pos.shares <= 0 or self._total_value <= 0:
            return 0.0
        px = self.price(code) or pos.avg_cost
        return (pos.shares * px) / self._total_value

    def has_position(self, code: str) -> bool:
        pos = self._positions.get(str(code))
        return bool(pos and pos.shares > 0)

    # ---------------- 行情读取（严格截断 <= today） ----------------

    def _slice_end(self, code: str) -> tuple[SymbolFeed | None, int]:
        feed = self._feeds.get(str(code))
        if feed is None or not self._today:
            return None, 0
        idx = bisect.bisect_right(feed.dates, self._today)
        return feed, idx

    def has_data(self, code: str) -> bool:
        """截至今日是否已上市且存在历史日线。"""
        feed, idx = self._slice_end(code)
        return bool(feed is not None and idx > 0)

    def is_trading(self, code: str) -> bool:
        """该标的在 ``ctx.today`` 当天是否有真实成交日线（非停牌/未上市）。"""
        feed, idx = self._slice_end(code)
        return bool(feed is not None and idx > 0 and feed.dates[idx - 1] == self._today)

    def name_of(self, code: str) -> str:
        feed = self._feeds.get(str(code))
        return feed.name if feed else str(code)

    def price(self, code: str) -> float | None:
        """截至 ``ctx.today`` 的最新有效前复权收盘价。"""
        feed, idx = self._slice_end(code)
        if feed is None or idx <= 0:
            return None
        return feed.closes[idx - 1]

    def _series(self, code: str, attr: str, count: int | None = None) -> list[float]:
        feed, idx = self._slice_end(code)
        if feed is None or idx <= 0:
            return []
        arr = getattr(feed, attr)
        start = max(0, idx - count) if (count is not None and count > 0) else 0
        return [float(x) for x in arr[start:idx] if x is not None]

    def close(self, code: str, count: int | None = None) -> list[float]:
        return self._series(code, "closes", count)

    def open(self, code: str, count: int | None = None) -> list[float]:
        return self._series(code, "opens", count)

    def high(self, code: str, count: int | None = None) -> list[float]:
        return self._series(code, "highs", count)

    def low(self, code: str, count: int | None = None) -> list[float]:
        return self._series(code, "lows", count)

    def volume(self, code: str, count: int | None = None) -> list[float]:
        return self._series(code, "volumes", count)

    def amount(self, code: str, count: int | None = None) -> list[float]:
        return self._series(code, "amounts", count)

    def bars(self, code: str, count: int | None = None) -> list[dict[str, Any]]:
        feed, idx = self._slice_end(code)
        if feed is None or idx <= 0:
            return []
        start = max(0, idx - count) if (count is not None and count > 0) else 0
        return [dict(b) for b in feed.bars[start:idx]]

    def current_bars(self) -> dict[str, dict[str, Any]]:
        snap: dict[str, dict[str, Any]] = {}
        for code in self._symbols:
            feed, idx = self._slice_end(code)
            if feed is not None and idx > 0:
                snap[code] = dict(feed.bars[idx - 1])
        return snap

    # ---------------- 技术与估值指标助手 ----------------

    def ma(self, code: str, period: int = 20) -> float | None:
        return indicators.sma(self.close(code, period + 2), int(period))

    def sma(self, code: str, period: int = 20) -> float | None:
        return self.ma(code, period)

    def ema(self, code: str, period: int = 20) -> float | None:
        p = int(period)
        return indicators.ema(self.close(code, max(p * 4, p + 40)), p)

    def rsi(self, code: str, period: int = 14) -> float | None:
        p = int(period)
        return indicators.rsi(self.close(code, max(p * 5, p + 50)), p)

    def macd(self, code: str, fast: int = 12, slow: int = 26, signal: int = 9) -> dict[str, float] | None:
        f, s, sig = int(fast), int(slow), int(signal)
        return indicators.macd(self.close(code, max(s * 5, s + sig + 70)), f, s, sig)

    def roc(self, code: str, period: int = 20) -> float | None:
        p = int(period)
        return indicators.roc(self.close(code, p + 2), p)

    def momentum(self, code: str, period: int = 20) -> float | None:
        """``ctx.roc`` 的同义别名。"""
        return self.roc(code, period)

    def volatility(self, code: str, period: int = 20) -> float | None:
        p = int(period)
        return indicators.volatility(self.close(code, p + 2), p)

    def max_drawdown(self, code: str, period: int = 250) -> float | None:
        p = int(period) if period else None
        return indicators.max_drawdown(self.close(code, p), p)

    def drawdown(self, code: str, period: int = 250) -> float | None:
        """当前收盘价距近 N 日最高点的回撤比例（0~1）。"""
        return indicators.current_drawdown(self.close(code, int(period)), int(period))

    def price_percentile(self, code: str, period: int = 250) -> float | None:
        """当前收盘价在过去 ``period`` 个交易日中的分位（0~100）。"""
        p = int(period)
        return indicators.rolling_percentile(self.close(code, p), p, min_points=min(60, p))

    def _latest_valuation(self, code: str) -> tuple[SymbolFeed | None, int]:
        feed = self._feeds.get(str(code))
        if feed is None or not feed.val_dates or not self._today:
            return None, 0
        idx = bisect.bisect_right(feed.val_dates, self._today)
        return feed, idx

    def pe(self, code: str) -> float | None:
        feed, idx = self._latest_valuation(code)
        if feed is None or idx <= 0:
            return None
        return feed.val_rows[idx - 1].get("pe")

    def pb(self, code: str) -> float | None:
        feed, idx = self._latest_valuation(code)
        if feed is None or idx <= 0:
            return None
        return feed.val_rows[idx - 1].get("pb")

    def dividend_yield(self, code: str) -> float | None:
        feed, idx = self._latest_valuation(code)
        if feed is None or idx <= 0:
            return None
        return feed.val_rows[idx - 1].get("dividendYield")

    def pe_percentile(self, code: str, window: int = 1250) -> float | None:
        """截至今日的跟踪指数 PE 历史分位（0~100）；免费源未覆盖该指数时返回 ``None``。"""
        feed, idx = self._latest_valuation(code)
        if feed is None or idx <= 0:
            return None
        latest_row = feed.val_rows[idx - 1]
        # 若窗口使用默认长周期且库里自带同源滚动分位，优先在有足够历史序列时动态计算，不足时回退源自带分位
        pe_series = [
            float(r["pe"])
            for r in feed.val_rows[max(0, idx - int(window)):idx]
            if r.get("pe") is not None and float(r["pe"]) > 0
        ]
        if len(pe_series) >= 60:
            return indicators.rolling_percentile(pe_series, int(window), min_points=60)
        return latest_row.get("pePercentile")

    # ---------------- 下单指令 ----------------

    def _check_symbol(self, code: str) -> str:
        c = str(code).strip()
        if c not in self._symbols:
            raise ValueError(f"标的 '{c}' 不在当前策略回测标的池 {self._symbols} 中，请先将其加入标的池")
        return c

    def order_weights(self, weights: dict[str, float], reason: str = "") -> None:
        """按目标组合权重调仓（未出现在 ``weights`` 字典中的已持仓标的将自动清仓）。"""
        if not isinstance(weights, dict):
            raise TypeError("order_weights 第一个参数必须是 {代码: 权重(0~1)} 字典")
        clean: dict[str, float] = {}
        for k, v in weights.items():
            c = self._check_symbol(k)
            w = float(v)
            if math.isnan(w) or math.isinf(w) or w < 0:
                raise ValueError(f"标的 {c} 目标权重非法（{v}），权重必须 >= 0")
            clean[c] = w
        # 替换当日尚未提交的旧 TARGET_WEIGHT 指令，使全组合目标一致
        self._day_intents = [it for it in self._day_intents if it.kind != "TARGET_WEIGHT"]
        for c in self._symbols:
            target_w = clean.get(c, 0.0)
            if target_w > 0 or self.has_position(c):
                self._day_intents.append(
                    OrderIntent(
                        kind="TARGET_WEIGHT",
                        code=c,
                        value=target_w,
                        reason=str(reason or "")[:160],
                        signal_date=self._today,
                        replace_all=True,
                    )
                )

    def order_target_percent(self, code: str, weight: float, reason: str = "") -> None:
        """将单只标的调整到总资产的指定权重（0.0 ~ 1.0），不影响其他标的持仓。"""
        c = self._check_symbol(code)
        w = float(weight)
        if math.isnan(w) or math.isinf(w) or w < 0 or w > 1.05:
            raise ValueError(f"标的 {c} 目标权重非法（{weight}），应在 0.0 ~ 1.0 之间")
        self._day_intents = [
            it for it in self._day_intents if not (it.kind == "TARGET_WEIGHT" and it.code == c)
        ]
        self._day_intents.append(
            OrderIntent(
                kind="TARGET_WEIGHT",
                code=c,
                value=min(1.0, w),
                reason=str(reason or "")[:160],
                signal_date=self._today,
            )
        )

    def order_target_weight(self, code: str, weight: float, reason: str = "") -> None:
        self.order_target_percent(code, weight, reason)

    def order_target_value(self, code: str, target_amount: float, reason: str = "") -> None:
        c = self._check_symbol(code)
        amt = float(target_amount)
        if math.isnan(amt) or math.isinf(amt) or amt < 0:
            raise ValueError(f"标的 {c} 目标持仓金额不能为负数（{target_amount}）")
        self._day_intents.append(
            OrderIntent(
                kind="TARGET_VALUE",
                code=c,
                value=amt,
                reason=str(reason or "")[:160],
                signal_date=self._today,
            )
        )

    def order_value(self, code: str, amount: float, reason: str = "") -> None:
        """按金额增减仓（正数买入指定金额，负数卖出指定金额）。"""
        c = self._check_symbol(code)
        amt = float(amount)
        if math.isnan(amt) or math.isinf(amt) or abs(amt) < 1e-6:
            return
        self._day_intents.append(
            OrderIntent(
                kind="DELTA_VALUE",
                code=c,
                value=amt,
                reason=str(reason or "")[:160],
                signal_date=self._today,
            )
        )

    def buy_amount(self, code: str, amount: float, reason: str = "") -> None:
        if float(amount) > 0:
            self.order_value(code, float(amount), reason)

    def order_shares(self, code: str, shares: int, reason: str = "") -> None:
        """按份额增减仓（正数买入份额，负数卖出份额）。"""
        c = self._check_symbol(code)
        sh = int(shares)
        if sh == 0:
            return
        self._day_intents.append(
            OrderIntent(
                kind="DELTA_SHARES",
                code=c,
                value=float(sh),
                reason=str(reason or "")[:160],
                signal_date=self._today,
            )
        )

    def close_position(self, code: str, reason: str = "清仓卖出") -> None:
        c = self._check_symbol(code)
        self._day_intents = [it for it in self._day_intents if it.code != c]
        if self.has_position(c):
            self._day_intents.append(
                OrderIntent(
                    kind="CLOSE",
                    code=c,
                    value=0.0,
                    reason=str(reason or "清仓卖出")[:160],
                    signal_date=self._today,
                )
            )

    def sell_all(self, code: str, reason: str = "清仓卖出") -> None:
        self.close_position(code, reason)

    def close_all(self, reason: str = "全组合清仓") -> None:
        self.order_weights({}, reason=reason)

    def log(self, message: Any) -> None:
        if len(self._logs) >= MAX_LOG_LINES:
            if not self._log_truncated:
                self._logs.append(f"[系统提示] 日志超过 {MAX_LOG_LINES} 条上限，后续日志已省略")
                self._log_truncated = True
            return
        prefix = f"[{self._today}] " if self._today else "[INIT] "
        text = str(message)[:MAX_LOG_LINE_CHARS]
        self._logs.append(prefix + text)


TWENTY_PCT_ETF_CODES = frozenset({
    "159915", "159949", "159952", "159957", "159977", "159964",
    "159675", "159677", "159781", "159782", "159783", "159780",
})


def _limit_ratio_for_etf(code: str, name: str = "") -> float:
    """沪深 ETF 涨跌停近似幅度（科创 588/589、创业板 159915/159949 及双创 15978x 等 20%，常规沪深 ETF 10%）。"""
    c = str(code or "").strip()
    n = str(name or "")
    if (
        c.startswith("588")
        or c.startswith("589")
        or c.startswith("1597")
        or c in TWENTY_PCT_ETF_CODES
        or any(kw in n for kw in ("创业板", "双创", "科创"))
    ):
        return 0.198
    return 0.098


def _is_one_word_limit(feed: SymbolFeed, bar_idx: int) -> str | None:
    """检测一字涨跌停（``high == low`` 且较前收涨跌达停板阈值），返回 ``'LIMIT_UP'`` / ``'LIMIT_DOWN'`` / ``None``。"""
    if bar_idx <= 0:
        return None
    bar = feed.bars[bar_idx]
    prev_close = feed.closes[bar_idx - 1]
    if prev_close <= 0:
        return None
    if abs(bar["high"] - bar["low"]) > max(1e-6, bar["close"] * 1e-5):
        return None
    pct = (bar["close"] - prev_close) / prev_close
    threshold = _limit_ratio_for_etf(feed.code, feed.name)
    if pct >= threshold:
        return "LIMIT_UP"
    if pct <= -threshold:
        return "LIMIT_DOWN"
    return None


def _calc_fee(amount: float, fee_rate: float, min_fee: float) -> float:
    if amount <= 0:
        return 0.0
    raw = amount * max(0.0, fee_rate)
    if min_fee > 0 and raw > 0:
        return round(max(min_fee, raw), 2)
    return round(raw, 2)


def run_backtest(payload: dict[str, Any]) -> dict[str, Any]:
    """执行完整 ETF 策略回测并返回结构化报告字典。"""
    code = str(payload.get("code") or "")
    validation = validate_and_extract_meta(code)

    raw_symbols = payload.get("symbols") or validation.meta.get("symbols") or []
    symbols: list[str] = []
    for s in raw_symbols:
        cs = str(s).strip()
        if cs and cs not in symbols:
            symbols.append(cs)
    if not symbols:
        raise ValueError("请至少选择 1 只回测 ETF 标的（或在 STRATEGY_META['symbols'] 中声明）")

    benchmark_code = str(
        payload.get("benchmark") or validation.meta.get("benchmark") or symbols[0]
    ).strip()
    start_date = str(payload.get("startDate") or "").strip()
    end_date = str(payload.get("endDate") or "").strip()
    if not start_date or not end_date or start_date > end_date:
        raise ValueError(f"回测起止日期无效：{start_date} ~ {end_date}")

    initial_capital = float(payload.get("initialCapital") or 100_000.0)
    if initial_capital < 1000 or initial_capital > 1_000_000_000:
        raise ValueError("初始资金需在 1,000 ~ 1,000,000,000 元之间")

    execution_mode = str(payload.get("executionMode") or "NEXT_OPEN").upper().strip()
    if execution_mode not in ("NEXT_OPEN", "SAME_CLOSE"):
        execution_mode = "NEXT_OPEN"

    fee_cfg = payload.get("feeConfig") or {}
    commission_rate = float(fee_cfg.get("commissionRate", 0.0001))
    slippage_rate = float(fee_cfg.get("slippageRate", 0.0005))
    min_commission = float(fee_cfg.get("minCommission", 0.0))
    t_plus_one = bool(fee_cfg.get("tPlusOne", True))
    lot_size = max(1, int(fee_cfg.get("lotSize", 100)))

    merged_params: dict[str, Any] = {}
    if isinstance(validation.meta.get("params"), dict):
        merged_params.update(validation.meta["params"])
    if isinstance(payload.get("params"), dict):
        merged_params.update(payload["params"])

    market_data = payload.get("marketData") or {}
    feeds: dict[str, SymbolFeed] = {}
    for sym_key, sym_val in market_data.items():
        if isinstance(sym_val, dict):
            feed = _build_feed(sym_val)
            feeds[feed.code or str(sym_key)] = feed

    missing_syms = [s for s in symbols if s not in feeds or not feeds[s].dates]
    if missing_syms:
        raise ValueError(f"以下 ETF 暂无可用前复权历史日线：{', '.join(missing_syms)}")

    # 构建区间交易日历：所有回测标的 + 基准在 [start_date, end_date] 内的交易日并集
    calendar_set: set[str] = set()
    for s in symbols:
        for d in feeds[s].dates:
            if start_date <= d <= end_date:
                calendar_set.add(d)
    if benchmark_code in feeds:
        for d in feeds[benchmark_code].dates:
            if start_date <= d <= end_date:
                calendar_set.add(d)
    calendar = sorted(calendar_set)
    if len(calendar) < 2:
        raise ValueError(
            f"选定区间 {start_date} ~ {end_date} 内有效交易日不足 2 天，请扩大回测时间范围"
        )

    ctx = StrategyContext(
        symbols=symbols,
        benchmark=benchmark_code,
        params=merged_params,
        feeds=feeds,
        initial_capital=initial_capital,
    )
    for s in symbols:
        ctx._positions[s] = Position(code=s, name=feeds[s].name)
        if feeds[s].dropped_non_positive_bars > 0:
            ctx.log(
                f"数据提醒：{s}（{feeds[s].name}）剔除了 {feeds[s].dropped_non_positive_bars} 根非正前复权收盘价"
                "（早期大幅分红可能导致前复权价 ≤ 0，区间已自动截断至有效正价起点）"
            )

    # 在受限命名空间内编译并加载策略函数
    restricted_globals: dict[str, Any] = {
        "__builtins__": _build_restricted_builtins(ctx.log),
        "__name__": "__strategy__",
    }
    try:
        compiled = compile(code, "<strategy>", "exec")
        exec(compiled, restricted_globals, restricted_globals)  # noqa: S102
    except SandboxSecurityError:
        raise
    except Exception as exc:  # noqa: BLE001
        raise StrategyRuntimeError(_format_user_exception("加载策略代码失败", exc)) from exc

    init_fn = restricted_globals.get("init")
    on_bar_fn = restricted_globals.get("on_bar")
    if not callable(on_bar_fn):
        raise SandboxSecurityError("策略代码缺少可调用的 def on_bar(ctx): 函数")

    if callable(init_fn):
        try:
            init_fn(ctx)
        except Exception as exc:  # noqa: BLE001
            raise StrategyRuntimeError(_format_user_exception("执行 init(ctx) 失败", exc)) from exc

    trades: list[dict[str, Any]] = []
    equity_curve: list[dict[str, Any]] = []
    pending_intents: list[OrderIntent] = []
    closed_round_pnls: list[float] = []
    total_fee = 0.0
    total_traded_amount = 0.0

    def _mark_to_market(as_of_date: str, use_open: bool = False) -> float:
        total = ctx._cash
        for s, pos in ctx._positions.items():
            if pos.shares <= 0:
                continue
            feed = feeds[s]
            bar_i = feed.date_to_idx.get(as_of_date)
            if bar_i is not None:
                px = feed.opens[bar_i] if use_open else feed.closes[bar_i]
            else:
                idx = bisect.bisect_right(feed.dates, as_of_date)
                px = feed.closes[idx - 1] if idx > 0 else pos.avg_cost
            total += pos.shares * px
        return total

    def _execute_intents(
        exec_date: str, intents: list[OrderIntent], use_open_price: bool
    ) -> list[OrderIntent]:
        """执行一批挂单，返回因停牌/跌停未能卖出的顺延挂单列表。"""
        nonlocal total_fee, total_traded_amount
        if not intents:
            return []

        deferred: list[OrderIntent] = []
        equity_ref = _mark_to_market(exec_date, use_open=use_open_price)

        # 若包含多个 TARGET_WEIGHT 且目标权重和接近或大于 1.0，自动缩放到预留摩擦成本的安全上限
        weight_intents = [it for it in intents if it.kind == "TARGET_WEIGHT"]
        weight_scale = 1.0
        if weight_intents:
            other_keep_weight = 0.0
            targeted_codes = {it.code for it in weight_intents}
            for s, pos in ctx._positions.items():
                if pos.shares > 0 and s not in targeted_codes and equity_ref > 0:
                    feed = feeds[s]
                    idx = bisect.bisect_right(feed.dates, exec_date)
                    px = feed.closes[idx - 1] if idx > 0 else pos.avg_cost
                    other_keep_weight += (pos.shares * px) / equity_ref
            requested_sum = sum(max(0.0, it.value) for it in weight_intents)
            max_allow = max(0.0, 1.0 - other_keep_weight - (slippage_rate + commission_rate) * 1.5 - 0.001)
            if requested_sum > max_allow and requested_sum > 0:
                weight_scale = max_allow / requested_sum

        # 将所有指令统一解析成期望变动份额 delta_shares（先处理减仓，再处理加仓）
        sell_tasks: list[tuple[str, int, OrderIntent, float]] = []
        buy_tasks: list[tuple[str, float, OrderIntent, float]] = []  # (code, desired_buy_value, intent, exec_px)

        for it in intents:
            feed = feeds[it.code]
            bar_i = feed.date_to_idx.get(exec_date)
            pos = ctx._positions[it.code]
            if bar_i is None:
                # 当日停牌或尚未上市
                if it.kind in ("CLOSE",) or (it.kind == "TARGET_WEIGHT" and it.value == 0 and pos.shares > 0):
                    ctx.log(f"{it.code} 于 {exec_date} 停牌/无行情，卖出指令顺延至下一交易日")
                    deferred.append(it)
                else:
                    ctx.log(f"{it.code} 于 {exec_date} 停牌或未上市，跳过本次调仓指令")
                continue

            limit_flag = _is_one_word_limit(feed, bar_i)
            raw_px = feed.opens[bar_i] if use_open_price else feed.closes[bar_i]
            if raw_px <= 0:
                continue

            cur_mv = pos.shares * raw_px
            if it.kind == "CLOSE":
                if pos.shares > 0:
                    sell_tasks.append((it.code, pos.shares, it, raw_px))
            elif it.kind == "TARGET_WEIGHT":
                target_mv = equity_ref * (it.value * weight_scale)
                diff_mv = target_mv - cur_mv
                if diff_mv < -raw_px * lot_size * 0.5 or (it.value == 0.0 and pos.shares > 0):
                    shares_to_sell = pos.shares if it.value == 0.0 else min(
                        pos.shares, int(round(abs(diff_mv) / raw_px / lot_size)) * lot_size
                    )
                    if shares_to_sell > 0:
                        sell_tasks.append((it.code, shares_to_sell, it, raw_px))
                elif diff_mv > raw_px * lot_size * 0.8:
                    buy_tasks.append((it.code, diff_mv, it, raw_px))
            elif it.kind == "TARGET_VALUE":
                diff_mv = it.value - cur_mv
                if diff_mv < -raw_px * lot_size * 0.5 or (it.value == 0.0 and pos.shares > 0):
                    shares_to_sell = pos.shares if it.value == 0.0 else min(
                        pos.shares, int(round(abs(diff_mv) / raw_px / lot_size)) * lot_size
                    )
                    if shares_to_sell > 0:
                        sell_tasks.append((it.code, shares_to_sell, it, raw_px))
                elif diff_mv > raw_px * lot_size * 0.8:
                    buy_tasks.append((it.code, diff_mv, it, raw_px))
            elif it.kind == "DELTA_VALUE":
                if it.value < 0 and pos.shares > 0:
                    shares_to_sell = min(pos.shares, max(lot_size, int(abs(it.value) / raw_px / lot_size) * lot_size))
                    shares_to_sell = min(pos.shares, shares_to_sell)
                    sell_tasks.append((it.code, shares_to_sell, it, raw_px))
                elif it.value > 0:
                    buy_tasks.append((it.code, it.value, it, raw_px))
            elif it.kind == "DELTA_SHARES":
                sh = int(it.value)
                if sh < 0 and pos.shares > 0:
                    sell_tasks.append((it.code, min(pos.shares, abs(sh)), it, raw_px))
                elif sh > 0:
                    buy_tasks.append((it.code, sh * raw_px * (1.0 + slippage_rate), it, raw_px))

            # 一字涨跌停记录在具体执行环节处理
            _ = limit_flag

        # 第一阶段：先执行全部卖单，回收可用现金
        for s_code, want_sell, it, raw_px in sell_tasks:
            feed = feeds[s_code]
            bar_i = feed.date_to_idx[exec_date]
            if _is_one_word_limit(feed, bar_i) == "LIMIT_DOWN":
                ctx.log(f"{s_code} 于 {exec_date} 一字跌停，卖出挂单未能成交并顺延")
                deferred.append(it)
                continue
            pos = ctx._positions[s_code]
            allowed_sell = pos.sellable_shares if t_plus_one else pos.shares
            actual_sell = min(want_sell, allowed_sell)
            if actual_sell <= 0:
                if pos.shares > 0 and want_sell > 0:
                    ctx.log(f"{s_code} 受 T+1 限制当日无可卖份额（持仓 {pos.shares} 份）")
                continue
            exec_px = round(raw_px * (1.0 - slippage_rate), 6)
            gross = round(actual_sell * exec_px, 2)
            fee = _calc_fee(gross, commission_rate, min_commission)
            net_cash = gross - fee

            cost_portion = pos.total_cost * (actual_sell / pos.shares) if pos.shares > 0 else 0.0
            realized_pnl = round(net_cash - cost_portion, 2)
            realized_pnl_pct = round((realized_pnl / cost_portion) * 100.0, 2) if cost_portion > 0 else None

            pos.shares -= actual_sell
            pos.sellable_shares = max(0, pos.sellable_shares - actual_sell)
            pos.total_cost = max(0.0, pos.total_cost - cost_portion)
            if pos.shares == 0:
                pos.total_cost = 0.0
            ctx._cash += net_cash
            total_fee += fee
            total_traded_amount += gross
            closed_round_pnls.append(realized_pnl)

            eq_now = _mark_to_market(exec_date, use_open=use_open_price)
            weight_after = ((pos.shares * raw_px) / eq_now * 100.0) if eq_now > 0 else 0.0
            trades.append({
                "id": len(trades) + 1,
                "date": exec_date,
                "signalDate": it.signal_date or exec_date,
                "code": s_code,
                "name": feed.name,
                "side": "SELL",
                "price": round(exec_px, 4),
                "shares": actual_sell,
                "amount": gross,
                "fee": fee,
                "realizedPnl": realized_pnl,
                "realizedPnlPct": realized_pnl_pct,
                "positionWeightAfterPct": round(weight_after, 2),
                "cashAfter": round(ctx._cash, 2),
                "reason": it.reason or "策略卖出信号",
            })

        # 第二阶段：用可用现金执行全部买单
        for b_code, want_value, it, raw_px in buy_tasks:
            feed = feeds[b_code]
            bar_i = feed.date_to_idx[exec_date]
            if _is_one_word_limit(feed, bar_i) == "LIMIT_UP":
                ctx.log(f"{b_code} 于 {exec_date} 一字涨停，买入指令未能成交")
                continue
            exec_px = round(raw_px * (1.0 + slippage_rate), 6)
            if exec_px <= 0 or ctx._cash <= min_commission + exec_px * lot_size:
                continue

            # 预留买入手续费上限后计算最大可买整手数
            max_affordable_gross = max(
                0.0, (ctx._cash - min_commission) / (1.0 + max(0.0, commission_rate))
            )
            budget = min(want_value, max_affordable_gross)
            shares_to_buy = int(budget // (exec_px * lot_size)) * lot_size
            # 若差一点点够买但现金仍然充裕，向下再退一手确保绝不透支现金
            while shares_to_buy > 0:
                gross = round(shares_to_buy * exec_px, 2)
                fee = _calc_fee(gross, commission_rate, min_commission)
                if gross + fee <= ctx._cash + 1e-6:
                    break
                shares_to_buy -= lot_size

            if shares_to_buy <= 0:
                continue

            gross = round(shares_to_buy * exec_px, 2)
            fee = _calc_fee(gross, commission_rate, min_commission)
            total_outlay = gross + fee

            pos = ctx._positions[b_code]
            pos.shares += shares_to_buy
            if not t_plus_one:
                pos.sellable_shares += shares_to_buy
            pos.total_cost += total_outlay
            ctx._cash = max(0.0, ctx._cash - total_outlay)
            total_fee += fee
            total_traded_amount += gross

            eq_now = _mark_to_market(exec_date, use_open=use_open_price)
            weight_after = ((pos.shares * raw_px) / eq_now * 100.0) if eq_now > 0 else 0.0
            trades.append({
                "id": len(trades) + 1,
                "date": exec_date,
                "signalDate": it.signal_date or exec_date,
                "code": b_code,
                "name": feed.name,
                "side": "BUY",
                "price": round(exec_px, 4),
                "shares": shares_to_buy,
                "amount": gross,
                "fee": fee,
                "realizedPnl": None,
                "realizedPnlPct": None,
                "positionWeightAfterPct": round(weight_after, 2),
                "cashAfter": round(ctx._cash, 2),
                "reason": it.reason or "策略买入信号",
            })

        return deferred

    # 准备基准与等权买入持有序列的起始锚点价格
    bench_feed = feeds.get(benchmark_code)
    bench_base_px: float | None = None
    ew_base_px: dict[str, float] = {}

    strategy_peak = initial_capital
    for bar_idx, day in enumerate(calendar):
        ctx._today = day
        ctx._bar_index = bar_idx

        # 每日开盘前：历史已持仓份额全部满 T+1 解锁可卖
        for pos in ctx._positions.values():
            pos.sellable_shares = pos.shares

        if execution_mode == "NEXT_OPEN" and pending_intents:
            pending_intents = _execute_intents(day, pending_intents, use_open_price=True)

        # 收盘估值更新以供 on_bar 查询准确的当前资产
        ctx._total_value = _mark_to_market(day, use_open=False)
        ctx._day_intents = []

        try:
            if validation.on_bar_arity == 2:
                on_bar_fn(ctx, ctx.current_bars())
            else:
                on_bar_fn(ctx)
        except Exception as exc:  # noqa: BLE001
            raise StrategyRuntimeError(
                _format_user_exception(f"交易日 {day} 执行 on_bar 失败", exc)
            ) from exc

        if execution_mode == "SAME_CLOSE":
            if pending_intents or ctx._day_intents:
                pending_intents = _execute_intents(day, pending_intents + ctx._day_intents, use_open_price=False)
                ctx._day_intents = []
        else:
            if ctx._day_intents:
                # 仅全组合 order_weights(replace_all=True) 才整体替换待执行顺延指令；
                # 单标的 order_target_percent 仅替换同标的顺延单，避免误清他标停牌/跌停顺延平仓单。
                new_codes = {it.code for it in ctx._day_intents}
                has_global = any(it.replace_all for it in ctx._day_intents)
                kept = [] if has_global else [it for it in pending_intents if it.code not in new_codes]
                pending_intents = kept + list(ctx._day_intents)

        # 结算当日收盘净值
        close_equity = _mark_to_market(day, use_open=False)
        ctx._total_value = close_equity
        strategy_nav = close_equity / initial_capital
        if close_equity > strategy_peak:
            strategy_peak = close_equity
        dd_pct = ((strategy_peak - close_equity) / strategy_peak * 100.0) if strategy_peak > 0 else 0.0
        pos_mv = max(0.0, close_equity - ctx._cash)
        pos_pct = (pos_mv / close_equity * 100.0) if close_equity > 0 else 0.0

        # 基准净值
        bench_nav = 1.0
        if bench_feed is not None:
            b_idx = bisect.bisect_right(bench_feed.dates, day)
            if b_idx > 0:
                b_px = bench_feed.closes[b_idx - 1]
                if bench_base_px is None and b_px > 0:
                    bench_base_px = b_px
                if bench_base_px and bench_base_px > 0:
                    bench_nav = b_px / bench_base_px

        # 标的池等权买入持有净值（各分配 1/N，尚未上市的子份额在上市首日按首日收盘价建仓）
        ew_sum = 0.0
        for s in symbols:
            sf = feeds[s]
            s_idx = bisect.bisect_right(sf.dates, day)
            if s_idx > 0:
                s_px = sf.closes[s_idx - 1]
                if s not in ew_base_px and s_px > 0:
                    ew_base_px[s] = s_px
                base = ew_base_px.get(s)
                ew_sum += (s_px / base) if (base and base > 0) else 1.0
            else:
                ew_sum += 1.0
        ew_nav = ew_sum / len(symbols)

        equity_curve.append({
            "date": day,
            "strategyNav": round(strategy_nav, 6),
            "totalValue": round(close_equity, 2),
            "cash": round(ctx._cash, 2),
            "positionPct": round(pos_pct, 2),
            "drawdownPct": round(dd_pct, 4),
            "benchmarkNav": round(bench_nav, 6),
            "equalWeightNav": round(ew_nav, 6),
        })

    metrics = _compute_metrics(
        equity_curve=equity_curve,
        trades=trades,
        closed_round_pnls=closed_round_pnls,
        initial_capital=initial_capital,
        total_fee=total_fee,
        total_traded_amount=total_traded_amount,
    )
    yearly_returns, monthly_returns = _compute_period_returns(equity_curve, trades)

    # 提取回测区间内各标的的前复权收盘序列供前端绘制买卖点复盘图
    symbol_series: dict[str, dict[str, Any]] = {}
    for s in symbols:
        sf = feeds[s]
        pts = [
            {"date": b["date"], "open": round(b["open"], 4), "high": round(b["high"], 4),
             "low": round(b["low"], 4), "close": round(b["close"], 4)}
            for b in sf.bars
            if start_date <= b["date"] <= end_date
        ]
        symbol_series[s] = {
            "code": s,
            "name": sf.name,
            "points": pts,
        }

    final_positions = list(ctx.positions.values())
    pending_signals = [
        {
            "kind": it.kind,
            "code": it.code,
            "name": feeds[it.code].name if it.code in feeds else it.code,
            "value": round(it.value, 6),
            "signalDate": it.signal_date,
            "reason": it.reason,
        }
        for it in pending_intents
    ]

    return {
        "strategyName": payload.get("strategyName") or validation.meta.get("name") or "未命名 ETF 策略",
        "symbols": symbols,
        "benchmark": benchmark_code,
        "benchmarkName": bench_feed.name if bench_feed else benchmark_code,
        "startDate": calendar[0],
        "endDate": calendar[-1],
        "executionMode": execution_mode,
        "params": merged_params,
        "metrics": metrics,
        "equityCurve": equity_curve,
        "symbolSeries": symbol_series,
        "trades": trades,
        "yearlyReturns": yearly_returns,
        "monthlyReturns": monthly_returns,
        "finalPositions": final_positions,
        "pendingSignals": pending_signals,
        "logs": ctx._logs,
        "warnings": validation.warnings,
    }


def _compute_metrics(
    *,
    equity_curve: list[dict[str, Any]],
    trades: list[dict[str, Any]],
    closed_round_pnls: list[float],
    initial_capital: float,
    total_fee: float,
    total_traded_amount: float,
) -> dict[str, Any]:
    n = len(equity_curve)
    final_value = equity_curve[-1]["totalValue"]
    final_nav = equity_curve[-1]["strategyNav"]
    bench_nav = equity_curve[-1]["benchmarkNav"]
    ew_nav = equity_curve[-1]["equalWeightNav"]

    total_ret = (final_nav - 1.0) * 100.0
    bench_ret = (bench_nav - 1.0) * 100.0
    ew_ret = (ew_nav - 1.0) * 100.0
    excess_ret = total_ret - bench_ret

    years = max(1.0 / TRADING_DAYS_PER_YEAR, (n - 1) / float(TRADING_DAYS_PER_YEAR))
    cagr = ((final_nav ** (1.0 / years) - 1.0) * 100.0) if (n >= 5 and final_nav > 0) else None
    bench_cagr = ((bench_nav ** (1.0 / years) - 1.0) * 100.0) if (n >= 5 and bench_nav > 0) else None
    ew_cagr = ((ew_nav ** (1.0 / years) - 1.0) * 100.0) if (n >= 5 and ew_nav > 0) else None

    # 最大回撤与最长水下修复交易日数
    peak_nav = equity_curve[0]["strategyNav"]
    peak_date = equity_curve[0]["date"]
    mdd = 0.0
    mdd_peak_date = peak_date
    mdd_trough_date = peak_date
    mdd_recovery_date: str | None = peak_date
    in_mdd_wave = False
    underwater_days = 0
    max_underwater_days = 0

    for pt in equity_curve:
        nav = pt["strategyNav"]
        d = pt["date"]
        if nav >= peak_nav:
            if in_mdd_wave and mdd_recovery_date is None:
                mdd_recovery_date = d
                in_mdd_wave = False
            peak_nav = nav
            peak_date = d
            underwater_days = 0
        else:
            underwater_days += 1
            if underwater_days > max_underwater_days:
                max_underwater_days = underwater_days
            dd = (peak_nav - nav) / peak_nav * 100.0 if peak_nav > 0 else 0.0
            if dd > mdd:
                mdd = dd
                mdd_peak_date = peak_date
                mdd_trough_date = d
                mdd_recovery_date = None
                in_mdd_wave = True

    # 日收益率统计
    daily_rets: list[float] = []
    for i in range(1, n):
        prev_nav = equity_curve[i - 1]["strategyNav"]
        curr_nav = equity_curve[i]["strategyNav"]
        if prev_nav > 0:
            daily_rets.append((curr_nav - prev_nav) / prev_nav)

    vol_pct: float | None = None
    sharpe: float | None = None
    sortino: float | None = None
    if len(daily_rets) >= 5:
        rf_daily = RISK_FREE_ANNUAL / TRADING_DAYS_PER_YEAR
        mean_ret = sum(daily_rets) / len(daily_rets)
        var = sum((r - mean_ret) ** 2 for r in daily_rets) / (len(daily_rets) - 1)
        std_daily = math.sqrt(max(0.0, var))
        vol_pct = std_daily * math.sqrt(TRADING_DAYS_PER_YEAR) * 100.0
        if std_daily > 1e-10:
            sharpe = ((mean_ret - rf_daily) / std_daily) * math.sqrt(TRADING_DAYS_PER_YEAR)
        downside_sq = [min(0.0, r - rf_daily) ** 2 for r in daily_rets]
        down_std = math.sqrt(sum(downside_sq) / len(downside_sq))
        if down_std > 1e-10:
            sortino = ((mean_ret - rf_daily) / down_std) * math.sqrt(TRADING_DAYS_PER_YEAR)

    calmar: float | None = None
    if cagr is not None and mdd > 1e-6:
        calmar = cagr / mdd

    buy_count = sum(1 for t in trades if t["side"] == "BUY")
    sell_count = sum(1 for t in trades if t["side"] == "SELL")
    win_rate: float | None = None
    pl_ratio: float | None = None
    if closed_round_pnls:
        wins = [p for p in closed_round_pnls if p > 0]
        losses = [abs(p) for p in closed_round_pnls if p < 0]
        win_rate = (len(wins) / len(closed_round_pnls)) * 100.0
        if wins and losses:
            avg_win = sum(wins) / len(wins)
            avg_loss = sum(losses) / len(losses)
            if avg_loss > 0:
                pl_ratio = avg_win / avg_loss

    avg_equity = sum(pt["totalValue"] for pt in equity_curve) / max(1, n)
    turnover_pct = (total_traded_amount / (2.0 * avg_equity) * 100.0) if avg_equity > 0 else 0.0
    avg_pos_pct = sum(pt["positionPct"] for pt in equity_curve) / max(1, n)

    return {
        "initialCapital": round(initial_capital, 2),
        "finalValue": round(final_value, 2),
        "totalReturnPct": round(total_ret, 2),
        "cagrPct": round(cagr, 2) if cagr is not None else None,
        "benchmarkReturnPct": round(bench_ret, 2),
        "benchmarkCagrPct": round(bench_cagr, 2) if bench_cagr is not None else None,
        "excessReturnPct": round(excess_ret, 2),
        "equalWeightReturnPct": round(ew_ret, 2),
        "equalWeightCagrPct": round(ew_cagr, 2) if ew_cagr is not None else None,
        "maxDrawdownPct": round(mdd, 2),
        "maxDrawdownPeakDate": mdd_peak_date if mdd > 0 else None,
        "maxDrawdownTroughDate": mdd_trough_date if mdd > 0 else None,
        "maxDrawdownRecoveryDate": mdd_recovery_date if mdd > 0 else None,
        "maxDrawdownDurationDays": max_underwater_days,
        "volatilityPct": round(vol_pct, 2) if vol_pct is not None else None,
        "sharpeRatio": round(sharpe, 2) if sharpe is not None else None,
        "sortinoRatio": round(sortino, 2) if sortino is not None else None,
        "calmarRatio": round(calmar, 2) if calmar is not None else None,
        "tradeCount": len(trades),
        "buyCount": buy_count,
        "sellCount": sell_count,
        "closedRoundCount": len(closed_round_pnls),
        "winRatePct": round(win_rate, 2) if win_rate is not None else None,
        "profitLossRatio": round(pl_ratio, 2) if pl_ratio is not None else None,
        "totalFee": round(total_fee, 2),
        "turnoverPct": round(turnover_pct, 2),
        "avgPositionPct": round(avg_pos_pct, 2),
        "tradingDays": n,
    }


def _compute_period_returns(
    equity_curve: list[dict[str, Any]],
    trades: list[dict[str, Any]],
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    trades_by_year: dict[int, int] = {}
    for t in trades:
        y = int(t["date"][:4])
        trades_by_year[y] = trades_by_year.get(y, 0) + 1

    by_year: dict[int, list[dict[str, Any]]] = {}
    by_month: dict[tuple[int, int], list[dict[str, Any]]] = {}
    for pt in equity_curve:
        d = pt["date"]
        y = int(d[:4])
        m = int(d[5:7])
        by_year.setdefault(y, []).append(pt)
        by_month.setdefault((y, m), []).append(pt)

    yearly_out: list[dict[str, Any]] = []
    prev_y_end = equity_curve[0]
    first_year = True
    for y in sorted(by_year.keys()):
        pts = by_year[y]
        base_pt = pts[0] if first_year else prev_y_end
        end_pt = pts[-1]
        s_ret = ((end_pt["strategyNav"] / base_pt["strategyNav"]) - 1.0) * 100.0 if base_pt["strategyNav"] > 0 else 0.0
        b_ret = ((end_pt["benchmarkNav"] / base_pt["benchmarkNav"]) - 1.0) * 100.0 if base_pt["benchmarkNav"] > 0 else 0.0
        e_ret = ((end_pt["equalWeightNav"] / base_pt["equalWeightNav"]) - 1.0) * 100.0 if base_pt["equalWeightNav"] > 0 else 0.0

        y_peak = base_pt["strategyNav"]
        y_mdd = 0.0
        for p in pts:
            if p["strategyNav"] > y_peak:
                y_peak = p["strategyNav"]
            elif y_peak > 0:
                y_mdd = max(y_mdd, (y_peak - p["strategyNav"]) / y_peak * 100.0)

        yearly_out.append({
            "year": y,
            "strategyReturnPct": round(s_ret, 2),
            "benchmarkReturnPct": round(b_ret, 2),
            "equalWeightReturnPct": round(e_ret, 2),
            "excessReturnPct": round(s_ret - b_ret, 2),
            "maxDrawdownPct": round(y_mdd, 2),
            "tradeCount": trades_by_year.get(y, 0),
        })
        prev_y_end = end_pt
        first_year = False

    monthly_out: list[dict[str, Any]] = []
    prev_m_end = equity_curve[0]
    first_month = True
    for ym in sorted(by_month.keys()):
        pts = by_month[ym]
        base_pt = pts[0] if first_month else prev_m_end
        end_pt = pts[-1]
        m_ret = ((end_pt["strategyNav"] / base_pt["strategyNav"]) - 1.0) * 100.0 if base_pt["strategyNav"] > 0 else 0.0
        monthly_out.append({
            "year": ym[0],
            "month": ym[1],
            "returnPct": round(m_ret, 2),
        })
        prev_m_end = end_pt
        first_month = False

    return yearly_out, monthly_out


def _format_user_exception(prefix: str, exc: BaseException) -> str:
    tb_list = traceback.extract_tb(exc.__traceback__)
    strategy_frames = [f for f in tb_list if f.filename == "<strategy>"]
    if strategy_frames:
        last = strategy_frames[-1]
        return f"{prefix}（策略代码第 {last.lineno} 行，函数 {last.name}）：{type(exc).__name__}: {exc}"
    return f"{prefix}：{type(exc).__name__}: {exc}"
