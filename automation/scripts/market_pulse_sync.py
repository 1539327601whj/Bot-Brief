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

# 进程级当日已归档记忆：避免同一天每分钟重复请求后端归档接口
_LAST_SETTLED_DATE: str | None = None


def now_beijing() -> datetime:
    return datetime.now(BEIJING_TZ)


def settled_date() -> str | None:
    return _LAST_SETTLED_DATE


def mark_settled(date_iso: str | None) -> None:
    global _LAST_SETTLED_DATE
    _LAST_SETTLED_DATE = date_iso


def sync_market_pulse(run_id: str | None = None) -> bool:
    """调用后端受保护的 /api/market-pulse/ingest-daily 接口触发当日消息面抓取与归档。"""
    backend_url = (os.environ.get("BACKEND_API_URL") or "").strip().rstrip("/")
    ingest_token = (os.environ.get("REPORT_INGEST_TOKEN") or "").strip()
    if not backend_url or not ingest_token:
        return False

    today_iso = now_beijing().date().isoformat()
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
            mark_settled(today_iso)
            logger.info("大盘与 ETF 消息面日报已同步归档 runId=%s", effective_run)
            return True
        logger.warning("大盘与 ETF 消息面日报归档返回 HTTP %s body=%s", resp.status_code, body)
        return False
    except requests.RequestException as exc:
        logger.warning("大盘与 ETF 消息面日报归档请求失败: %s", exc)
        return False
    finally:
        session.close()


if __name__ == "__main__":
    ok = sync_market_pulse("manual-cli")
    raise SystemExit(0 if ok else 1)
