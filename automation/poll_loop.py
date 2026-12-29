# -*- coding: utf-8 -*-
"""按北京时间整分对齐，每分钟询问是否有到期订阅并生成主题段。"""
import json
import os
import sys
import threading
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path

BEIJING_TZ = timezone(timedelta(hours=8))

# 日志模块与各报告脚本同在 scripts/ 下，先把它挂进 sys.path 再导入
SCRIPTS_DIR = Path(__file__).resolve().parent / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from logging_setup import setup_logging  # noqa: E402

logger = setup_logging("poller")

# 指数池每天 16:30 后同步一次（收盘 + 估值数据源更新完毕）。
# **只按日期门控，与订阅无关**：没有订阅的部署也要刷新池子，挂到订阅到期分支上就永远不跑。
INDEX_POOL_SYNC_HOUR = 16
INDEX_POOL_SYNC_MINUTE = 30

# 大盘与 ETF 消息面日报每天 15:35 后（收盘点评发布后）自动归档一次。
MARKET_PULSE_SYNC_HOUR = 15
MARKET_PULSE_SYNC_MINUTE = 35

# ops_heartbeat.detail 列上限 255 字符，心跳载荷保持严格紧凑。
HEARTBEAT_DETAIL_MAX = 250


def now_beijing():
    return datetime.now(BEIJING_TZ)


def seconds_until_next_minute(now=None):
    current = now if now is not None else now_beijing()
    nxt = current.replace(second=0, microsecond=0) + timedelta(minutes=1)
    return max(0.05, (nxt - current).total_seconds())


class PollerRuntimeState:
    """线程安全的轮询运行态：分离「进程存活心跳」与「主循环真实推进进度 / 最近异常 / 实际数据日期」。"""

    def __init__(self):
        self._lock = threading.Lock()
        self.state = "starting"
        self.loop_count = 0
        self.last_loop_ok = None
        self.last_task = None
        self.last_data_date = None
        self.err_cnt = 0
        self.last_err = ""

    def mark_loop_start(self):
        with self._lock:
            self.state = "running"

    def mark_task_ok(self, task_name, data_date=None):
        with self._lock:
            if task_name:
                self.last_task = str(task_name)[:24]
            if data_date:
                self.last_data_date = str(data_date)[:10]

    def mark_error(self, task_name, exc_or_msg):
        msg = f"{task_name}:{exc_or_msg}" if task_name else str(exc_or_msg)
        clean = " ".join(msg.split())[:48]
        with self._lock:
            self.err_cnt += 1
            self.last_err = clean

    def mark_loop_done(self, had_error=False, now=None):
        ts = (now if now is not None else now_beijing()).replace(tzinfo=None, microsecond=0).isoformat()
        with self._lock:
            self.state = "idle"
            self.loop_count += 1
            if not had_error:
                self.last_loop_ok = ts
                self.err_cnt = 0
                self.last_err = ""

    def format_heartbeat_detail(self):
        with self._lock:
            payload = {
                "state": self.state,
                "loop": self.loop_count,
                "lastLoopOk": self.last_loop_ok,
                "lastTask": self.last_task,
                "lastDataDate": self.last_data_date,
                "errCnt": self.err_cnt,
            }
            if self.last_err:
                payload["lastErr"] = self.last_err
        encoded = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
        if len(encoded) <= HEARTBEAT_DETAIL_MAX:
            return encoded
        if "lastErr" in payload:
            overflow = len(encoded) - HEARTBEAT_DETAIL_MAX
            payload["lastErr"] = payload["lastErr"][: max(0, len(payload["lastErr"]) - overflow - 1)]
            encoded = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
        return encoded[:HEARTBEAT_DETAIL_MAX]


_RUNTIME_STATE = PollerRuntimeState()


def load_daily_report():
    if str(SCRIPTS_DIR) not in sys.path:
        sys.path.insert(0, str(SCRIPTS_DIR))
    import daily_report
    return daily_report


def load_index_pool_sync():
    if str(SCRIPTS_DIR) not in sys.path:
        sys.path.insert(0, str(SCRIPTS_DIR))
    import index_pool_sync
    return index_pool_sync


def load_market_pulse_sync():
    if str(SCRIPTS_DIR) not in sys.path:
        sys.path.insert(0, str(SCRIPTS_DIR))
    import market_pulse_sync
    return market_pulse_sync


def _is_china_non_trading_day(day) -> bool:
    if day.weekday() >= 5:
        return True
    iso = day.isoformat()
    ranges = (
        ("2025-01-01", "2025-01-01"), ("2025-01-28", "2025-02-04"),
        ("2025-04-04", "2025-04-04"), ("2025-05-01", "2025-05-05"),
        ("2025-06-02", "2025-06-02"), ("2025-10-01", "2025-10-08"),
        ("2026-01-01", "2026-01-02"), ("2026-02-16", "2026-02-23"),
        ("2026-04-06", "2026-04-06"), ("2026-05-01", "2026-05-05"),
        ("2026-06-19", "2026-06-19"), ("2026-09-25", "2026-09-25"),
        ("2026-10-01", "2026-10-07"), ("2027-01-01", "2027-01-01"),
        ("2027-02-05", "2027-02-12"), ("2027-04-05", "2027-04-05"),
        ("2027-05-03", "2027-05-05"), ("2027-06-09", "2027-06-09"),
        ("2027-09-15", "2027-09-15"), ("2027-10-01", "2027-10-07"),
    )
    return any(s <= iso <= e for s, e in ranges)


def should_sync_market_pulse(now, last_settled_date):
    """今天该不该触发每日大盘与 ETF 消息面归档。纯函数，交易日 15:35 后每日一次（跳过周末与法定节假日）。"""
    if _is_china_non_trading_day(now.date()):
        return False
    if (now.hour, now.minute) < (MARKET_PULSE_SYNC_HOUR, MARKET_PULSE_SYNC_MINUTE):
        return False
    return last_settled_date != now.date().isoformat()


def sync_market_pulse_once(market_pulse_sync=None, now=None, runtime_state=None):
    """轮询循环里的消息面日报归档。任何异常都不冒出主循环。"""
    try:
        module = market_pulse_sync if market_pulse_sync is not None else load_market_pulse_sync()
        current = now if now is not None else now_beijing()
        settled = module.settled_date()
        if not should_sync_market_pulse(current, settled):
            if runtime_state is not None and isinstance(settled, str) and len(settled) == 10:
                runtime_state.mark_task_ok(None, data_date=settled)
            return False
        ok = bool(module.sync_market_pulse())
        if ok and runtime_state is not None:
            runtime_state.mark_task_ok("market_pulse", data_date=current.date().isoformat())
        return ok
    except Exception as exc:
        logger.exception("大盘与 ETF 消息面归档异常")
        if runtime_state is not None:
            runtime_state.mark_error("market_pulse", type(exc).__name__)
        return False


def should_sync_index_pool(now, latest_trade_date, prices_settled=True):
    """今天该不该同步指数池。**纯函数**，时间、库里的值与日线段状态都由调用方给。"""
    if _is_china_non_trading_day(now.date()):
        return False
    if (now.hour, now.minute) < (INDEX_POOL_SYNC_HOUR, INDEX_POOL_SYNC_MINUTE):
        return False
    if latest_trade_date != now.date().isoformat():
        return True
    return not prices_settled


def sync_index_pool_once(index_pool_sync=None, now=None, runtime_state=None):
    """轮询循环里的指数池同步。**任何异常都不许冒出来**——它跟在订阅生成后面跑，
    漏做一次订阅和进程崩掉是两件事，不能混在一起。"""
    try:
        module = index_pool_sync if index_pool_sync is not None else load_index_pool_sync()
        current = now if now is not None else now_beijing()
        latest = module.latest_valuation_trade_date(module.PROBE_INDEX_CODE)
        prices_settled = bool(module.prices_synced_today())
        if not should_sync_index_pool(current, latest, prices_settled):
            if runtime_state is not None and isinstance(latest, str) and len(latest) == 10:
                runtime_state.mark_task_ok(None, data_date=latest)
            return False
        ok = bool(module.sync_index_pool())
        if ok and runtime_state is not None:
            runtime_state.mark_task_ok("index_pool", data_date=current.date().isoformat())
        return ok
    except Exception as exc:
        logger.exception("指数池同步异常")
        if runtime_state is not None:
            runtime_state.mark_error("index_pool", type(exc).__name__)
        return False


def run_once(daily_report=None, index_pool_sync=None, market_pulse_sync=None, runtime_state=None, now=None):
    os.environ["MODE"] = "poll"
    state = runtime_state if runtime_state is not None else _RUNTIME_STATE
    current = now if now is not None else now_beijing()
    state.mark_loop_start()
    had_error = False

    report = daily_report if daily_report is not None else load_daily_report()
    try:
        report.main()
        state.mark_task_ok("daily_report", data_date=current.date().isoformat())
    except SystemExit as exc:
        if exc.code not in (0, None):
            had_error = True
            state.mark_error("daily_report", f"exit_{exc.code}")
            logger.warning("本轮轮询退出码 %s", exc.code)
        else:
            state.mark_task_ok("daily_report", data_date=current.date().isoformat())
    except Exception as exc:
        had_error = True
        state.mark_error("daily_report", type(exc).__name__)
        logger.exception("本轮订阅轮询异常")

    sync_market_pulse_once(market_pulse_sync=market_pulse_sync, now=current, runtime_state=state)
    sync_index_pool_once(index_pool_sync=index_pool_sync, now=current, runtime_state=state)
    state.mark_loop_done(had_error=had_error, now=current)


def start_heartbeat(daily_report, runtime_state=None):
    state = runtime_state if runtime_state is not None else _RUNTIME_STATE

    def beat():
        while True:
            try:
                daily_report.post_poller_heartbeat(state.format_heartbeat_detail())
            except Exception:
                logger.warning("心跳线程异常", exc_info=True)
            time.sleep(60)

    thread = threading.Thread(target=beat, name="poller-heartbeat", daemon=True)
    thread.start()
    return thread


def loop(sleep=time.sleep, daily_report=None):
    logger.info("订阅生成器已启动，按北京时间整分对齐")
    report = daily_report if daily_report is not None else load_daily_report()
    start_heartbeat(report, runtime_state=_RUNTIME_STATE)
    while True:
        # 每分钟一条，放 debug，需要时用 LOG_LEVEL=DEBUG 打开
        logger.debug("轮询 %s", now_beijing().strftime("%H:%M:%S"))
        run_once(daily_report=report, runtime_state=_RUNTIME_STATE)
        try:
            report.post_poller_heartbeat(_RUNTIME_STATE.format_heartbeat_detail())
        except Exception:
            logger.debug("轮询结束心跳刷新跳过", exc_info=True)
        sleep(seconds_until_next_minute())


if __name__ == "__main__":
    loop()
