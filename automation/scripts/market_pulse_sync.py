# -*- coding: utf-8 -*-
"""每日收盘后（15:35 起）触发大盘与 ETF 消息面研判简报自动归档入库。

由 poll_loop 按日期门控调用，或手工独立运行：
    python automation/scripts/market_pulse_sync.py
"""

from __future__ import annotations

import os
import sys
from datetime import datetime, timedelta, timezone

import requests

_SCRIPTS_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

from logging_setup import setup_logging  # noqa: E402

logger = setup_logging("market_pulse_sync")
BEIJING_TZ = timezone(timedelta(hours=8))

# 进程级当日已归档记忆与失败冷却控制：避免同一天重复请求或异常时每分钟狂刷 AI/行情源
_LAST_SETTLED_DATE: str | None = None
_RETRY_BACKOFF_SECONDS = 600  # 10 分钟退避冷却
_MAX_DAILY_ATTEMPTS = 6
_LAST_ATTEMPT_DATE: str | None = None
_LAST_ATTEMPT_AT: datetime | None = None
_ATTEMPT_COUNT_TODAY: int = 0

SETTLED_STATUSES = {"SAVED", "ALREADY_FINALIZED", "NON_TRADING_DAY"}


def now_beijing() -> datetime:
    return datetime.now(BEIJING_TZ)


def settled_date() -> str | None:
    return _LAST_SETTLED_DATE


def mark_settled(date_iso: str | None) -> None:
    global _LAST_SETTLED_DATE
    _LAST_SETTLED_DATE = date_iso


def reset_retry_state() -> None:
    global _LAST_ATTEMPT_DATE, _LAST_ATTEMPT_AT, _ATTEMPT_COUNT_TODAY
    _LAST_ATTEMPT_DATE = None
    _LAST_ATTEMPT_AT = None
    _ATTEMPT_COUNT_TODAY = 0


def _can_attempt_now(now: datetime) -> bool:
    today_iso = now.date().isoformat()
    if _LAST_ATTEMPT_DATE != today_iso:
        return True
    if _ATTEMPT_COUNT_TODAY >= _MAX_DAILY_ATTEMPTS:
        return False
    if _LAST_ATTEMPT_AT is not None and (now - _LAST_ATTEMPT_AT).total_seconds() < _RETRY_BACKOFF_SECONDS:
        return False
    return True


def _record_attempt(now: datetime) -> None:
    global _LAST_ATTEMPT_DATE, _LAST_ATTEMPT_AT, _ATTEMPT_COUNT_TODAY
    today_iso = now.date().isoformat()
    if _LAST_ATTEMPT_DATE != today_iso:
        _LAST_ATTEMPT_DATE = today_iso
        _ATTEMPT_COUNT_TODAY = 1
    else:
        _ATTEMPT_COUNT_TODAY += 1
    _LAST_ATTEMPT_AT = now


def sync_market_pulse(run_id: str | None = None, *, ignore_backoff: bool = False) -> bool:
    """调用后端受保护的 /api/market-pulse/ingest-daily 接口触发当日消息面抓取与归档。

    按后端真实归档业务状态判定是否定稿：
    - SAVED / ALREADY_FINALIZED / NON_TRADING_DAY -> 标记当日完成并返回 True
    - NOT_CLOSED / DATA_NOT_READY / FAILED / 网络异常 -> 不标记完成，并施加 10 分钟退避与每日最多 6 次上限
    """
    backend_url = (os.environ.get("BACKEND_API_URL") or "").strip().rstrip("/")
    ingest_token = (os.environ.get("REPORT_INGEST_TOKEN") or "").strip()
    if not backend_url or not ingest_token:
        return False

    now = now_beijing()
    today_iso = now.date().isoformat()
    if not ignore_backoff and not _can_attempt_now(now):
        logger.debug("大盘与 ETF 消息面归档处于冷却退避或已达当日重试上限 date=%s attempts=%d",
                     today_iso, _ATTEMPT_COUNT_TODAY)
        return False

    _record_attempt(now)
    effective_run = run_id or f"poller-pulse-{today_iso}"
    session = requests.Session()
    session.trust_env = False
    try:
        resp = session.post(
            f"{backend_url}/api/market-pulse/ingest-daily",
            params={"runId": effective_run},
            headers={"X-Ingest-Token": ingest_token},
            timeout=(5, 45),
        )
        try:
            body = resp.json()
        except ValueError:
            body = None
        if resp.status_code == 200 and isinstance(body, dict) and body.get("code") == 200:
            data = body.get("data") if isinstance(body.get("data"), dict) else {}
            status = data.get("status")
            saved = data.get("saved")
            skipped = data.get("skipped")
            msg = data.get("message") or data.get("reason") or ""

            if status in SETTLED_STATUSES:
                mark_settled(today_iso)
                logger.info("大盘与 ETF 消息面日报归档已收敛 status=%s saved=%s runId=%s msg=%s",
                            status, saved, effective_run, msg)
                return True
            if status is None and (saved is True or skipped is True):
                mark_settled(today_iso)
                logger.info("大盘与 ETF 消息面日报归档已完成(兼容旧响应) saved=%s skipped=%s runId=%s",
                            saved, skipped, effective_run)
                return True

            logger.warning("大盘与 ETF 消息面日报尚未定稿 status=%s saved=%s runId=%s msg=%s（稍后退避重试）",
                           status, saved, effective_run, msg)
            return False
        logger.warning("大盘与 ETF 消息面日报归档返回 HTTP %s body=%s", resp.status_code, body)
        return False
    except requests.RequestException as exc:
        logger.warning("大盘与 ETF 消息面日报归档请求失败: %s", exc)
        return False
    finally:
        session.close()


if __name__ == "__main__":
    today_cli = now_beijing().date().isoformat()
    ok = sync_market_pulse(f"manual-cli-{today_cli}", ignore_backoff=True)
    raise SystemExit(0 if ok else 1)
