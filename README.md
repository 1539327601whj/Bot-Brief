<div align="center">
  <img src="frontend/public/favicon.png" alt="BriefMind Logo" width="84" />

# BriefMind

### 全栈 AI 投研、ETF 策略回测与每日简报中枢

**融合本地 14 表量化投研数仓、四层隔离 Python AST 策略回测沙箱、六维消息面共振看板与多渠道定时推送的工业级全栈工作台。**

[立即体验公开 Demo（免注册）](http://124.222.194.103/) · [界面画廊](#-界面画廊) · [核心能力](#-核心能力矩阵) · [系统架构](#-系统架构) · [工程深度](#-工程实现亮点) · [快速开始](#-快速开始)

<p>
  <a href="https://github.com/1539327601whj/Bot-Brief/actions/workflows/market-data-tests.yml">
    <img src="https://github.com/1539327601whj/Bot-Brief/actions/workflows/market-data-tests.yml/badge.svg" alt="CI Tests" />
  </a>
  <img src="https://img.shields.io/badge/Unit_Tests-1%2C761_Passing-22C55E?logo=checkmarx&logoColor=white" alt="1761 Tests Passing" />
  <img src="https://img.shields.io/badge/Codebase-120k%2B_LOC-6366F1" alt="120k+ LOC" />
  <img src="https://img.shields.io/badge/Java-17%20%7C%20Spring_Boot_3.2-6DB33F?logo=springboot&logoColor=white" alt="Java 17 & Spring Boot 3.2" />
  <img src="https://img.shields.io/badge/React-18%20%7C%20TypeScript_5-3178C6?logo=react&logoColor=white" alt="React 18 & TypeScript 5" />
  <img src="https://img.shields.io/badge/Python-3.11%20%7C%20AST_Sandbox-3776AB?logo=python&logoColor=white" alt="Python 3.11" />
  <img src="https://img.shields.io/badge/Docker-4_Containers-2496ED?logo=docker&logoColor=white" alt="Docker Compose" />
</p>

<img src="docs/assets/dashboard.png" alt="BriefMind 现代投研与简报工作台首页" width="100%" />

</div>

---

## 📊 工程规模一览

> **BriefMind** 是产品名，**Bot-Brief** 是代码仓库名。项目坚持「**确定性规则与统计诚实性优先，大模型用于高价值生成与证据化解读**」，避免把普通逻辑包装成黑盒 AI。

| 维度 | 真实工程指标 |
| :--- | :--- |
| **全栈代码规模** | **121,700+ 行**（Java 主/测代码 65k+ · React/TS 前端 35k+ · Python 数仓与沙箱 20k+） |
| **自动化测试门禁** | **1,761 项单元测试全绿**（Java Maven **1,196 项** + Python `unittest` **565 项** + `tsc` & Vite CI 门禁） |
| **本地投研数仓** | **14 张 `md_*` 规范表** · **5,578 只 A 股 + 1,717 只 ETF 目录** · 5 年前复权日线（1,500 根）· 24 期 F10 标准财报 |
| **策略回测沙箱** | **4 层安全隔离**（AST 白名单 · 受限 `builtins` · 子进程凭据清零 · 15s / POSIX `rlimit`）+ 严格防未来函数撮合 |
| **多源抗封禁架构** | **6 大免费金融/快讯源**（腾讯 · 新浪 7×24 · 搜狐 · 东财 · 中证 · 蛋卷）域名族冷却隔离、同源强制过滤、绝不盲重试 |
| **前端性能与体验** | 全路由 `React.lazy` + `manualChunks` 拆包（首屏 JS gzip **降约 9×**）· 100% 语义色 Token 暗浅双主题 · 390/768/1440px 零溢出 |

---

## 🖼️ 界面画廊

<table>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/assets/market-watch.png" alt="大盘与 ETF 六维消息面共振看板" />
      <p align="center"><b>市场观察 · 六维消息面共振看板</b><br/><sub>实时 6 大指数 · 全球隔夜风向 · L1/L2/L3 消息分级 · 估值四象限 · QDII 实时溢价熔断 · 盘中突发哨兵</sub></p>
    </td>
    <td width="50%" valign="top">
      <img src="docs/assets/code-lookup.png" alt="代码查询 V2 规则决策与条件收益" />
      <p align="center"><b>代码查询 V2 · 标的深度诊断仪表盘</b><br/><sub>位置/时机/行动/长短期四问 · 六维评分 · 历史条件收益统计 · 同赛道 4 标的 PK 与 60 日相关性矩阵</sub></p>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/assets/strategy-lab.png" alt="ETF 策略代码回测实验室" />
      <p align="center"><b>策略回测实验室 · Python 安全沙箱</b><br/><sub>4 套 ETF 实战模板 · 拖拽上传 `.py` · 防未来函数 `NEXT_OPEN` 撮合 · 三维净值/回撤与 B/S 买卖点复盘</sub></p>
    </td>
    <td width="50%" valign="top">
      <img src="docs/assets/stock-pick.png" alt="低估精选与零外呼本地阈值雷达" />
      <p align="center"><b>低估精选 · 防夕阳筛选与本地雷达</b><br/><sub>零外呼 47 只核心指数阈值观察 · 87 行业经营扩张/收缩截面 · 24 期财报体检 · 历史快照事后客观复盘</sub></p>
    </td>
  </tr>
</table>

<details>
<summary><b>点击展开更多界面：双引擎 AI 简报与投研助手（/chat）</b></summary>
<br/>
<p align="center">
  <img src="docs/assets/ai-chat.png" alt="AI 简报与投研助手" width="90%" />
</p>
</details>

---

## 🚀 核心能力矩阵

### 1. 策略回测实验室（`/strategy-lab`）
- **四层隔离 Python 沙箱**：服务端安全执行管理员自定义或上传的 `.py` 策略代码，零凭据泄漏风险，内置 4 套 ETF 实战模板（多 ETF 动量轮动、股金跨境再平衡、底仓+低位波段、双均线趋势止损）与一键复制给外部 AI 的完整 SDK 规范 Prompt。
- **真实交易仿真**：每日物理截断 `<= ctx.today` 杜绝未来函数；支持 `NEXT_OPEN`（次日开盘价，默认）/ `SAME_CLOSE` 撮合、100 份整手买入、`T+1`/`T+0` 切换、停牌与一字涨跌停拦截、双边佣金、滑点及免五配置。
- **三维复盘与对比**：8 宫格绩效卡（年化、夏普、索提诺、最大回撤、卡玛、胜率/盈亏比）、三维净值（策略 vs 池内等权长持 vs 基准 ETF）+ 水下回撤 ECharts 联动图、B/S 买卖点标记、分年度收益表与交割单 CSV 导出。

### 2. 代码查询 V2 · 投研决策仪表盘（`/code-lookup`）
- **先看结论再看证据**：基于本地数仓优先（重复查询零外呼），首屏给出「位置 / 时机 / 行动 / 长期 vs 短期」确定性规则决策、3/5 年年化与回撤修复、**历史条件收益分布**（同分位样本后 1 年/3 年中位数与上涨占比，样本不足明确留空不补 0）。
- **ETF 专项深度透视**：接入腾讯实时 **IOPV 与场内折溢价率**、中证 + 天天基金前十大持仓与行业分布、成分股同报告期营收/净利增长确认、7×24 实时消息面共振条（`LivePulseStrip`）与美股 ETF/黄金宏观利率对照。
- **横向 PK 与组合管理**：内置跨模块状态中心，支持 2～4 只同赛道标的并排 PK + 近 60 交易日日收益相关性矩阵；支持分资产大类设置底仓成数、手工成交记账、实时市值与超配提醒及 JSON 备份导入导出。

### 3. 市场观察 · 大盘与 ETF 消息面六维共振看板（`/market-watch`）
- **全局盘面脉搏**：6 张红涨绿跌核心指数卡（含北证 50 `BJ899050`）、全球隔夜风向条（纳指/标普/恒指/恒科/富时 A50/纽约黄金/离岸人民币）、较上一交易日同口径放缩量与大小盘强弱对比。
- **六维实战研判**：新浪 7×24 快讯 **L1（法定真金白银）/ L2（部委规划）/ L3（常规观点）** 硬核分级 + 3-gram Jaccard 去重 + 消息面 × 本地估值分位四象限共振 + 量价成色校验 + **QDII 溢价三级风控灯**（`<2.5%` / `2.5%~5%` / `>=5%`）。
- **盘中突发哨兵 & T+N 回测账本**：工作日盘中巡检 L1 重磅与核心 ETF `±2.5%` 异动共振并 CAS 幂等推送；盘后自动归档信号并回填 **T+1 / T+3 / T+5 真实涨跌幅**，用客观数据验证信号质量。

### 4. ETF & 个股低估与前景精选（`/stock-pick`）
- **长期防夕阳过滤**：ETF 按「估值低位 35% + 长期趋势防夕阳 25% + 成分股盈利成长 25% + 规模流动性 15%」四维打分；个股零新增外呼复用本地 24 期 F10 标准财报计算营收/净利 3 年 CAGR、经营现金流/净利、商誉占比、流动比率与 PEG，硬拦截长期走熊与盈利双收缩标的。
- **零 `clist` 本地洞察与历史复盘**：无需发起外部扫描即可查看 **47 只核心指数跨阈值雷达** 与 **87 个全市场行业扩张/收缩截面**；支持对历史筛选快照按记录日至今对比沪深 300ETF（`510300`）进行事后客观收益复盘。

### 5. AI 科技简报、产业链锚点与双引擎知识问答（`/` · `/reports` · `/chat`）
- **结构化简报工作流**：RSS 聚合评分去重 → DeepSeek 生成早晚报 → 归档入库与同版次翻页阅读；阅读科技简报时自动匹配半导体、算力通信、恒生科技、机器人等**产业链代表 ETF 锚点**一键直达代码查询。
- **双引擎 AI 投研助手**：提问时零外呼联合检索「近期科技/市场简报」与「本地数仓估值分位/3~5 年 CAGR/财报客观事实」，答案附带可点击核验的 `/code-lookup?code=...` 来源卡片。

### 6. 多租户订阅推送、内容增长与店铺分析（`/subscription` · `/channels` · `/content-growth` · `/shop-analytics`）
- **个性化触达**：按主题、星期与任意时刻订阅，支持 **邮箱 / 企业微信 / 钉钉（加签）/ 飞书** 多渠道分发；凭据 **AES-GCM 加密存储**，推送队列采用 **CAS 原子认领与幂等控制**。
- **运营与经营工作台**：支持多平台内容作品管理与 DeepSeek 爆款/选题/改稿分析；支持店铺 CSV 模板、预览校验、文件哈希确认导入与销售/商品/库存经营日报。

> **免责声明**：本系统所有行情、估值、筛选、消息面研判与策略回测功能仅用于公开数据整理与量化工程研究，不构成任何投资建议、证券推荐或收益承诺。

---

## 🏗️ 系统架构

```mermaid
flowchart TB
    subgraph SOURCES["外部免费数据源（按域名族独立限速与熔断）"]
        RSS["科技 RSS 源<br/>机器之心 / 量子位 / HN / MIT TR"]
        MKT["多源行情与快讯<br/>腾讯双入口 / 新浪 7×24 / 搜狐指数 / 东财数据中心"]
        VAL["估值与持仓财报<br/>中证指数 / 蛋卷估值 / 天天基金持仓 / F10 标准财报"]
    end

    subgraph AUTO["Python 自动化双容器（职责与凭据严格分离）"]
        POLLER["bot-brief-poller<br/>整分对齐订阅轮询 / 早晚报 / 消息面归档<br/>（零数据库凭据）"]
        WH["bot-brief-warehouse<br/>14 表投研数仓盘后同步 / 按需补库<br/>（独立最小权限 DB 账号）"]
    end

    subgraph DB["MySQL 8.0"]
        BIZ[("多租户业务库<br/>简报 / 加密渠道 / 幂等日志 / 策略回测 / T+N 账本")]
        MD[("md_* 投研数仓（14 表）<br/>5578 A股 + 1717 ETF / 5年日线 / 24期财报 / 持仓")]
    end

    subgraph API["Spring Boot 3.2 核心后端（Java 17）"]
        SEC["JWT / Demo 隔离 / X-Ingest-Token 恒定时间鉴权"]
        RULE["确定性投研规则引擎<br/>代码查询 V2 / 防夕阳精选 / 零 clist 行业截面 / 六维共振"]
        BOX["四层隔离 Python AST 策略回测沙箱"]
        AI["DeepSeek 双引擎检索与证据约束解读"]
        PUSH["CAS 幂等调度 & 盘中突发哨兵"]
    end

    subgraph EDGE["客户端与触达"]
        WEB["React 18 + TS 5 + ECharts 5<br/>全路由懒加载 / 暗浅语义 Token / 响应式抽屉"]
        CH["SMTP 邮箱 / 企业微信 / 钉钉 / 飞书"]
    end

    RSS --> POLLER
    MKT --> POLLER & WH
    VAL --> WH
    POLLER -->|X-Ingest-Token| SEC
    WH -->|仅 md_* 读写| MD
    SEC --> RULE & BOX & AI
    RULE & BOX & AI --> MD & BIZ
    PUSH --> BIZ
    PUSH --> CH
    WEB <-->|REST / JWT| SEC
```

> 深入阅读各模块数据流、14 表数仓结构与四层沙箱细节，请查看 **[系统架构与工程深度设计](docs/ARCHITECTURE.md)**。

---

## 🛠️ 工程实现亮点

1. **四层隔离 Python 策略执行沙箱**：自定义回测代码在执行前经过 `sandbox_ast.py` 静态 AST 白名单审计（阻断非白名单 `import`、双下划线反射、文件/网络原语）、受限 `__builtins__`、Java `ProcessBuilder` 清空全部宿主敏感环境变量，以及 15 秒墙钟超时与 POSIX `rlimit` 限制。
2. **多数据源抗封禁与零雪崩降级**：事前发车限速共享，事后按域名族拆分冷却桶（`eastmoney` / `eastmoney-kline` / `eastmoney-datacenter` / `sina-7x24` / `sohu-index`）；触发 429 绝不盲重试，东财受限时自动平滑降级至腾讯前复权翻页日线，读侧强制同源过滤防口径污染。
3. **严格防前视与统计诚实性**：财报按公告发布日过滤、策略每日物理截断 `<= ctx.today`、条件收益与 3/5 年年化均设样本覆盖门槛（缺项写明原因不补 `0`）、DeepSeek 解读受证据包约束并对违规目标价/承诺词执行硬拦截。
4. **最小权限与纵深安全**：`warehouse` 容器独占仅授 `md_*` 的 MySQL 账号（无 DDL/DELETE），`poller` 零 DB 凭据；推送凭据 AES-GCM 加密落库；邀请码核销与定时推送认领均实现原子防并发；Demo 账号与真实数据彻底隔离。
5. **现代前端工程化与性能**：全路由 `React.lazy` + `Suspense` 骨架屏 + Vite `manualChunks` 拆包，首屏入口 JS gzip 从 735 kB 降至 ~65 kB；100% 语义色 Token 无硬编码颜色；桌面折叠侧栏与 390/768px 移动端抽屉均通过无头真机零横向溢出回归。
6. **全链路自动化测试与零卡顿 CI/CD**：GitHub Actions 强制校验 **1,196 项 Java 单测 + 565 项 Python 单测 + 前端类型与构建**；服务器自托管 Runner 按变更目录精准差量发布，容器启动后自动探活首页与 `/api/health`，异常自动回滚上一版本镜像。

---

## 🧰 技术栈

| 层次 | 核心技术选型 |
| :--- | :--- |
| **前端** | React 18 · TypeScript 5 · Vite 4.5 · Ant Design 5 · ECharts 5 · React Router 6 · Axios · React Markdown |
| **后端** | Java 17 · Spring Boot 3.2 · Spring Security · MyBatis-Plus 3.5 · MySQL 8 · JJWT 0.12 · Apache HttpClient 5 |
| **自动化与数仓** | Python 3.11 · NumPy · feedparser · requests · OpenAI-compatible SDK（DeepSeek） |
| **工程与部署** | Docker Compose（4 容器编排） · Nginx · GitHub Actions（CI 门禁 + Self-hosted Runner 差量发布与回滚） |

---

## ⚡ 快速开始

### 1. 克隆仓库并准备数据库

```bash
git clone https://github.com/1539327601whj/Bot-Brief.git
cd Bot-Brief
```

执行 `backend/sql/init.sql` 及 `V2`～`V17` 版本化迁移脚本（完整按序执行命令、独立 `warehouse` 最小权限授权 SQL 及全量环境变量说明见 **[部署与运维手册](docs/DEPLOYMENT.md)**）。

### 2. 配置核心环境变量并启动前后端

```bash
# 核心环境变量（本地开发）
export DB_HOST=localhost DB_PORT=3306 DB_NAME=ai_daily DB_USER=root DB_PASSWORD=<password>
export JWT_SECRET=<at-least-32-bytes-random-secret>
export ADMIN_EMAIL=admin@example.com ADMIN_PASSWORD=<strong-password>
export DEEPSEEK_API_KEY=<your-key> # 可选；未配置时仅降级 AI 解读，规则与行情不受影响

# 启动后端（默认 http://localhost:8081，健康检查 /api/health）
cd backend && mvn spring-boot:run

# 新开终端启动前端（默认 http://localhost:5173，/api 自动代理至 8081）
cd frontend && npm ci && npm run dev
```

### 3. Docker Compose 一键编排（生产 4 容器）

```bash
docker compose up -d backend poller warehouse frontend
```

---

## ✅ 自动化测试与验证

```bash
# 1. Java 后端单元测试（1,196 项）
mvn -f backend/pom.xml test

# 2. Python 数仓、行情链路与回测沙箱测试（565 项）
python -m unittest discover -s automation/tests -p "test_*.py" -v

# 3. 前端类型检查与生产构建
npm --prefix frontend run test && npm --prefix frontend run build

# 4. 界面响应式与核心页面无头真机回归（需本机 Edge，零后端依赖）
node automation/scripts/verify_code_lookup_v2.mjs --case stock
node automation/scripts/verify_report_pager.mjs
```

---

## 📂 项目结构与文档导航

```text
Bot-Brief/
├── frontend/               React 18 + TS 5 工作台、ECharts 图表与 Nginx 镜像
├── backend/                Spring Boot 3.2 REST API（23 组 Controller）、规则引擎、Python 回测沙箱与 SQL 迁移
├── automation/             Python 投研数仓 Worker（14 表同步）、RSS/消息面轮询、探针与 565 项单测
├── scripts/                自托管 Runner 精准差量发布与回滚脚本
├── docs/                   架构设计、部署运维手册、决策记录（ADR）与界面画廊资源
├── .github/                CI 测试门禁、自动发布工作流与 Issue/PR 模板
├── docker-compose.yml      backend / poller / warehouse / frontend 四容器编排
└── SECURITY.md             安全基线、沙箱隔离边界与漏洞报告流程
```

| 文档 | 内容说明 |
| :--- | :--- |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 系统全景架构、四层隔离回测沙箱、14 表数仓与抗封禁设计深度说明 |
| [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) | 完整 `V1`～`V17` 数据库迁移、数仓最小权限授权 SQL、监控冒烟、三步回滚与 CI/CD 部署指南 |
| [docs/PROJECT_STATE.md](docs/PROJECT_STATE.md) | 项目实时演进日志、验证记录与迭代状态 |
| [docs/DECISIONS.md](docs/DECISIONS.md) | 架构决策记录（ADR） |
| [SECURITY.md](SECURITY.md) | 安全架构基线、凭据保护与漏洞披露流程 |

---

## 🗺️ 后续演进路线

- **策略回测二期**：每日收盘模拟盘（Paper Trading）自动记账、企微/钉钉/飞书调仓信号推送（数据库字段已预留）及本地实盘桥接。
- **全市场搜索补齐**：`md_instrument` 拼音/首字母索引与分页筛选，拓展港股、场外基金与更多海外标的。
- **工程持续加固**：生产默认弱凭据强制启动拦截、跨进程限流键统一、LLM Token 观测与前端 Vitest 单元测试接入。

## 🔒 安全与版权声明

- 生产环境必须覆盖默认 `JWT_SECRET`、`ADMIN_PASSWORD` 并配置独立数仓与入库凭据，详见 [SECURITY.md](SECURITY.md)。
- 本仓库当前未附带开源许可证；未经作者明确授权，不应将代码视为已获得开源商用或二次分发许可。
