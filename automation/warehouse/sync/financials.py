# -*- coding: utf-8 -*-
"""财务报告同步（``md_financial_report``）。

四张东财报表分开取、合并写。**单张失败不拖垮其余三张**：结果标 ``PARTIAL``，
页面能用的字段照常显示，缺的字段保持 NULL。

``available_from`` 取「公告日与报告期较晚者」，防止拿当时还没公告的财报做判断
（前视偏差）。公告日缺失时退回报告期本身——宁可保守，不要用一个可能更早的日期。
"""

from __future__ import annotations

import logging
from datetime import date, datetime, timedelta
from typing import Sequence

from ..db import WarehouseDb, WarehouseDbError
from ..normalize import asset_instrument_code, guess_market, now_beijing, parse_date
from ..rate_limit import RateLimited, SourceCooling
from ..sources.eastmoney import SOURCE_FINANCIAL, SOURCE_VALUATION, EastmoneyClient
from ..sources.tencent import TencentClient
from . import SyncOutcome, combine
from .prices import sync_price_series
from .valuations import sync_stock_valuation

logger = logging.getLogger(__name__)

FINANCIAL_COLUMNS = (
    "stock_code",
    "report_date",
    "report_type",
    "announce_date",
    "available_from",
    "revenue",
    "revenue_yoy",
    "net_profit",
    "net_profit_yoy",
    "roe",
    "gross_margin",
    "net_margin",
    "ocf",
    "total_assets",
    "total_equity",
    "total_liabilities",
    "current_assets",
    "current_liabilities",
    "interest_expense",
    "ebit",
    "goodwill",
    "accounts_receivable",
    "source",
    "fetched_at",
)


def financial_rows(stock_code: str, reports: Sequence[dict], fetched_at: datetime) -> list[dict]:
    rows = []
    for report in reports:
        if not report.get("report_date") or not report.get("report_type"):
            continue
        row = {column: report.get(column) for column in FINANCIAL_COLUMNS}
        row["stock_code"] = stock_code
        row["source"] = SOURCE_FINANCIAL
        row["fetched_at"] = fetched_at
        rows.append(row)
    return rows


def sync_stock_financials(
    db: WarehouseDb,
    eastmoney: EastmoneyClient,
    stock_code: str,
    *,
    fetched_at: datetime | None = None,
) -> SyncOutcome:
    stamp = fetched_at or now_beijing()
    reports, errors = eastmoney.fetch_financial_reports(stock_code)
    if not reports:
        return SyncOutcome(
            "FAILED" if errors else "EMPTY",
            source=SOURCE_FINANCIAL,
            error="; ".join(errors)[:1000] or None,
            detail={"errors": errors},
        )
    written = db.upsert(
        "md_financial_report",
        financial_rows(stock_code, reports, stamp),
        ["stock_code", "report_date", "report_type", "source"],
    )
    return SyncOutcome(
        "PARTIAL" if errors else "OK",
        rows=written,
        source=SOURCE_FINANCIAL,
        error="; ".join(errors)[:1000] or None,
        detail={"errors": errors, "reports": len(reports)},
    )


DEFAULT_ETF_EARNINGS_LIMIT = 30
DEFAULT_STOCK_FUNDAMENTALS_LIMIT = 20


def expected_latest_report_date(as_of: date) -> tuple[date, bool]:
    """根据 A 股财报法定披露窗口返回 `(当前应已披露的最新报告期, 是否处于财报集中披露月)`。

    - 4 月（年报+一季报）、8 月（中报）、10 月（三季报）属于集中披露月，允许按 30 天刷新；
    - 其余非披露月份，若个股已拿到对应最新报告期且资产负债表字段齐全，不再反复重抓，把每日配额留给未入仓新标的。
    """
    y, m = as_of.year, as_of.month
    if m <= 3:
        return date(y - 1, 9, 30), False
    if m == 4:
        return date(y, 3, 31), True
    if m <= 7:
        return date(y, 3, 31), False
    if m == 8:
        return date(y, 6, 30), True
    if m == 9:
        return date(y, 6, 30), False
    if m == 10:
        return date(y, 9, 30), True
    return date(y, 9, 30), False


def sync_etf_constituent_earnings(
    db: WarehouseDb,
    eastmoney: EastmoneyClient,
    *,
    limit: int = DEFAULT_ETF_EARNINGS_LIMIT,
    today: date | None = None,
) -> SyncOutcome:
    """按未达标指数优先 + 全池权重总和补齐缺失近期可比财报的 A 股指数成分股（带财报季感知）。"""
    as_of = today or now_beijing().date()
    safe_limit = max(1, min(int(limit), 100))
    expected_report, in_season = expected_latest_report_date(as_of)
    # 非披露月：已拿到当期预期最新报告期即视为已覆盖，不因 fetched_at 超过 30 天重复拉取
    fresh_clause = (
        "f.fetched_at >= DATE_SUB(%s, INTERVAL 30 DAY)"
        if in_season
        else "(f.fetched_at >= DATE_SUB(%s, INTERVAL 30 DAY) OR f.report_date >= %s)"
    )
    params = (
        (as_of, as_of, as_of, as_of, as_of, safe_limit)
        if in_season
        else (as_of, as_of, as_of, expected_report, as_of, as_of, safe_limit)
    )
    rows = db.query_all(
        f"""
        WITH latest AS (
            SELECT index_code, MAX(as_of) AS as_of FROM md_index_constituent
            WHERE as_of BETWEEN DATE_SUB(%s, INTERVAL 6 MONTH) AND %s AND weight > 0
            GROUP BY index_code
        ), covered AS (
            SELECT DISTINCT f.stock_code
            FROM md_financial_report f
            WHERE {fresh_clause}
              AND f.report_date >= DATE_SUB(%s, INTERVAL 9 MONTH)
              AND f.revenue_yoy IS NOT NULL AND f.net_profit_yoy IS NOT NULL
              AND f.net_profit IS NOT NULL AND COALESCE(f.available_from, f.announce_date) <= %s
        ), idx_cov AS (
            SELECT c.index_code,
                   SUM(c.weight) AS known_weight,
                   SUM(CASE WHEN cv.stock_code IS NOT NULL THEN c.weight ELSE 0 END) AS covered_weight
            FROM md_index_constituent c
            JOIN latest l ON c.index_code = l.index_code AND c.as_of = l.as_of
            LEFT JOIN covered cv ON cv.stock_code = c.stock_code
            WHERE c.weight > 0 AND c.stock_code REGEXP '^(00|30|60|68|43|83|87|92)[0-9]{{4}}$'
            GROUP BY c.index_code
        ), eligible AS (
            SELECT c.stock_code,
                   SUM(c.weight) AS tracked_weight,
                   SUM(CASE WHEN ic.covered_weight * 100 < ic.known_weight * 65 THEN c.weight * 5 ELSE c.weight END) AS priority_weight
            FROM md_index_constituent c
            JOIN latest l ON c.index_code = l.index_code AND c.as_of = l.as_of
            JOIN idx_cov ic ON ic.index_code = c.index_code
            LEFT JOIN covered cv ON cv.stock_code = c.stock_code
            WHERE c.weight > 0
              AND cv.stock_code IS NULL
              AND c.stock_code REGEXP '^(00|30|60|68|43|83|87|92)[0-9]{{4}}$'
            GROUP BY c.stock_code
        )
        SELECT e.stock_code FROM eligible e
        ORDER BY e.priority_weight DESC, e.tracked_weight DESC, e.stock_code
        LIMIT %s
        """,
        params,
    )
    if not rows:
        return SyncOutcome("EMPTY", detail={"reason": "暂无待补齐的 A 股指数成分股财报"})
    parts: dict[str, SyncOutcome] = {}
    for row in rows:
        code = row["stock_code"]
        try:
            parts[code] = sync_stock_financials(db, eastmoney, code)
        except (RateLimited, SourceCooling):
            raise
        except Exception as exc:  # noqa: BLE001 - 单只异常不中断同批其余成分股
            parts[code] = SyncOutcome("FAILED", source=SOURCE_FINANCIAL, error=str(exc))
    return combine("DAILY_ETF_EARNINGS", parts)


INCREMENTAL_VALUATION_LIMIT = 40
MIN_LONG_VALUATION_ROWS = 500
INCREMENTAL_VALUATION_MAX_GAP_DAYS = 45


def sync_top_stock_fundamentals(
    db: WarehouseDb,
    eastmoney: EastmoneyClient,
    *,
    tencent: TencentClient | None = None,
    limit: int = DEFAULT_STOCK_FUNDAMENTALS_LIMIT,
    today: date | None = None,
) -> SyncOutcome:
    """每日滴灌式慢同步：按最新快照市值优先补齐一批高关注个股的多期财报、同源 PE 历史与缺失长日线。

    - **独立按需拆分**：`need_fin` 与 `need_val` 分别判定，估值 30 天到期追平时绝不再连带重抓 28 期财报；
    - **估值增量追平**：已有 ≥500 条同源估值且距最新交易日 ≤45 天时，仅拉最新 40 条（单页）追平；
    - **放宽覆盖盲区**：去掉 `pe_ttm <= 45` / `pb <= 12` 及排除金融与北交所的硬过滤，让高成长科技、红利银行及头部北交所标的均可逐步入仓；
    - 遇到 429/限流直接向上抛出 ``RateLimited`` / ``SourceCooling``，绝不自动重试。
    """
    as_of = today or now_beijing().date()
    safe_limit = max(1, min(int(limit), 50))
    expected_report, in_season = expected_latest_report_date(as_of)
    fin_fresh_clause = (
        "f.fetched_at >= DATE_SUB(%s, INTERVAL 30 DAY)"
        if in_season
        else "(f.fetched_at >= DATE_SUB(%s, INTERVAL 30 DAY) OR f.report_date >= %s)"
    )
    # 供 SELECT 里的 need_fin 与 WHERE 复用同一段财报新鲜度判定（避免重复写参错位）
    fin_exists_sql = f"""
        EXISTS (
            SELECT 1 FROM md_financial_report f
            WHERE f.stock_code = s.stock_code
              AND {fin_fresh_clause}
              AND (f.total_assets IS NULL OR f.current_assets IS NOT NULL OR f.current_liabilities IS NOT NULL)
        )
    """
    val_fresh_sql = """
        EXISTS (
            SELECT 1 FROM md_valuation_daily v
            WHERE v.instrument_code = CONCAT('STOCK:', s.stock_code)
              AND v.source = %s
              AND v.fetched_at >= DATE_SUB(%s, INTERVAL 30 DAY)
        )
    """
    fin_params = (as_of,) if in_season else (as_of, expected_report)
    query_params = (
        *fin_params,
        SOURCE_VALUATION, as_of,
        SOURCE_VALUATION,
        SOURCE_VALUATION,
        *fin_params,
        SOURCE_VALUATION, as_of,
        safe_limit,
    )
    try:
        rows = db.query_all(
            f"""
            WITH latest_snap AS (
                SELECT MAX(snapshot_trade_date) AS trade_date FROM screener_universe_stock
            )
            SELECT s.stock_code,
                   CASE WHEN NOT ({fin_exists_sql}) THEN 1 ELSE 0 END AS need_fin,
                   CASE WHEN NOT ({val_fresh_sql}) THEN 1 ELSE 0 END AS need_val,
                   (SELECT COUNT(*) FROM md_valuation_daily vc
                    WHERE vc.instrument_code = CONCAT('STOCK:', s.stock_code)
                      AND vc.source = %s) AS val_count,
                   (SELECT MAX(vm.trade_date) FROM md_valuation_daily vm
                    WHERE vm.instrument_code = CONCAT('STOCK:', s.stock_code)
                      AND vm.source = %s) AS val_latest_date
            FROM screener_universe_stock s
            JOIN latest_snap ls ON ls.trade_date = s.snapshot_trade_date
            WHERE s.is_etf = 0
              AND s.stock_code REGEXP '^(00|30|60|68|43|83|87|92)[0-9]{{4}}$'
              AND COALESCE(s.total_market_cap, s.float_market_cap, 0) > 0
              AND COALESCE(s.stock_name, '') NOT REGEXP '^(ST|\\*ST)|退'
              AND (NOT ({fin_exists_sql}) OR NOT ({val_fresh_sql}))
            ORDER BY COALESCE(s.total_market_cap, s.float_market_cap, 0) DESC, s.stock_code ASC
            LIMIT %s
            """,
            query_params,
        )
    except WarehouseDbError as exc:
        err_msg = str(exc).lower()
        if "1142" not in err_msg and "denied" not in err_msg and "doesn't exist" not in err_msg:
            raise
        logger.warning(
            "无权读取 screener_universe_stock，降级为按 md_instrument 滴灌补齐（如需按市值降序优先，"
            "请以管理员身份执行 GRANT SELECT ON ai_daily.screener_universe_stock TO 'warehouse'@'%%'）: %s",
            exc,
        )
        rows = db.query_all(
            f"""
            SELECT s.stock_code,
                   CASE WHEN NOT ({fin_exists_sql}) THEN 1 ELSE 0 END AS need_fin,
                   CASE WHEN NOT ({val_fresh_sql}) THEN 1 ELSE 0 END AS need_val,
                   (SELECT COUNT(*) FROM md_valuation_daily vc
                    WHERE vc.instrument_code = CONCAT('STOCK:', s.stock_code)
                      AND vc.source = %s) AS val_count,
                   (SELECT MAX(vm.trade_date) FROM md_valuation_daily vm
                    WHERE vm.instrument_code = CONCAT('STOCK:', s.stock_code)
                      AND vm.source = %s) AS val_latest_date
            FROM (
                SELECT raw_code AS stock_code, name AS stock_name, updated_at
                FROM md_instrument
                WHERE asset_type = 'STOCK'
                  AND status = 'ACTIVE'
                  AND raw_code REGEXP '^(00|30|60|68|43|83|87|92)[0-9]{{4}}$'
                  AND COALESCE(name, '') NOT REGEXP '^(ST|\\*ST)|退'
            ) s
            WHERE (NOT ({fin_exists_sql}) OR NOT ({val_fresh_sql}))
            ORDER BY s.updated_at DESC, s.stock_code ASC
            LIMIT %s
            """,
            query_params,
        )
    if not rows:
        return SyncOutcome("EMPTY", detail={"reason": "暂无待补齐的高市值候选个股财报/估值历史"})

    parts: dict[str, SyncOutcome] = {}
    for row in rows:
        code = row["stock_code"]
        need_fin = bool(row.get("need_fin", True))
        need_val = bool(row.get("need_val", True))
        stock_parts: dict[str, SyncOutcome] = {}
        if need_fin:
            stock_parts["financials"] = sync_stock_financials(db, eastmoney, code)
        if need_val:
            val_count = int(row.get("val_count") or 0)
            val_latest = parse_date(row.get("val_latest_date"))
            use_incremental_val = (
                val_count >= MIN_LONG_VALUATION_ROWS
                and val_latest is not None
                and val_latest >= as_of - timedelta(days=INCREMENTAL_VALUATION_MAX_GAP_DAYS)
            )
            stock_parts["valuation"] = sync_stock_valuation(
                db, eastmoney, code,
                recent_limit=INCREMENTAL_VALUATION_LIMIT if use_incremental_val else None,
            )
        if tencent is not None:
            instrument_key = asset_instrument_code("STOCK", code)
            price_cnt_rows = db.query_all(
                "SELECT COUNT(*) AS cnt FROM md_price_daily WHERE instrument_code = %s AND adj_type = 'QFQ'",
                (instrument_key,),
            )
            existing_bars = int((price_cnt_rows[0] or {}).get("cnt") or 0) if price_cnt_rows else 0
            if existing_bars < 250:
                try:
                    stock_parts["prices"] = sync_price_series(
                        db, eastmoney, tencent,
                        instrument_code=instrument_key,
                        asset_type="STOCK", raw_code=code,
                        market=guess_market(code, "STOCK"),
                    )
                except (RateLimited, SourceCooling):
                    raise
                except Exception as exc:  # noqa: BLE001 - 单只日线失败不丢已写入的财报与估值
                    stock_parts["prices"] = SyncOutcome("FAILED", error=str(exc))
        if stock_parts:
            parts[code] = combine(f"STOCK:{code}", stock_parts)
    if not parts:
        return SyncOutcome("EMPTY", detail={"reason": "候选个股均无需补齐"})
    return combine("STOCK_FUNDAMENTALS_BACKFILL", parts)


__all__ = [
    "DEFAULT_ETF_EARNINGS_LIMIT",
    "DEFAULT_STOCK_FUNDAMENTALS_LIMIT",
    "FINANCIAL_COLUMNS",
    "expected_latest_report_date",
    "financial_rows",
    "sync_etf_constituent_earnings",
    "sync_stock_financials",
    "sync_top_stock_fundamentals",
]
