# -*- coding: utf-8 -*-
"""内置 ETF 实战策略代码模板与「一键复制给外部 AI 的策略编写规范 Prompt」。"""

from __future__ import annotations

from typing import Any

AI_STRATEGY_PROMPT_SPEC = """# BriefMind ETF 量化回测系统 · Python 策略编写规范

请你作为量化策略研究员，根据我的交易思路编写一份**可直接上传至 BriefMind 策略回测实验室运行**的单个 `.py` 策略文件。请严格遵守以下 SDK 接口与沙箱安全约束：

## 1. 安全沙箱硬约束（违反将被 AST 拦截）
- **仅允许导入纯数学与基础计算模块**：`math`, `statistics`, `datetime`, `collections`, `itertools`, `functools`, `decimal`, `numpy`。
- **严禁导入系统/文件/网络模块**：不要 `import os, sys, subprocess, pathlib, requests, urllib, socket, pickle, inspect` 等，也不要使用 `from xxx import *`。
- **严禁使用危险内建函数与双下划线属性**：不要调用 `open()`, `eval()`, `exec()`, `getattr()`, `globals()`, `locals()`，**不要出现任何以 `__` 开头的标识符或属性（包括 `if __name__ == "__main__":` 也不要写！）**。

## 2. 策略文件标准结构
文件顶层需声明可选字典字面量 `STRATEGY_META`（供前端自动填充默认 ETF 池与可调参数）、可选初始化函数 `def init(ctx):` 以及**必选**逐日回调函数 `def on_bar(ctx):`：

```python
STRATEGY_META = {
    "name": "策略中文名称",
    "description": "一句话说明核心逻辑与适用市场环境",
    "symbols": ["510300", "159915", "513100", "518880"],  # 6位沪深场内ETF代码
    "benchmark": "510300",
    "params": {
        "lookback": 20,
        "rebalance_days": 10
    }
}

def init(ctx):
    # 使用 ctx.state 字典保存跨交易日状态
    ctx.state["last_rebalance"] = -999

def on_bar(ctx):
    p = ctx.params
    # 在此编写每日收盘信号逻辑（默认 T+1 次日开盘价撮合，严格无未来函数）
    ...
```

## 3. 上下文 `ctx` 完整可用 API

### 3.1 账户、时间与参数
- `ctx.today` (`str`): 当前交易日 `"YYYY-MM-DD"`
- `ctx.bar_index` (`int`): 从 0 开始的回测区间交易日序号
- `ctx.symbols` (`list[str]`): 当前回测 ETF 代码列表
- `ctx.params` (`dict`): 策略参数字典（优先使用网页端覆盖值）
- `ctx.state` (`dict`): 可自由读写的跨日状态字典
- `ctx.cash` / `ctx.total_value` (`float`): 当前现金 / 总资产（元）
- `ctx.positions` (`dict[str, dict]`): 当前持仓字典，键为代码，值含 `shares`, `sellable_shares`, `avg_cost`, `market_value`, `weight`, `unrealized_pnl_pct`
- `ctx.has_position(code)` (`bool`) / `ctx.position_weight(code)` (`float`, 0~1)

### 3.2 行情与指标查询（已物理截断至 `<= ctx.today`，缺失或样本不足返回 `None`）
- `ctx.has_data(code)` / `ctx.is_trading(code)` (`bool`): 是否已上市有历史数据 / 今日是否正常交易未停牌
- `ctx.price(code)` (`float | None`): 截至今日最新前复权收盘价
- `ctx.close(code, count=N)` / `ctx.open(...)` / `ctx.high(...)` / `ctx.low(...)` / `ctx.volume(...)` / `ctx.amount(...)` (`list[float]`): 最近 N 根前复权序列（升序，`[-1]` 为今日）
- `ctx.bars(code, count=N)` (`list[dict]`): 每项含 `date, open, high, low, close, volume, amount`
- **内置指标助手（样本不足返回 `None`，务必判空 `is not None`）**：
  - `ctx.ma(code, period=20)` / `ctx.ema(code, period=20)` -> `float | None`
  - `ctx.rsi(code, period=14)` -> `float | None` (0~100)
  - `ctx.macd(code, fast=12, slow=26, signal=9)` -> `{"dif": float, "dea": float, "hist": float} | None`
  - `ctx.roc(code, period=20)` -> `float | None` (N日涨跌幅比例，如涨 8% 为 `0.08`)
  - `ctx.volatility(code, period=20)` -> `float | None` (年化波动率比例)
  - `ctx.drawdown(code, period=250)` -> `float | None` (当前距近N日高点回撤比例 0~1)
  - `ctx.max_drawdown(code, period=250)` -> `float | None` (区间最大回撤比例 0~1)
  - `ctx.price_percentile(code, period=250)` -> `float | None` (过去N日价格分位 0~100)
- **指数同源估值查询（黄金/部分跨境ETF无估值源时返回 `None`，必须写好回退逻辑）**：
  - `ctx.pe(code)` / `ctx.pb(code)` / `ctx.dividend_yield(code)` -> `float | None`
  - `ctx.pe_percentile(code, window=1250)` -> `float | None` (0~100)

### 3.3 调仓下单与日志 API（买入自动按 100 份整手取整，默认遵守 T+1）
- `ctx.order_weights({code: weight, ...}, reason="调仓原因")`: **最推荐的多 ETF 组合调仓接口**。未在字典中的旧持仓会自动清仓；引擎自动先卖超配释放现金、再买低配，并自动预留手续费与滑点缓冲。
- `ctx.order_target_percent(code, weight, reason="...")`: 仅调整单只 ETF 到目标仓位比例（0.0 ~ 1.0）。
- `ctx.order_value(code, amount, reason="...")`: 按金额买入（正数）或卖出（负数）。
- `ctx.close_position(code, reason="...")` / `ctx.close_all(reason="...")`: 清仓单只或全部持仓。
- `ctx.log("日志内容")`: 记录关键信号，将展示在回测运行日志中。

请直接输出完整的单个 `.py` 代码（不要写 `if __name__ == "__main__":`），并为每次下单填写清晰的中文 `reason`，方便我在回测交割单与价格图上复盘每笔买卖原因。
"""

BUILTIN_TEMPLATES: list[dict[str, Any]] = [
    {
        "key": "multi_etf_momentum_rotation",
        "name": "多 ETF 动量强弱轮动 + 均线避险",
        "category": "动量轮动",
        "description": "在沪深300、创业板、纳指100与黄金 ETF 之间定期按风险调整动量轮动，若全部跌破趋势均线则空仓避险。",
        "symbols": ["510300", "159915", "513100", "518880"],
        "benchmark": "510300",
        "params": {
            "lookback": 20,
            "ma_filter": 60,
            "rebalance_days": 10,
            "top_n": 1,
            "vol_penalty": 0.3,
        },
        "code": '''# -*- coding: utf-8 -*-
# 策略模板 1：多 ETF 风险调整动量轮动 + 均线趋势避险
# 核心逻辑：每隔 rebalance_days 个交易日，对比池内大类 ETF 的近 lookback 日动量；
#           结合波动率适度惩罚暴涨暴跌标的，且仅买入站上 ma_filter 均线的强势品种；
#           若全部标的均处于均线下方，则阶段性空仓持币控制大级别回撤。

STRATEGY_META = {
    "name": "多 ETF 动量强弱轮动 + 均线避险",
    "description": "在沪深300、创业板、纳指100与黄金 ETF 之间定期按风险调整动量轮动，跌破均线空仓避险",
    "symbols": ["510300", "159915", "513100", "518880"],
    "benchmark": "510300",
    "params": {
        "lookback": 20,
        "ma_filter": 60,
        "rebalance_days": 10,
        "top_n": 1,
        "vol_penalty": 0.3,
    },
}


def init(ctx):
    ctx.state["last_rebalance"] = -999
    ctx.state["current_picks"] = []


def on_bar(ctx):
    p = ctx.params
    rebalance_days = int(p.get("rebalance_days", 10))
    if ctx.bar_index - ctx.state["last_rebalance"] < rebalance_days:
        return

    lookback = int(p.get("lookback", 20))
    ma_window = int(p.get("ma_filter", 60))
    top_n = max(1, int(p.get("top_n", 1)))
    vol_penalty = float(p.get("vol_penalty", 0.3))

    scored = []
    for code in ctx.symbols:
        if not ctx.is_trading(code):
            continue
        px = ctx.price(code)
        ma_val = ctx.ma(code, ma_window)
        mom = ctx.roc(code, lookback)
        vol = ctx.volatility(code, lookback)
        if px is None or ma_val is None or mom is None:
            continue
        # 趋势过滤：收盘价必须位于中期均线上方且近期动量为正
        if px <= ma_val or mom <= 0:
            continue
        adj_score = mom - vol_penalty * (vol if vol is not None else 0.0)
        scored.append((adj_score, mom, code))

    ctx.state["last_rebalance"] = ctx.bar_index

    if not scored:
        if ctx.positions:
            ctx.order_weights({}, reason=f"池内标的均未站上 MA{ma_window} 或动量为负，空仓避险")
            ctx.state["current_picks"] = []
        return

    scored.sort(reverse=True)
    selected = [item[2] for item in scored[:top_n]]
    if selected == ctx.state["current_picks"] and all(ctx.has_position(c) for c in selected):
        return

    weight_each = round(0.98 / len(selected), 4)
    targets = {c: weight_each for c in selected}
    summary = ", ".join(f"{item[2]}(涨幅{item[1]*100:.1f}%)" for item in scored[:top_n])
    ctx.order_weights(targets, reason=f"动量轮动切换至：{summary}")
    ctx.state["current_picks"] = selected
''',
    },
    {
        "key": "all_weather_rebalance",
        "name": "股金跨境四资产动态再平衡",
        "category": "资产配置",
        "description": "按固定目标权重配置沪深300、红利低波、纳指100与黄金 ETF，当任一资产仓位偏离超阈值或到达季度周期时卖高买低恢复平衡。",
        "symbols": ["510300", "512890", "513100", "518880"],
        "benchmark": "510300",
        "params": {
            "w_csi300": 0.25,
            "w_dividend": 0.25,
            "w_nasdaq": 0.25,
            "w_gold": 0.23,
            "drift_threshold": 0.06,
            "min_interval_days": 20,
        },
        "code": '''# -*- coding: utf-8 -*-
# 策略模板 2：股金跨境四资产动态阈值再平衡（低回撤长钱配置）
# 核心逻辑：将资金分散配置于 A股核心宽基(510300)、A股红利低波(512890)、美股纳指(513100) 与 黄金(518880)。
#           低相关性资产组合天然互补；当某类资产大涨导致权重偏离超过 drift_threshold 时自动止盈高配、补仓低配。

STRATEGY_META = {
    "name": "股金跨境四资产动态再平衡",
    "description": "沪深300 + 红利低波 + 纳指100 + 黄金 ETF 组合，按偏离度阈值自动卖高买低再平衡",
    "symbols": ["510300", "512890", "513100", "518880"],
    "benchmark": "510300",
    "params": {
        "w_csi300": 0.25,
        "w_dividend": 0.25,
        "w_nasdaq": 0.25,
        "w_gold": 0.23,
        "drift_threshold": 0.06,
        "min_interval_days": 20,
    },
}


def init(ctx):
    ctx.state["initialized"] = False
    ctx.state["last_rebalance"] = -999


def on_bar(ctx):
    p = ctx.params
    raw_weights = [
        float(p.get("w_csi300", 0.25)),
        float(p.get("w_dividend", 0.25)),
        float(p.get("w_nasdaq", 0.25)),
        float(p.get("w_gold", 0.23)),
    ]
    # 兼容用户在网页上替换标的池数量的情况
    active = [c for c in ctx.symbols if ctx.is_trading(c)]
    if not active:
        return

    if len(ctx.symbols) == 4:
        base_map = dict(zip(ctx.symbols, raw_weights))
    else:
        eq = round(0.98 / len(ctx.symbols), 4)
        base_map = {c: eq for c in ctx.symbols}

    avail_sum = sum(base_map[c] for c in active)
    if avail_sum <= 0:
        return
    scale = min(0.98, avail_sum) / avail_sum
    targets = {c: round(base_map[c] * scale, 4) for c in active}

    if not ctx.state["initialized"]:
        ctx.order_weights(targets, reason="初始建立多资产底仓组合")
        ctx.state["initialized"] = True
        ctx.state["last_rebalance"] = ctx.bar_index
        return

    min_gap = int(p.get("min_interval_days", 20))
    if ctx.bar_index - ctx.state["last_rebalance"] < min_gap:
        return

    drift_limit = float(p.get("drift_threshold", 0.06))
    max_drift = 0.0
    drifted_code = ""
    for c, target_w in targets.items():
        curr_w = ctx.position_weight(c)
        diff = abs(curr_w - target_w)
        if diff > max_drift:
            max_drift = diff
            drifted_code = c

    # 偏离超阈值或满 60 个交易日（约一季度）执行一次再平衡
    quarterly_due = (ctx.bar_index - ctx.state["last_rebalance"]) >= 60 and max_drift >= 0.02
    if max_drift >= drift_limit or quarterly_due:
        ctx.order_weights(
            targets,
            reason=f"触发动态再平衡（{drifted_code} 权重偏离 {max_drift*100:.1f}%）：高抛低吸恢复目标配比",
        )
        ctx.state["last_rebalance"] = ctx.bar_index
''',
    },
    {
        "key": "valuation_drawdown_core_wave",
        "name": "底仓长持 + 低位回撤分批波段",
        "category": "底仓波段",
        "description": "保留基础底仓不错过长期上涨，在价格/估值处于历史低位且站稳短期均线时分批加波段仓，高位走弱时兑现波段份额。",
        "symbols": ["510300"],
        "benchmark": "510300",
        "params": {
            "floor_weight": 0.40,
            "step_weight": 0.20,
            "max_weight": 0.96,
            "low_percentile": 35.0,
            "high_percentile": 80.0,
            "entry_ma": 20,
            "cooldown_days": 10,
        },
        "code": '''# -*- coding: utf-8 -*-
# 策略模板 3：底仓长持 + 低位企稳分批波段（贴合 BriefMind 组合仓位理念）
# 核心逻辑：始终保留 floor_weight（如 4成）核心底仓防踏空；
#           当近一年价格分位（或指数 PE 分位）低于 low_percentile 且收盘重新站上 entry_ma 均线时分批加波段仓；
#           当分位高于 high_percentile 且跌破 entry_ma 均线时分批止盈波段仓，退守底仓。

STRATEGY_META = {
    "name": "底仓长持 + 低位回撤分批波段",
    "description": "保留4成底仓，低分位企稳站上20日线分批加仓，高分位破线兑现波段仓",
    "symbols": ["510300"],
    "benchmark": "510300",
    "params": {
        "floor_weight": 0.40,
        "step_weight": 0.20,
        "max_weight": 0.96,
        "low_percentile": 35.0,
        "high_percentile": 80.0,
        "entry_ma": 20,
        "cooldown_days": 10,
    },
}


def init(ctx):
    ctx.state["built_floor"] = False
    ctx.state["last_action_bar"] = -999


def on_bar(ctx):
    code = ctx.symbols[0]
    if not ctx.is_trading(code):
        return

    p = ctx.params
    floor_w = float(p.get("floor_weight", 0.40))
    step_w = float(p.get("step_weight", 0.20))
    max_w = float(p.get("max_weight", 0.96))
    low_pct = float(p.get("low_percentile", 35.0))
    high_pct = float(p.get("high_percentile", 80.0))
    ma_len = int(p.get("entry_ma", 20))
    cooldown = int(p.get("cooldown_days", 10))

    if not ctx.state["built_floor"]:
        ctx.order_target_percent(code, floor_w, reason=f"建立 {floor_w*100:.0f}% 长期基础底仓")
        ctx.state["built_floor"] = True
        ctx.state["last_action_bar"] = ctx.bar_index
        return

    if ctx.bar_index - ctx.state["last_action_bar"] < cooldown:
        return

    px = ctx.price(code)
    ma_val = ctx.ma(code, ma_len)
    px_pct = ctx.price_percentile(code, 250)
    pe_pct = ctx.pe_percentile(code, 1250)
    if px is None or ma_val is None or px_pct is None:
        return

    # 若该 ETF 有同源指数 PE 分位则与价格分位综合考量，否则仅用价格分位
    effective_pct = (0.5 * px_pct + 0.5 * pe_pct) if pe_pct is not None else px_pct
    curr_w = ctx.position_weight(code)

    if effective_pct <= low_pct and px >= ma_val and curr_w + step_w <= max_w + 0.02:
        new_w = min(max_w, round(curr_w + step_w, 4))
        ctx.order_target_percent(
            code,
            new_w,
            reason=f"低位企稳加仓（综合分位 {effective_pct:.1f}% <= {low_pct:.0f}% 且站上 MA{ma_len}）",
        )
        ctx.state["last_action_bar"] = ctx.bar_index
    elif effective_pct >= high_pct and px < ma_val and curr_w > floor_w + 0.05:
        new_w = max(floor_w, round(curr_w - step_w, 4))
        ctx.order_target_percent(
            code,
            new_w,
            reason=f"高位转弱减波段仓（综合分位 {effective_pct:.1f}% >= {high_pct:.0f}% 且跌破 MA{ma_len}）",
        )
        ctx.state["last_action_bar"] = ctx.bar_index
''',
    },
    {
        "key": "dual_ma_rsi_trend",
        "name": "双均线趋势跟踪 + 移动回撤止损",
        "category": "趋势择时",
        "description": "短期均线上穿长期均线且 RSI 未极度超买时顺势进场，跌破长期均线或从持仓最高点回撤超阈值时离场保护本金。",
        "symbols": ["159915"],
        "benchmark": "510300",
        "params": {
            "fast_ma": 15,
            "slow_ma": 50,
            "rsi_max": 82.0,
            "trailing_stop": 0.10,
        },
        "code": '''# -*- coding: utf-8 -*-
# 策略模板 4：双均线趋势跟踪 + 移动最高点回撤止损（适合弹性较大的成长/行业 ETF）
# 核心逻辑：当快线站上慢线、收盘价在快线上方且 RSI 未过热时满仓顺势持有；
#           持仓期间持续跟踪最高收盘价，一旦从阶段高点回撤超过 trailing_stop 或均线死叉即果断离场。

STRATEGY_META = {
    "name": "双均线趋势跟踪 + 移动回撤止损",
    "description": "快慢均线多头排列顺势持仓，配合持仓最高点移动止损控制极端回撤",
    "symbols": ["159915"],
    "benchmark": "510300",
    "params": {
        "fast_ma": 15,
        "slow_ma": 50,
        "rsi_max": 82.0,
        "trailing_stop": 0.10,
    },
}


def init(ctx):
    ctx.state["peak_since_entry"] = 0.0
    ctx.state["cooldown_until"] = -1


def on_bar(ctx):
    code = ctx.symbols[0]
    if not ctx.is_trading(code):
        return

    p = ctx.params
    fast_n = int(p.get("fast_ma", 15))
    slow_n = int(p.get("slow_ma", 50))
    rsi_max = float(p.get("rsi_max", 78.0))
    stop_dd = float(p.get("trailing_stop", 0.10))

    px = ctx.price(code)
    ma_f = ctx.ma(code, fast_n)
    ma_s = ctx.ma(code, slow_n)
    rsi_val = ctx.rsi(code, 14)
    if px is None or ma_f is None or ma_s is None:
        return

    holding = ctx.has_position(code)
    if not holding:
        if ctx.bar_index < ctx.state["cooldown_until"]:
            return
        not_overbought = (rsi_val is None) or (rsi_val <= rsi_max)
        if ma_f > ma_s and px > ma_f and not_overbought:
            ctx.order_target_percent(
                code,
                0.98,
                reason=f"趋势确认进场（MA{fast_n} > MA{slow_n}，RSI={rsi_val:.1f}）" if rsi_val else "均线多头进场",
            )
            ctx.state["peak_since_entry"] = px
    else:
        if px > ctx.state["peak_since_entry"]:
            ctx.state["peak_since_entry"] = px
        peak = ctx.state["peak_since_entry"]
        dd_from_peak = ((peak - px) / peak) if peak > 0 else 0.0

        if dd_from_peak >= stop_dd:
            ctx.close_position(
                code,
                reason=f"触发移动止损（距持仓高点 {peak:.3f} 回撤 {dd_from_peak*100:.1f}%）",
            )
            ctx.state["peak_since_entry"] = 0.0
            ctx.state["cooldown_until"] = ctx.bar_index + 5
        elif ma_f < ma_s and px < ma_s:
            ctx.close_position(
                code,
                reason=f"趋势转弱离场（MA{fast_n} 下穿 MA{slow_n} 且跌破慢线）",
            )
            ctx.state["peak_since_entry"] = 0.0
''',
    },
]


def list_templates() -> dict[str, Any]:
    return {
        "aiPromptSpec": AI_STRATEGY_PROMPT_SPEC,
        "templates": BUILTIN_TEMPLATES,
    }
