# 系统架构与工程深度设计

本文档详细介绍 **BriefMind（Bot-Brief）** 的整体拓扑、核心引擎设计及工程取舍。

## 1. 全景系统架构

```mermaid
flowchart TB
    subgraph SOURCES["外部免费数据源（按域名族独立限速与熔断）"]
        RSS["科技 RSS 源<br/>机器之心 / 量子位 / HN / MIT TR / TechCrunch"]
        QUOTE["实时与历史行情<br/>腾讯双入口 / 新浪 7×24 / 搜狐指数 / 东财数据中心"]
        FUND["估值与持仓财报<br/>中证指数 / 蛋卷估值 / 天天基金持仓 / F10 标准多期财报"]
    end

    subgraph AUTOMATION["Python 自动化双容器（零相互干扰）"]
        POLLER["bot-brief-poller<br/>整分对齐订阅轮询 / AI 早晚报 / ETF 消息面归档"]
        WAREHOUSE["bot-brief-warehouse<br/>14 表投研数仓盘后同步 / 按需补库 Worker / 独立最小权限 DB 账号"]
    end

    subgraph STORAGE["MySQL 8.0 持久化层"]
        BIZDB[("业务与多租户表<br/>用户 / 订阅 / 加密渠道 / 简报 / 推送幂等 / 策略与回测记录 / 消息回测账本")]
        MDDB[("md_* 投研数仓（14 张表）<br/>5578 A 股 + 1717 ETF 目录 / 5 年前复权日线 / 同源估值 / 24 期财报 / 资金流 / 持仓")]
    end

    subgraph BACKEND["Spring Boot 3.2 核心服务（Java 17）"]
        AUTH["安全网关<br/>Spring Security + JWT + Demo 沙盒隔离 + X-Ingest-Token 恒定时间比对"]
        RESEARCH["确定性投研规则引擎<br/>代码查询 V2 决策与六维评分 / 低估与前景筛选 / 零 clist 行业截面 / 六维消息共振"]
        SANDBOX["四层隔离 Python 策略沙箱<br/>AST 白名单 + 受限 builtins + 环境变量清零 + 15s/rlimit 硬约束"]
        AICORE["双引擎 AI 协同（DeepSeek）<br/>简报 + 数仓客观事实检索 / 证据包约束解读 / 违规承诺词硬拦截"]
        DISPATCH["订阅调度 & 突发哨兵<br/>CAS 原子认领 + 跨渠道幂等分发 + AES-GCM 凭据解密"]
    end

    subgraph CLIENTS["客户端与触达渠道"]
        WEB["React 18 + TypeScript 5 + ECharts 5<br/>全路由 React.lazy 懒加载 / 暗浅语义 Token / 桌面折叠 + 移动端抽屉"]
        PUSH["多渠道外推<br/>SMTP 邮箱 / 企业微信 / 钉钉加签 / 飞书"]
    end

    RSS --> POLLER
    QUOTE --> POLLER
    QUOTE --> WAREHOUSE
    FUND --> WAREHOUSE

    POLLER -->|X-Ingest-Token| AUTH
    WAREHOUSE -->|SELECT/INSERT/UPDATE md_*| MDDB

    AUTH --> RESEARCH
    AUTH --> SANDBOX
    AUTH --> AICORE
    RESEARCH --> MDDB
    RESEARCH --> BIZDB
    SANDBOX --> MDDB
    SANDBOX --> BIZDB
    AICORE --> MDDB
    AICORE --> BIZDB
    DISPATCH --> BIZDB

    WEB <-->|REST / JWT| AUTH
    DISPATCH --> PUSH
```

---

## 2. 四层隔离 Python ETF 策略回测沙箱

策略回测实验室（`/strategy-lab`）允许管理员编写、上传或由 AI 辅助生成 Python 策略代码并在服务端执行。为彻底隔离代码执行风险并保证回测真实性，引擎实现了四层安全防护与严格交易仿真：

| 防护 / 仿真层 | 核心机制 |
| :--- | :--- |
| **第一层：静态 AST 审计** | `sandbox_ast.py` 在执行前解析抽象语法树，实行**白名单制**：禁止 `import` 非白名单模块、禁止访问 `__subclasses__` / `__globals__` / `eval` / `exec` / `open` 等双下划线与危险属性，并安全提取 `STRATEGY_META` 字面量。 |
| **第二层：受限运行时** | 注入精简 `__builtins__` 字典，仅开放纯计算原语与内置技术指标库（`indicators.py`）；用户代码无法触及文件系统、网络栈或反射机制。 |
| **第三层：进程凭据清零** | Java `ProcessBuilder` 启动独立子进程时清空宿主环境变量（零 `DB_PASSWORD`、`JWT_SECRET`、`DEEPSEEK_API_KEY` 等任何密钥透出）。 |
| **第四层：资源硬上限** | 15 秒墙钟超时强杀 + POSIX `rlimit` 内存/CPU 约束，防止死循环与内存炸弹拖垮主服务。 |
| **防未来函数与真实撮合** | 每日回调前物理截断行情与估值视图至 `<= ctx.today`；默认次日开盘价（`NEXT_OPEN`）撮合，支持 `SAME_CLOSE`、100 份整手买入、`T+1`/`T+0` 切换、停牌与一字涨跌停拦截、双边佣金、滑点与免五开关。 |

---

## 3. 本地投研数仓与多数据源抗封禁设计

免费公开金融接口普遍存在单 IP 限流、口径不一和字段缺失问题。系统通过「**盘后预置数仓 + 按需预算内补库 + 域名族隔离熔断**」彻底解决了重复外呼和级联雪崩：

1. **14 张规范化 `md_*` 数仓表**：覆盖标的目录（5,578 只 A 股 + 1,717 只沪深挂牌 ETF）、5 年前复权日线（1,500 根长窗口）、同源估值历史、28 期抓 / 24 期读 F10 标准多期财报（利润表/资产负债表/现金流量表）、主力资金流、指数画像与行业权重、前十大持仓（中证 + 天天基金补齐非中证 ETF）、公告事件与分析缓存。
2. **域名族冷却隔离**：事前共享发车限速桶，事后按域名族拆分独立冷却键（如 `eastmoney` 报价 / `eastmoney-kline` 日线 / `eastmoney-datacenter` 财报估值 / `sina-7x24` / `sohu-index`），单一接口触发 429 绝不自动盲重试，也不误伤其余健康数据源。
3. **多源兜底与同源强制过滤**：个股与指数日线支持东财 + 腾讯前复权翻页双入口兜底，读侧严格按最新一根 `source` 执行同源过滤，禁止将不同复权/估值口径混算分位；完全摒弃高封禁风险的东财 `clist` 全市场扫描，行业经营截面 100% 基于本地快照零外呼计算。
4. **统计诚实性与防前视**：
   - 多期财报严格按公告发布日过滤（`financialsAvailableAsOf`），杜绝财务前视偏差；
   - 3/5 年年化、回撤修复与历史条件收益均设样本覆盖门槛，不足即明确标注缺失原因，绝不补 `0`；
   - AI 解读层内置证据包约束（`EvidencePackBuilder`）与硬规则拦截，过滤违规目标价与收益承诺话术。

---

## 4. 大盘与 ETF 消息面六维共振引擎

`/market-watch`（市场观察）将盘面数据、7×24 财经快讯与本地数仓估值融为一体：

- **消息硬核分级（L1 / L2 / L3）**：按真金白银/法定决策（L1）、部委规划与官方统计（L2）、常规观点快讯（L3）赋权，并结合 3-gram Jaccard 跨源去重。
- **消息面 × 估值四象限共振**：零外呼接入本地同源估值分位与 1 年价格分位，输出「底部共振 / 左侧磨底 / 高位利好防兑现 / 高位防守 / 中位观察」清晰定位。
- **量价成色校验与 QDII 溢价熔断灯**：结合实时量比与日内振幅留存度识别「放量收强」或「冲高回落」；解析腾讯实时 IOPV 折溢价率，实现 `< 2.5%` / `2.5%~5%` / `>= 5%` 三级红黄绿灯前置风控。
- **盘中突发哨兵与事后 T+N 账本**：`MarketPulseAlertSentinel` 巡检 L1 重磅与核心 ETF `±2.5%` 异动共振并 CAS 幂等推送；盘后自动归档信号并回填 T+1 / T+3 / T+5 真实涨跌幅，实现观点可量化复盘。

---

## 5. 多容器职责边界与最小权限隔离

| 容器 | 镜像来源 | 数据库权限 | 职责边界 |
| :--- | :--- | :--- | :--- |
| `frontend` | `frontend/Dockerfile`（Node 构建 + Nginx） | 无 | 静态资源分发、gzip、安全响应头与 `/api` 反向代理 |
| `backend` | `backend/Dockerfile`（Temurin JRE 17 + 轻量 Python 3/NumPy） | 应用账号 | REST API、规则引擎、JWT/Demo 鉴权、策略回测沙箱、订阅推送调度 |
| `poller` | `automation/Dockerfile` | **无数据库凭据** | 整分对齐轮询待生成订阅、采集 RSS/快讯、经 `X-Ingest-Token` 回写后端 |
| `warehouse` | `automation/Dockerfile`（覆写启动命令） | **独立 `warehouse` 账号**（仅 `md_*` 的 `SELECT/INSERT/UPDATE`，无 DDL/DELETE） | 盘后批量同步、按需任务消费与 60 秒 schema 健康自检 |

---

## 6. 前端性能与交互架构

- **路由级代码分割**：全量业务页采用 `React.lazy` + `Suspense` 骨架屏，配合 Vite `manualChunks` 拆分框架与图表库，入口首屏 JS gzip 体积从 **735 kB 优化至 ~65 kB**（降幅约 9 倍）。
- **100% 语义色 Token 体系**：严禁在组件内硬编码色值，全站统一复用 `frontend/src/index.css` 语义变量，支持暗/浅双主题无闪烁切换（首屏 `<head>` 同步初始化 `data-theme`）。
- **跨端响应与跨模块联动**：桌面端（`>1024px`）支持 248px / 74px 折叠侧栏并持久化，平板（768px）与手机（390px）自动切换为带 Esc 焦点回归与滚动锁的汉堡抽屉；通过 `investmentStore.ts` 打通自选观察池、同赛道 PK 篮子（最多 4 只）与组合基准持仓。
