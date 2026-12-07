# -*- coding: utf-8 -*-
"""零外部依赖的纯函数量化指标计算器。

所有输入均为**已按时间升序截断至当前回测日**的数值列表；
样本长度不足窗口要求时一律返回 ``None``，绝不返回 ``0`` 误导策略信号。
"""

from __future__ import annotations

import math
from typing import Sequence


def sma(values: Sequence[float], period: int) -> float | None:
    """简单移动平均（MA）。"""
    if period <= 0 or len(values) < period:
        return None
    window = values[-period:]
    return sum(window) / period


def ema(values: Sequence[float], period: int) -> float | None:
    """指数移动平均（EMA），使用至少 ``3 * period``（若有）的历史窗口平滑收敛。"""
    if period <= 0 or len(values) < period:
        return None
    lookback = min(len(values), max(period * 4, period + 30))
    subset = values[-lookback:]
    k = 2.0 / (period + 1.0)
    current = sum(subset[:period]) / period
    for price in subset[period:]:
        current = price * k + current * (1.0 - k)
    return current


def rsi(values: Sequence[float], period: int = 14) -> float | None:
    """Wilder 平滑相对强弱指标（RSI, 0~100）。"""
    if period <= 0 or len(values) < period + 1:
        return None
    lookback = min(len(values), max(period * 5, period + 40))
    subset = values[-lookback:]
    gains = 0.0
    losses = 0.0
    for i in range(1, period + 1):
        diff = subset[i] - subset[i - 1]
        if diff > 0:
            gains += diff
        else:
            losses -= diff
    avg_gain = gains / period
    avg_loss = losses / period
    for i in range(period + 1, len(subset)):
        diff = subset[i] - subset[i - 1]
        gain = diff if diff > 0 else 0.0
        loss = -diff if diff < 0 else 0.0
        avg_gain = (avg_gain * (period - 1) + gain) / period
        avg_loss = (avg_loss * (period - 1) + loss) / period
    if avg_loss == 0.0:
        return 100.0 if avg_gain > 0 else 50.0
    rs = avg_gain / avg_loss
    return 100.0 - (100.0 / (1.0 + rs))


def macd(
    values: Sequence[float],
    fast: int = 12,
    slow: int = 26,
    signal: int = 9,
) -> dict[str, float] | None:
    """MACD 指标，返回 ``{"dif": ..., "dea": ..., "hist": ...}``（hist 为 2*(dif-dea) 国内习惯）。"""
    if fast <= 0 or slow <= fast or signal <= 0 or len(values) < slow + signal:
        return None
    lookback = min(len(values), max(slow * 5, slow + signal + 60))
    subset = values[-lookback:]

    k_fast = 2.0 / (fast + 1.0)
    k_slow = 2.0 / (slow + 1.0)
    k_sig = 2.0 / (signal + 1.0)

    ema_f = subset[0]
    ema_s = subset[0]
    difs: list[float] = []
    for price in subset:
        ema_f = price * k_fast + ema_f * (1.0 - k_fast)
        ema_s = price * k_slow + ema_s * (1.0 - k_slow)
        difs.append(ema_f - ema_s)

    dea = sum(difs[:signal]) / signal
    for d in difs[signal:]:
        dea = d * k_sig + dea * (1.0 - k_sig)
    dif = difs[-1]
    return {
        "dif": dif,
        "dea": dea,
        "hist": 2.0 * (dif - dea),
    }


def roc(values: Sequence[float], period: int) -> float | None:
    """N 日动量涨跌幅比例（例如涨 8.5% 返回 0.085）。"""
    if period <= 0 or len(values) < period + 1:
        return None
    base = values[-(period + 1)]
    if base <= 0:
        return None
    return (values[-1] - base) / base


def volatility(values: Sequence[float], period: int = 20, annual_days: int = 252) -> float | None:
    """N 日历史年化波动率（比例值，例如 22% 返回 0.22）。"""
    if period < 2 or len(values) < period + 1:
        return None
    window = values[-(period + 1):]
    rets: list[float] = []
    for i in range(1, len(window)):
        prev = window[i - 1]
        curr = window[i]
        if prev <= 0 or curr <= 0:
            return None
        rets.append((curr - prev) / prev)
    mean = sum(rets) / len(rets)
    variance = sum((r - mean) ** 2 for r in rets) / (len(rets) - 1)
    return math.sqrt(max(0.0, variance)) * math.sqrt(annual_days)


def max_drawdown(values: Sequence[float], period: int | None = None) -> float | None:
    """区间最大回撤比例（0~1 非负比例，例如最大回撤 15% 返回 0.15）。"""
    subset = values[-period:] if (period is not None and period > 0) else values
    if len(subset) < 2:
        return None
    peak = subset[0]
    mdd = 0.0
    for v in subset:
        if v > peak:
            peak = v
        elif peak > 0:
            dd = (peak - v) / peak
            if dd > mdd:
                mdd = dd
    return mdd


def current_drawdown(values: Sequence[float], period: int = 250) -> float | None:
    """当前价格距近 N 日最高点的回撤比例（0~1 非负比例，创新高时为 0.0）。"""
    if period <= 0 or len(values) < 2:
        return None
    subset = values[-period:] if len(values) >= period else values
    if len(subset) < min(20, period):
        return None
    peak = max(subset)
    if peak <= 0:
        return None
    return max(0.0, (peak - subset[-1]) / peak)


def rolling_percentile(values: Sequence[float], period: int = 250, min_points: int = 60) -> float | None:
    """最新值在过去 ``period`` 个样本中的历史分位（返回 0.0 ~ 100.0 百分数）。"""
    if period <= 0 or not values:
        return None
    subset = values[-period:] if len(values) > period else values
    required = min(period, max(10, min_points))
    if len(subset) < required:
        return None
    latest = subset[-1]
    less = 0
    equal = 0
    for v in subset:
        if v < latest:
            less += 1
        elif v == latest:
            equal += 1
    return round(((less + 0.5 * max(0, equal - 1)) / max(1, len(subset) - 1)) * 100.0, 2)
