# -*- coding: utf-8 -*-
"""ETF 策略沙箱 AST 安全审计、防未来函数、T+1 撮合与内置模板单元测试。"""

from __future__ import annotations

import json
import math
import os
import subprocess
import sys
import unittest
from datetime import date, timedelta
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
RESOURCES_DIR = REPO_ROOT / "backend" / "src" / "main" / "resources"
if str(RESOURCES_DIR) not in sys.path:
    sys.path.insert(0, str(RESOURCES_DIR))

from backtest.engine import StrategyRuntimeError, run_backtest  # noqa: E402
from backtest.sandbox_ast import SandboxSecurityError, validate_and_extract_meta  # noqa: E402
from backtest.templates import BUILTIN_TEMPLATES, list_templates  # noqa: E402


def _make_synthetic_market(days: int = 360) -> dict[str, dict]:
    """生成带预热期与趋势波动的合成 ETF 前复权日线与估值序列。"""
    base = date(2023, 1, 2)
    configs = {
        "510300": ("沪深300ETF", 4.00, 0.0005, 0.04),
        "159915": ("创业板ETF", 2.20, 0.0008, 0.08),
        "513100": ("纳指ETF", 1.10, 0.0011, 0.05),
        "518880": ("黄金ETF", 4.60, 0.0006, 0.025),
        "512890": ("红利低波ETF", 1.00, 0.0007, 0.03),
    }
    out: dict[str, dict] = {}
    cur = base
    trade_days: list[str] = []
    while len(trade_days) < days:
        if cur.weekday() < 5:
            trade_days.append(cur.isoformat())
        cur += timedelta(days=1)

    for code, (name, p0, drift, amp) in configs.items():
        bars = []
        vals = []
        phase_offset = int(code[-2:]) * 0.3
        for idx, d in enumerate(trade_days):
            wave = amp * math.sin(idx / 18.0 + phase_offset) + 0.012 * math.sin(idx * 1.7 + phase_offset)
            close = round(p0 * math.exp(drift * idx + wave), 4)
            open_px = round(close * (1.0 - 0.002 * math.cos(idx)), 4)
            high_px = round(max(open_px, close) * 1.006, 4)
            low_px = round(min(open_px, close) * 0.994, 4)
            bars.append({
                "date": d,
                "open": open_px,
                "high": high_px,
                "low": low_px,
                "close": close,
                "volume": 1_000_000 + idx * 1000,
                "amount": round(close * (1_000_000 + idx * 1000), 2),
            })
            if code != "518880":
                pe = round(12.0 + 4.0 * math.sin(idx / 24.0 + phase_offset), 2)
                vals.append({
                    "date": d,
                    "pe": pe,
                    "pb": round(pe / 8.0, 2),
                    "dividendYield": 2.5,
                    "pePercentile": round(50.0 + 40.0 * math.sin(idx / 24.0 + phase_offset), 2),
                })
        out[code] = {"code": code, "name": name, "bars": bars, "valuations": vals}
    return out


class BacktestSandboxTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls) -> None:
        cls.market_data = _make_synthetic_market(360)
        sample_dates = [b["date"] for b in cls.market_data["510300"]["bars"]]
        cls.start_date = sample_dates[100]
        cls.end_date = sample_dates[-1]

    def test_ast_blocks_dangerous_imports_and_dunders(self) -> None:
        bad_snippets = [
            "import os\ndef on_bar(ctx): pass",
            "import subprocess as sp\ndef on_bar(ctx): pass",
            "from pathlib import Path\ndef on_bar(ctx): pass",
            "from math import *\ndef on_bar(ctx): pass",
            "def on_bar(ctx):\n    open('/etc/passwd')",
            "def on_bar(ctx):\n    eval('1+1')",
            "def on_bar(ctx):\n    x = ().__class__.__bases__[0].__subclasses__()",
            "def on_bar(ctx):\n    getattr(ctx, '_cash')",
            "async def on_bar(ctx):\n    pass",
            "def init(ctx):\n    pass",  # 缺少 on_bar
        ]
        for snippet in bad_snippets:
            with self.subTest(snippet=snippet[:40]):
                with self.assertRaises(SandboxSecurityError):
                    validate_and_extract_meta(snippet)

    def test_ast_extracts_strategy_meta_safely(self) -> None:
        code = """
import math
STRATEGY_META = {
    "name": "测试双均线",
    "symbols": ["510300", "513100"],
    "benchmark": "510300",
    "params": {"fast": 10, "slow": 30}
}
def init(ctx):
    ctx.state["ok"] = math.sqrt(4)
def on_bar(ctx):
    pass
"""
        res = validate_and_extract_meta(code)
        self.assertTrue(res.valid)
        self.assertTrue(res.has_init)
        self.assertEqual(res.meta["name"], "测试双均线")
        self.assertEqual(res.meta["symbols"], ["510300", "513100"])
        self.assertEqual(res.meta["params"]["fast"], 10)

    def test_no_lookahead_and_next_open_execution(self) -> None:
        code = """
def init(ctx):
    ctx.state["seen_lengths"] = []

def on_bar(ctx):
    # 验证任何一天拿到的最新 K 线日期严格等于 ctx.today，绝不泄露未来
    bars = ctx.bars("510300")
    assert bars[-1]["date"] == ctx.today
    ctx.state["seen_lengths"].append(len(bars))
    if ctx.bar_index == 0:
        ctx.order_target_percent("510300", 0.5, reason="首日收盘发出半仓信号")
    elif ctx.bar_index == 5:
        ctx.close_position("510300", reason="第6日收盘发出清仓信号")
"""
        report = run_backtest({
            "code": code,
            "symbols": ["510300"],
            "benchmark": "510300",
            "startDate": self.start_date,
            "endDate": self.end_date,
            "initialCapital": 100_000,
            "executionMode": "NEXT_OPEN",
            "marketData": self.market_data,
        })
        trades = report["trades"]
        self.assertEqual(len(trades), 2)
        curve_dates = [pt["date"] for pt in report["equityCurve"]]
        # NEXT_OPEN 下，第 0 日收盘信号必须在第 1 日开盘成交，且买在 100 份整手
        self.assertEqual(trades[0]["signalDate"], curve_dates[0])
        self.assertEqual(trades[0]["date"], curve_dates[1])
        self.assertEqual(trades[0]["side"], "BUY")
        self.assertEqual(trades[0]["shares"] % 100, 0)
        # 第 5 日信号在第 6 日开盘卖出，且计算出 realizedPnl
        self.assertEqual(trades[1]["signalDate"], curve_dates[5])
        self.assertEqual(trades[1]["date"], curve_dates[6])
        self.assertEqual(trades[1]["side"], "SELL")
        self.assertIsNotNone(trades[1]["realizedPnl"])

    def test_t_plus_one_blocks_same_day_sell_in_same_close_mode(self) -> None:
        code = """
def on_bar(ctx):
    if ctx.bar_index == 0:
        ctx.order_target_percent("510300", 0.8, reason="当日买入")
    elif ctx.bar_index == 1:
        ctx.close_position("510300", reason="次日正常可卖")
"""
        report = run_backtest({
            "code": code,
            "symbols": ["510300"],
            "benchmark": "510300",
            "startDate": self.start_date,
            "endDate": self.end_date,
            "initialCapital": 100_000,
            "executionMode": "SAME_CLOSE",
            "feeConfig": {"tPlusOne": True, "commissionRate": 0.0001, "slippageRate": 0.0},
            "marketData": self.market_data,
        })
        self.assertEqual(len(report["trades"]), 2)
        self.assertEqual(report["trades"][0]["side"], "BUY")
        self.assertEqual(report["trades"][1]["side"], "SELL")

    def test_all_four_builtin_templates_pass_ast_and_run_cleanly(self) -> None:
        bundle = list_templates()
        self.assertIn("STRATEGY_META", bundle["aiPromptSpec"])
        self.assertEqual(len(BUILTIN_TEMPLATES), 4)

        for tpl in BUILTIN_TEMPLATES:
            with self.subTest(template=tpl["key"]):
                report = run_backtest({
                    "code": tpl["code"],
                    "symbols": tpl["symbols"],
                    "benchmark": tpl["benchmark"],
                    "params": tpl["params"],
                    "startDate": self.start_date,
                    "endDate": self.end_date,
                    "initialCapital": 100_000,
                    "executionMode": "NEXT_OPEN",
                    "marketData": self.market_data,
                })
                self.assertGreater(len(report["equityCurve"]), 100)
                self.assertGreater(report["metrics"]["tradeCount"], 0)
                self.assertIsNotNone(report["metrics"]["cagrPct"])
                self.assertGreater(report["metrics"]["finalValue"], 0)

    def test_cli_sandbox_runner_with_cleared_env(self) -> None:
        runner = RESOURCES_DIR / "backtest" / "sandbox_runner.py"
        tpl = BUILTIN_TEMPLATES[0]
        payload = {
            "code": tpl["code"],
            "symbols": tpl["symbols"],
            "benchmark": tpl["benchmark"],
            "startDate": self.start_date,
            "endDate": self.end_date,
            "initialCapital": 100_000,
            "marketData": self.market_data,
        }
        # 模拟最小化无敏感凭据环境变量启动独立子进程
        minimal_env = {"PYTHONIOENCODING": "UTF-8"}
        if os.name == "nt":
            for k in ("SYSTEMROOT", "PATH", "TEMP", "TMP"):
                if k in os.environ:
                    minimal_env[k] = os.environ[k]
        proc = subprocess.run(
            [sys.executable, "-I", str(runner), "--mode", "run"],
            input=json.dumps(payload).encode("utf-8"),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=minimal_env,
            timeout=10,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr.decode("utf-8", errors="replace"))
        resp = json.loads(proc.stdout.decode("utf-8"))
        self.assertTrue(resp["ok"], msg=str(resp))
        self.assertIn("metrics", resp["data"])

    def test_runtime_error_reports_exact_strategy_line(self) -> None:
        code = """
def on_bar(ctx):
    x = 10
    y = 0
    z = x / y
"""
        with self.assertRaises(StrategyRuntimeError) as cm:
            run_backtest({
                "code": code,
                "symbols": ["510300"],
                "startDate": self.start_date,
                "endDate": self.end_date,
                "marketData": self.market_data,
            })
        self.assertIn("第 5 行", str(cm.exception))

    def test_chinext_etf_uses_20pct_limit_and_logs_non_positive_qfq_bars(self) -> None:
        from backtest.engine import _limit_ratio_for_etf

        self.assertGreater(_limit_ratio_for_etf("159915", "创业板ETF"), 0.19)
        self.assertGreater(_limit_ratio_for_etf("159949", "创业板50ETF"), 0.19)
        self.assertGreater(_limit_ratio_for_etf("159999", "某创业板成长ETF"), 0.19)
        self.assertLess(_limit_ratio_for_etf("510300", "沪深300ETF"), 0.11)

        # 含历史非正前复权收盘价时，引擎应显式记录日志提醒而非静默吞掉
        market_copy = json.loads(json.dumps(self.market_data))
        market_copy["510300"]["bars"].insert(0, {
            "date": "2012-06-01", "open": -0.1, "high": -0.1, "low": -0.1, "close": -0.1,
            "volume": 1000, "amount": 1000,
        })
        report = run_backtest({
            "code": "def on_bar(ctx):\n    pass\n",
            "symbols": ["510300"],
            "benchmark": "510300",
            "startDate": self.start_date,
            "endDate": self.end_date,
            "marketData": market_copy,
        })
        self.assertTrue(any("非正前复权收盘价" in line for line in report["logs"]))

    def test_ast_blocks_operator_attrgetter_and_numpy_io_escape(self) -> None:
        escape_snippets = [
            "from operator import attrgetter\ndef on_bar(ctx):\n    attrgetter('__class__')(())\n",
            "import operator\ndef on_bar(ctx):\n    pass\n",
            "import numpy as np\ndef on_bar(ctx):\n    np.loadtxt('/etc/passwd')\n",
            "import numpy as np\ndef on_bar(ctx):\n    np.fromfile('/etc/passwd')\n",
            "import numpy.ctypeslib as cl\ndef on_bar(ctx):\n    pass\n",
            "from numpy import memmap\ndef on_bar(ctx):\n    pass\n",
            "def on_bar(ctx):\n    s = '__subclasses__'\n",
        ]
        for snippet in escape_snippets:
            with self.subTest(snippet=snippet[:50]):
                with self.assertRaises(SandboxSecurityError):
                    validate_and_extract_meta(snippet)

    def test_same_close_deferred_sell_executes_without_new_intents(self) -> None:
        # 构造第 2 天停牌（无行情），第 3 天复牌：策略在第 1 天建仓、第 2 天平仓（因停牌顺延）、第 3 天不发任何指令
        market_copy = json.loads(json.dumps(self.market_data))
        bars = market_copy["510300"]["bars"]
        start_idx = 100
        # 删除 start_idx + 1 的 510300 行情（保留基准 518880 让交易日历存在该日 -> 510300 停牌）
        suspended_day = bars[start_idx + 1]["date"]
        del bars[start_idx + 1]
        code = """
def on_bar(ctx):
    if ctx.bar_index == 0:
        ctx.order_target_percent("510300", 0.5, "首日建仓")
    elif ctx.bar_index == 1:
        ctx.close_position("510300", "停牌日发出平仓")
"""
        report = run_backtest({
            "code": code,
            "symbols": ["510300"],
            "benchmark": "518880",
            "startDate": bars[start_idx]["date"],
            "endDate": bars[start_idx + 5]["date"],
            "executionMode": "SAME_CLOSE",
            "marketData": market_copy,
        })
        sell_trades = [t for t in report["trades"] if t["side"] == "SELL"]
        self.assertEqual(len(sell_trades), 1, f"停牌日 {suspended_day} 顺延的平仓单必须在复牌日自动执行")
        self.assertGreater(sell_trades[0]["date"], suspended_day)


if __name__ == "__main__":
    unittest.main()
