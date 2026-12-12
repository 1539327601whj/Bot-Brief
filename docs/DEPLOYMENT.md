# 部署与运维手册

本文档涵盖 **BriefMind（Bot-Brief）** 的本地开发、数据库迁移（`init.sql` + `V2`～`V17`）、独立投研数仓最小权限授权、Docker Compose 生产编排、监控冒烟、三步回滚演练与 CI/CD 自托管发布配置。

---

## 1. 环境要求

- Git
- Node.js 18+（CI 使用 Node 20）
- Java 17 & Maven 3.9+
- MySQL 8.0
- Python 3.11+（运行自动化任务、数仓同步与本地策略回测时需要）
- DeepSeek API Key（可选；未配置时 AI 功能优雅降级，不阻塞确定性规则与行情功能）

---

## 2. 数据库初始化与版本化迁移

项目当前采用手工版本化 SQL（未集成 Flyway / Liquibase）。**首次初始化**请严格按以下顺序执行：

```bash
mysql -u root -p < backend/sql/init.sql
mysql -u root -p ai_daily < backend/sql/V2__multi_tenant.sql
mysql -u root -p ai_daily < backend/sql/V3__content_growth.sql
mysql -u root -p ai_daily < backend/sql/V3__shop_analytics.sql
mysql -u root -p ai_daily < backend/sql/V4__shop_csv_import.sql
mysql -u root -p ai_daily < backend/sql/V4__subscription_topic_schedules.sql
mysql -u root -p ai_daily < backend/sql/V5__demo_account.sql
mysql -u root -p ai_daily < backend/sql/V6__push_delivery_hardening.sql
mysql -u root -p ai_daily < backend/sql/V7__market_data_history.sql
mysql -u root -p ai_daily < backend/sql/V8__report_ingest_idempotency.sql
mysql -u root -p ai_daily < backend/sql/V9__report_business_date_idempotency.sql
mysql -u root -p ai_daily < backend/sql/V10__topic_sections_and_user_reports.sql
mysql -u root -p ai_daily < backend/sql/V11__topic_windows_and_display_time.sql
mysql -u root -p ai_daily < backend/sql/V12__ops_heartbeat_and_generation_status.sql
mysql -u root -p ai_daily < backend/sql/V13__screener_prefetch.sql
mysql -u root -p ai_daily < backend/sql/V14__screener_scan_history.sql
mysql -u root -p ai_daily < backend/sql/V15__investment_warehouse.sql
mysql -u root -p ai_daily < backend/sql/V16__market_pulse_journal.sql
mysql -u root -p ai_daily < backend/sql/V17__etf_strategy_backtest.sql
```

> **升级提示**：
> - 在已有生产库执行 `V6` 及之后的变更前，请先做好全量备份并查阅对应脚本头部说明。
> - `V10`、`V11`、`V12` 为按主题定时分发与 poller 心跳状态表的前置条件。
> - `V15` 会新建 14 张 `md_*` 数仓表及索引，并为 `market_valuation_history` 增补可空列 `pb` / `dividend_yield`（可重复执行，不含 `DROP` / `TRUNCATE`）。
> - `V16` 新增消息面信号回测账本表；`V17` 新增 `quant_strategy` 与 `quant_backtest_run` 策略回测表（后端亦内置幂等启动自愈校验 `MarketPulseSchemaRepair` / `BacktestSchemaRepair`）。

---

## 3. 独立数仓账号（生产环境必须配置）

`warehouse` 容器直连 MySQL，生产环境必须使用**最小权限独立账号**：仅授予 14 张 `md_*` 表的 `SELECT, INSERT, UPDATE`（无 DDL、无 `DELETE`），以及 `market_valuation_history` 的只读权限（供 healthcheck 校验 V15 新增列）。

```sql
CREATE USER IF NOT EXISTS 'warehouse'@'%' IDENTIFIED BY '<strong-password>';
-- MySQL 的 GRANT 不支持表名通配符（md_% / md\_% 会报语法或表不存在错误），需逐表授权
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_instrument` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_price_daily` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_valuation_daily` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_financial_report` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_moneyflow_daily` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_index_profile` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_index_industry_weight` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_index_constituent` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_industry_board` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_industry_constituent` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_event` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_analysis_cache` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_sync_job` TO 'warehouse'@'%';
GRANT SELECT, INSERT, UPDATE ON `ai_daily`.`md_source_state` TO 'warehouse'@'%';
GRANT SELECT ON `ai_daily`.`market_valuation_history` TO 'warehouse'@'%';
-- 可选（推荐）：允许每日高市值个股财报滴灌按总市值降序选股；未授时自动降级读取 md_instrument
GRANT SELECT ON `ai_daily`.`screener_universe_stock` TO 'warehouse'@'%';
FLUSH PRIVILEGES;
```

在 `docker-compose.yml` 同级 `.env` 中配置：

```env
WAREHOUSE_DB_USER=warehouse
WAREHOUSE_DB_PASSWORD=<strong-password>
```

> 若未设置 `WAREHOUSE_DB_USER`，`warehouse` 容器将回退至应用账号并输出 `WARN`（仅建议本地开发使用）。容器内置 60 秒周期 healthcheck（`verify_warehouse_schema.py --manifest`），缺表/缺列或数据库不可达时退出码为 `2` 并标记 `unhealthy`。

---

## 4. 环境变量说明

### 核心必需变量（后端）

```bash
export DB_HOST=localhost
export DB_PORT=3306
export DB_NAME=ai_daily
export DB_USER=root
export DB_PASSWORD=your-database-password

export JWT_SECRET=replace-with-a-random-secret-at-least-32-bytes
export ADMIN_EMAIL=admin@example.com
export ADMIN_PASSWORD=replace-with-a-strong-password
export DEEPSEEK_API_KEY=your-deepseek-api-key
```

### 扩展与运维变量

| 变量 | 用途 | 默认值 / 说明 |
| :--- | :--- | :--- |
| `REPORT_INGEST_TOKEN` | 自动化任务向后端写入简报/行情/消息面归档的共享令牌 | 生产必配，恒定时间比对 |
| `PUSH_CHANNEL_ENCRYPTION_KEY` | Base64 编码的 32 字节 AES-GCM 渠道凭据加密密钥 | 生产强烈建议配置 |
| `MAIL_HOST` / `MAIL_PORT` | SMTP 服务器地址与端口 | 端口默认 `587` |
| `MAIL_USERNAME` / `MAIL_PASSWORD` | SMTP 发信认证凭据 | 可选 |
| `MAIL_FROM_NAME` | 邮件发件人显示名 | `BriefMind` |
| `DEMO_ENABLED` | 是否开放免注册公开只读 Demo | `false` |
| `DEMO_EMAIL` / `DEMO_DISPLAY_NAME` | Demo 账号标识 | `demo@example.com` |
| `DEMO_TOKEN_EXPIRATION_MINUTES` | Demo Token 过期分钟数 | `30` |
| `WAREHOUSE_TRUST_ENV` | 国内行情链路是否读取系统代理环境变量 | 固定 `"false"`（避免误走本地代理导致国内源失败） |
| `WAREHOUSE_ENABLED` | 代码查询 V2 后端总开关 | `true`（设为 `false` 立即降级回 503 引导至 v1） |
| `WAREHOUSE_ON_DEMAND_ENABLED` | 是否允许 V2 缺数据时实时按需外呼补库 | `true`（设为 `false` 仅读本地库） |
| `VITE_CODE_LOOKUP_V2` | 前端构建时是否启用代码查询 V2 | 默认启用；设为 `false` 切回 v1（`/code-lookup/legacy` 始终保留） |

> 严禁将真实数据库密码、JWT 密钥、API Key、Webhook 或入库令牌提交到 Git 仓库。

---

## 5. 本地开发启动

### 启动后端（默认 `http://localhost:8081`）

```bash
cd backend
mvn spring-boot:run
# 健康检查
curl -s http://localhost:8081/api/health
```

### 启动前端（默认 `http://localhost:5173`，`/api` 自动代理至 8081）

```bash
cd frontend
npm ci
npm run dev
```

### 运行 Python 自动化 / 数仓手工补库（可选）

```bash
python -m pip install -r automation/requirements.txt

# 查看数仓手工回填参数（指数、ETF 目录、A 股目录、长日线、成分股财报等）
python automation/scripts/warehouse_sync.py --help

# 校验数仓 schema 与数据源连通性
python automation/scripts/verify_warehouse_schema.py --manifest --json
python automation/scripts/verify_warehouse_sources.py --code 300274 --code 600519 --code 510300 --code 000300 --noproxy
```

---

## 6. 监控指标、冒烟验收与三步回滚演练

### 运行指标监控

管理员可查询 `GET /api/code-lookup/v2/metrics` 获取进程内近窗口聚合指标（不含用户与标的代码，重启清零）：

| 字段 | 含义 |
| :--- | :--- |
| `coreRequests` / `coreOk` | 首屏请求总数与成功数 |
| `cacheHitRate` | 成功首屏中「本轮零外呼」占比 |
| `p95Ms` / `avgMs` | 最近 256 次成功首屏耗时 |
| `syncPending` | 返回部分数据且已排入后台同步队列的次数 |
| `rateLimited` | 数据源限流次数（含本地降级但仍返回 200） |
| `failures` | 除限流外的服务端异常次数 |

### Docker 生产冒烟顺序

```bash
mysql -u root -p ai_daily < backend/sql/V15__investment_warehouse.sql
mysql -u root -p ai_daily < backend/sql/V16__market_pulse_journal.sql
mysql -u root -p ai_daily < backend/sql/V17__etf_strategy_backtest.sql
python automation/scripts/verify_warehouse_schema.py --manifest --json

docker compose up -d backend poller warehouse frontend
python automation/scripts/warehouse_sync.py --index --etf

curl -s -H "Authorization: Bearer <token>" 'http://127.0.0.1:8081/api/code-lookup/v2/core?code=510300'
curl -s -H "Authorization: Bearer <token>" 'http://127.0.0.1:8081/api/code-lookup/v2/metrics'
```

验收基准：数据源健康时，首次冷查询返回 `fromCache=false`，紧接着二次查询应返回 `fromCache=true` 且 `retryAfterMs=0`；`rateLimited` 不应持续递增。

### 三步独立回滚演练（互不影响）

1. **停用数仓 Worker**：`docker compose stop warehouse` —— 后台同步停止，v1、poller 与 v2 只读路径不受影响。
2. **关闭实时外呼**：后端设置 `WAREHOUSE_ON_DEMAND_ENABLED=false` —— v2 仅读本地库，不再发起外部抓取。
3. **切回旧版查询**：后端设置 `WAREHOUSE_ENABLED=false` 且前端以 `VITE_CODE_LOOKUP_V2=false` 重建（`/code-lookup/legacy` 始终可用）。

---

## 7. CI/CD 与生产部署架构

仓库提供完整的自动化测试与发布流水线（见 `.github/workflows/`）：

- **`market-data-tests.yml`**：PR 与 Push 时自动执行 Python 全量单元测试（565 项）、Java Maven 全量单元测试（1,196 项）及前端 TypeScript 类型检查 + Vite 生产构建。
- **`deploy-on-server.yml`（推荐主链路）**：运行在服务器自托管 Runner（label: `bot-brief`）上，通过 `scripts/checkout-via-proxy.sh` 拉取目标提交，**按改动目录精准判断仅构建前端或后端**，执行 `scripts/release-frontend.sh` / `scripts/release-backend.sh`，启动容器后自动探活首页与 `/api/health`，健康检查失败时自动回滚至上一版本镜像。
- **`deploy-frontend.yml` / `deploy-backend.yml`**：支持基于 GitHub Hosted Runner 构建镜像并通过 SSH/SCP + SHA256 校验推送至服务器。
- **`daily.yml` / `etf-daily.yml` / `daily-poll.yml`**：保留为手动补发入口；日常调度由生产服务器 `poller` 与 `warehouse` 容器自治完成。

### SSH 部署密钥配置（如使用 Hosted Runner 方式）

```bash
ssh-keygen -t ed25519 -C "bot-brief-deploy" -f bot_brief_deploy
# 追加公钥至部署机 ~/.ssh/authorized_keys（确保 ~/.ssh 700, authorized_keys 600）
# 核对服务器 ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub 后提取 known_hosts：
ssh-keyscan -H <SERVER_IP>
```

在仓库 `Settings → Secrets and variables → Actions` 配置 `SERVER_IP`、`SERVER_USER`、`SERVER_SSH_KEY`、`SERVER_HOST_KEY` 以及后端数据库/JWT/邮件/第三方密钥。部署机需预装 Docker Compose 与 `mysql:8.0` 镜像（供发布前 schema 校验），外层域名与 HTTPS 反向代理由宿主机网关承接（服务容器默认仅监听 `127.0.0.1:8080` 与 `127.0.0.1:8081`）。
