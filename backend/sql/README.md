# 数据库手工迁移说明（MySQL 8.0）

本项目不使用 Flyway / Liquibase，数据库结构由全量初始化脚本与按版本递增的手工 SQL 组成。

## 1. 全新空库初始化

直接执行全量脚本即可建齐全部核心表（含 `users`、`invite_code`、`push_*`、`reports`、`topic_sections` 及 V7–V33 全部投研与业务表）：

```bash
mysql -u root -p < backend/sql/init.sql
```

> 后端启动时各 `*SchemaRepairRunner` 也会对业务增量表执行幂等检查与补建，但 `V15__investment_warehouse.sql` 数仓表由 `WarehouseSchemaGuard` 只读校验、不自动建表。

## 2. 存量旧库增量升级顺序

按以下顺序手工依次执行（先备份数据库）：

1. `V2__multi_tenant.sql`
2. `V3__content_growth.sql`、`V3__shop_analytics.sql`（历史同号脚本，彼此独立无依赖，可任选先后）
3. `V4__shop_csv_import.sql`、`V4__subscription_topic_schedules.sql`（历史同号脚本，彼此独立无依赖）
4. `V5__demo_account.sql`
5. `V6__push_delivery_hardening.sql`
6. `V7__market_data_history.sql`
7. `V8__report_ingest_idempotency.sql`
8. `V9__report_business_date_idempotency.sql`
9. `V10__topic_sections_and_user_reports.sql`
10. `V11__topic_windows_and_display_time.sql`
11. `V12__ops_heartbeat_and_generation_status.sql`
12. `V13__screener_prefetch.sql`
13. `V14__screener_scan_history.sql`
14. `V15__investment_warehouse.sql`（代码查询 v2 与 Python 数仓前置必选）
15. `V16__market_pulse_journal.sql`
16. `V17__etf_strategy_backtest.sql`
17. `V18__user_portfolio_monitor.sql`
18. `V19__portfolio_briefing_reports.sql`
19. `V20__realtime_news_radar.sql`
20. `V21__news_radar_ai_and_calendar.sql`
21. `V22__portfolio_analytics_and_alerts.sql`
22. `V23__macro_calendar_monitor.sql`
23. `V24__invest_closed_loop_upgrade.sql`
24. `V25__etf_observation.sql`
25. `V26__market_flow_ledger.sql`
26. `V27__pre_market_etf_briefing.sql`
27. `V28__global_benchmark_kline.sql`
28. `V29__intraday_etf_briefing.sql`
29. `V30__market_quotes_kline_daily.sql`
30. `V31__sector_moneyflow_daily.sql`
31. `V32__market_watch_push_settings.sql`
32. `V33__portfolio_discipline_and_ledger.sql`
