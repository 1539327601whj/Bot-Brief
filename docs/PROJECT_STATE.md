# 项目状态

> 最后更新：2026-12-02

## 当前阶段

「先 ETF 后个股」低估且具发展潜力标的筛选升级的阶段 1（ETF 策略精选）与阶段 2（个股前景质量核对与长期防夕阳）均已完成并通过验证；下一步可按需推进 P4 行业长期动能（夕阳产业合规数据源）或 DeepSeek 候选池二次对比简报。

## 已完成

- 2026-12-02：完成个股低估与前景精选升级（ADR-016 / `stock_screening_rules.md` §4.1）：
  - 纯函数评估引擎：新增 `StockProspectRules` 与单测 `StockProspectRulesTest`（6 项），零新增外呼复用前复权长日线（3/5 年年化、3 年回撤修复）+ 本地仓库多期财报 `md_financial_report`（严格防前视）+ 同源估值历史 `md_valuation_daily`（`eastmoney-valueanalysis` + `ValuationMath`，严禁与行情 `f115` 混用），计算营收/净利 3 年年报 CAGR、经营现金流/净利、商誉占净资产、应收占营收、流动比率、PEG（显式标注 3 年复合或单期同比口径）、长期趋势与夕阳风险判定（`sunsetRisk`）及四维绝对前景评估分（估值性价比 30% + 成长持续性 30% + 盈利与现金流 25% + 长期趋势韧性 15%，按覆盖率向 50 收敛）；全量文案零禁止词。
  - 后端仓库批读与防夕阳过滤：`WarehouseRepository` 新增 `valuationSeriesBatch` 与 `financialsAvailableAsOfBatch`；`EtfResearch` 新增容错批读 `warehouseStockBars` 与 `warehouseStockData`；`StockScreenerService` 对短名单个股优先复用本地仓库新鲜长日线（节省东财日线外呼）并批量加载本地财报与 PE 历史；`ScreenerParams` 新增 `excludeLongTermWeak`（API 未传默认 `false` 兼容旧契约，前端默认开启），开启后在剔除夕阳股再算池内分位并在口径摘要公开排除数；`ScreeningRules.Selected` 末尾新增可空 `prospect` 字段并验证旧快照无损回放。
  - Python 仓库低频补库：`automation/warehouse/sync/financials.py` 新增 `sync_top_stock_fundamentals`（按最新全市场快照市值优先补齐高关注个股多期财报与同源 PE 历史，遇 429 立即中止不重试）；`warehouse_sync.py` 新增 `--stock-fundamentals` 与 `--fundamentals-limit` 参数并补单测。
  - 前端 `/stock-pick` 个股区升级：主面板新增「排除长期走弱 / 夕阳标的」开关（默认开启）与回显/回放兼容；稳健低估与低估成长区新增「按前景评估分 / 按池内综合分」排序切换；个股卡新增前景结论与长期趋势徽章、PEG、本地同源 PE 历史分位与多期财报质量核对区（缺项明确写「仓库待同步」，不补 0）、四维前景条及直达 `/code-lookup?code=...` 六维深度诊断链接。
  - 验证：后端核心筛选/仓库单测 `mvn test` 160/160 全绿（含 `StockProspectRulesTest`、`ScreeningRulesTest`、`StockScreenerServiceTest`、`ScreenerHistoryServiceTest`、`ScreenerBeansContextTest` 等）；Python `unittest discover` 551/551 全绿；`verify_index_pool.py --local-only` 通过；前端 `npm run test` 与 `npm run build` 通过；新增代码禁止词扫描 0 命中。

- 2026-12-02：全栈代码审查与安全 / 缺陷 / 性能集中修复：
  - **后端安全与核心 Bug**：修复 `InvestmentScoreModel` 中 `cfo_to_profit` 误乘 100 倍、`StockScreenerService` 将限流标的数误传为冷却分钟数及冷却期外呼/失败日线缓存至午夜、`DingTalkChannelSender` 加签双重 URL 编码（补单测 `DingTalkChannelSenderTest`）、`WarehouseRepository.findAnalysisCache` 在 UTC 容器下因 `Timestamp.valueOf` 导致 V2 解读库缓存 100% 穿透（同步补齐 `backend/Dockerfile` 的 `TZ=Asia/Shanghai` 与内存占比参数）、`UserServiceImpl`/`InviteCodeServiceImpl` 邀请码核销 TOCTOU 竞态、`ChatServiceImpl` 普通账号越权读取公开简报、`PushLogServiceImpl` 定时重试认领 CAS 原子化、`IngestTokens` 恒定时间比对、`SecurityConfig` 真正生效 `allowed-origins`（移除重复 `*` CORS）、`JwtAuthFilter` 在 `demo.enabled=false` 时即时拒绝旧 Demo Token、`HealthCheckService` 检测默认 `JWT_SECRET`、`ApiExceptionHandler` 拆分 4xx 客户端错误与脱敏、CodeLookup V2 多处缺陷（`DecisionEngine` 漏处理 `WAIT`/黄金 ETF 文案覆写/亏损股 PE 回溯、`VerdictEngine` 覆盖率少乘 100、`ScoreAnchors` 退化锚点、`InstrumentFactsService` 资金流日期倒取与 `RULES_VERSION` 对齐、`CodeLookupV2Service` 空指针、`OnDemandSyncService` 停牌名称覆写与 JSON 转义、`BriefV2Service` 超时配置键对齐）、`ContentGrowthDTO` 兼容空格/T 日期格式（`FlexibleLocalDateTimeDeserializer`）及 URL 协议校验、`ShopAnalyticsServiceImpl` `toMap` 合并函数、`ReportQueryService` 同时间槽去重、`PushDispatchConfig` 优雅停机、`SubscriptionControllerTest` 12 月/12 日断言时间炸弹；新增 `backend/src/test/resources/logback-test.xml` 隔离测试日志。
  - **前端安全、Bug 与首屏性能**：新增 `safeHttpUrl` 修复 3 处 `javascript:` XSS、新增 `safeStorage` 与 `ErrorBoundary` 防止坏 JSON/隐私模式整站白屏、修复 `ContentGrowth` `publishTime` 空格格式 400 与缺 `catch`/中文 locale、`ShopAnalytics` 无店铺或失败永久 loading、`Charts.tsx` `movingAverage` 含 `null` 滑窗失真与 `useMemo`/折线模式参考线、`CodeLookupPage` 联想搜索永久卡「正在搜索」、`useCodeLookup` 静默刷新卡 loading 与陈旧缓存、`Subscription` 自定义兴趣误计 12 个预设主题上限、`dayjs.ts` 带时区 ISO 误用 `keepLocalTime`、`BuyZoneCard` 深市 159xxx ETF 3 位小数、`MarketMarkdown` `node` 属性泄露 DOM、`Notifications`/`Dashboard` 推送成功计数、`ReportDetail`/`History`/`StockPick` 竞态、`Login` 深链回跳、`Admin` 业务码检查、`ViewScrollRestoration`/`PushChannels`/`UserMenu`/IME 组合输入问题；修复多处暗/浅色主题按钮对比度 token；全路由改为 `React.lazy` + `Suspense` + `manualChunks` 拆包（入口 JS 从 2.24 MB / gzip 735 kB 降至 65 kB + vendor-react 167 kB，首屏 gzip 降约 9 倍），修复 `/vite.svg` 404，抽取独立 `frontend/nginx.conf`（gzip、10MB 上传、缓存与安全头）并修复 `frontend/.dockerignore` 错误规则。
  - **自动化、SQL 与部署**：移除 `backend/sql/init.sql` 致命语法错残段；修复 `warehouse/db.py`、`rate_limit.py`、`jobs.py` 中 `connection()` 在 `try` 外导致 DB 断线熔断失效；修复 `rate_limit.py` 资讯 429 误锁 `eastmoney:interactive`；修复 `eastmoney.py` 估值历史/财报 `filter` 被 URL 编码与引号问题；修复 `warehouse/sync/stock.py`/`events.py`/`index_profile.py` 吞掉 `SourceCooling` 与 `as_of` 空值；为 `warehouse_worker.py` 增加超时 `RUNNING` 任务回收、DB 瞬断恢复与调度去重；修复 `etf_report.py` 东财禁止自动重试、`trust_env=False`、线程隔离 Session、仅企微 Webhook 模式死锁与三处脚本日志脱敏 Webhook `key`；`daily_report.py` 为 OpenAI 加超时与连接关闭；`docker-compose.yml` 补全 `warehouse` `DB_USER`/`DB_PASSWORD` 回退透传；修复 `release-frontend.sh` 与 `deploy-frontend.yml` 镜像叠层及 `/api/` 代理丢失、补全 `deploy-backend.yml` 遗漏打包文件、在 `market-data-tests.yml` 增加前端构建门禁，补全 `.gitignore`。
  - **验证**：后端 `mvn test` 全绿（1154/1154）；Python `unittest discover` 全绿（549/549）；前端 `npm run test` 与 `npm run build` 通过。
  - **待按决策推进（未擅自改策略/迁移顺序）**：生产默认 `JWT_SECRET`/`ADMIN_PASSWORD` 强制启动失败策略、暂停 `DAILY_INDUSTRY` 东财 `clist` 与替代源探针、跨进程东财限流 key 彻底统一、Demo 账号调用 `/brief` 计费接口边界收紧、`init.sql` 与 `V2..V15` 完整对齐及 `md_instrument(instrument_code)` 补索引迁移、`checkout-via-proxy.sh` 供应链校验强化、前端引入 `remark-gfm` 与 Vitest 单测框架。

- 2026-12-02：完成 ETF 低估与前景精选升级（ADR-015 / `stock_screening_rules.md` §5.12）：
  - 规则引擎：新增纯函数 `EtfScreeningRules` 与单测 `EtfScreeningRulesTest`（10 项），将池内指数映射为五类策略角色（科技与创业板·波段、核心宽基·攒底仓、红利与价值·长持、海外优质·纳指标普、传统与周期行业），按「估值低位 35% + 长期趋势防夕阳 25% + 成分股盈利成长 25% + 规模流动性 15%」四维绝对锚点打分，产出五态阶段（`LOW_PICK` / `WATCH_MID` / `HIGH_TRIM` / `CAUTION_SUNSET` / `INSUFFICIENT`），硬拦截长期走熊/夕阳行业与三年盈利双收缩；海外指数不适用 A 股财报时由其余可用维度归一并强制提示 QDII 场内溢价与场外联接定投，全量文案零禁止词。
  - 指数池扩容与长日线打通：`index-pool.json` 新增 5 只经中证/蛋卷/腾讯/新浪实测校验的核心指数（恒生科技 `513180`、科创创业50 `159781`、科创100 `588220`、红利低波 `512890`、半导体 `512480`，池子 42 → 47）；`index_pool_sync.py` 预取窗口 `260 → 800` 根（零额外外呼）；`StockScreenerService` 本地读库窗口 `500 → 2000` 天并支持按 `EtfPriceSeriesSelector.preferCandidate` 复用 `md_price_daily` 更长同源序列，透出 `threeYearCagr` / `fiveYearCagr` / `maxDrawdownThreeYear` / `threeYearDrawdownRecovered` 与 `assessment` 到 `ScreenerResultDTO.IndexFundItem`；`warehouse_sync.py` 新增 `--etf-earnings` / `--etf-prices` 手工回填入口，`warehouse_worker.py` 每日成分股财报上限改为 `WAREHOUSE_ETF_EARNINGS_LIMIT` 可配（默认 15）。
  - 前端升级：`/stock-pick` 新增「ETF 策略精选观察」工作台（按策略角色与阶段筛选、四维条、节奏参考、海外 QDII 溢价提示、直达 `/code-lookup`）并在全量指数卡补齐 3/5 年年化与回撤修复；`/code-lookup` 的 `PortfolioPanel` 新增「海外（纳指/标普）」资产组（兼容旧浏览器本地配置）并区分红利长持与海外溢价提示。
  - 验证：后端全量 `mvn test` 中全部投研/筛选/仓库相关用例全绿（1149 项中 1148 项通过，唯一失败为与本次无关的 `SubscriptionControllerTest` 12 月日期字面量断言）；Python `unittest discover` 546 项通过；`verify_index_pool.py --local-only` 通过且 5 只新指数经实测核验；前端 `npm run test`、`npm run build` 通过。
  - 未改事项：个股低估精选（多期财报 CAGR / 现金流 / 长期趋势排雷）、行业长期动能（P4）、个股与 ETF 候选池 DeepSeek 二筛均留待下一阶段推进。

- 2026-11-26：代码查询新增 ETF 组合计划和手工成交。每类底仓默认 1 成，可调整，仓位同时显示类内成数及占总资金比例。按账户保存在当前浏览器。行情参考独立计算，页面可核对底仓、波段额度和实际持仓。新增代表 ETF 的 60/120 日收益联动、新闻事件与收盘反应，以及黄金 ETF 的美元、实际利率、美元兑人民币对照。

- 2026-11-26：低估精选增加代表 ETF 的「低位且盈利有支撑」筛选。代码查询展示成分股同报告期营收和净利同比、权重覆盖、可比三年增速和收盘量能，并根据盈利确认状态约束建仓标签。对可识别的 A 股、美股 ETF 显示同期基准，美股 ETF 增加 FRED 利率对照。仓库新增有上限的 A 股成分股财报补齐任务。

- 2026-11-20：修复 `/api/reports/{id}/navigation` 未进安全白名单导致公开 Demo 访问返回 403；`SecurityConfig` 新增 `^/api/reports/\d+/navigation$` 的登录可见规则，并补 `SecurityConfigTest`。已部署，线上 Demo 实测返回 200（99 篇，index 1）。
- 2026-11-20：修好两条会随时间失效的新闻分组测试：`CodeLookupAnalysisServiceTest` 改用显式传入 `TODAY` 的 `analyse(dto, today)`，不再依赖「今天」与固定夹具日期相差 30 天内；`市场数据链路测试` 恢复全绿。
- 2026-11-20：服务器自托管 runner 从 2.336.0 手工升级到 2.338.2。2.336.0 已过 GitHub 的运行时版本下限，表现为 online 但不接任务；runner 自动更新又因直连 GitHub 下载超时连续失败。用 `gh-proxy.com` 16 路 Range 并行下载后原地解压升级，升级后 #114 部署在 3m40s 内成功。

- 2026-11-20：简报详情页新增同版次导航。后端新增 `GET /api/reports/{id}/navigation`（`ReportQueryService.visibleIdsOfEdition`），返回同版次、当前账号可见的有序 id、总数与当前序号；前端详情页底部显示 `共 N 篇`、`‹ 上一篇 / 1 … N / 下一篇 ›` 与「跳至 __ 页」输入框，宽屏（≥1420px）另在页面左右显示圆形翻页钮。翻页使用 `replace` 跳转，连翻多篇后按返回仍回到打开它的列表页。
- 2026-11-20：历史简报的页码与筛选（版次、日期、关键词）写入 URL（`/reports?edition=…&page=3`），从详情页返回时恢复原页码而不是回到第 1 页；筛选变更用 `replace` 写 URL，不污染浏览器历史。新增 `frontend/src/utils/navigation.ts`：按 `history.state.idx` 判断是否真有站内上一页，有就 `navigate(-1)`，没有就走页面自己的兜底（详情页 → `/reports`，顶部栏 → `/`）。顶部栏与详情页返回都改用它。刷新或浏览器前进/后退时，列表状态也按 URL 恢复。
- 2026-11-20：新增 `automation/scripts/verify_report_pager.mjs`：假后端 + Edge 无头真机验证「第 3 页打开第 21 篇 → 页码条 1..46 → 跳页到 46 → 返回仍是第 3 页」，并检查 390px 下页码条换行、无横向溢出且「跳至」输入框未被 antd 在窄屏隐藏。
- 验证：后端 `mvn -Dtest=ReportNavigationControllerTest,ReportQueryServiceTest test` 通过；前端 `npm run test`、`npm run build` 通过；`verify_report_pager.mjs` 全部断言通过（截图在 `automation/screenshots/report-pager/`）。
- 2026-11-04：建立上下文持久化文件（`CLAUDE.md`、`docs/PROJECT_STATE.md`、`docs/DECISIONS.md`）。
- 2026-11-04：修复低估精选 `DRAWDOWN` 因子方向（回撤越大不再得分越高）。
- 2026-11-04：新增代码查询规则决策层 `DecisionEngine`，首屏输出位置 / 时机 / 行动 / 长期短期；数据不足时四块统一为 `INSUFFICIENT`。
- 2026-11-04：决策层经 `CodeLookupV2DTO.DecisionView` 暴露，并接入 JSON 契约测试与服务测试。
- 2026-11-04：新增前端 `DecisionCard`，放在 `VerdictHero` 之前；四问、依据、风险、观察条件与免责声明均使用主题 token。
- 2026-11-04：`InvestmentAnalysisService` 增加固定日期构造入口，测试不再因夹具日期变陈旧而被判 `PRICE_STALE`。
- 2026-11-04：决策层证据接入 `EvidencePackBuilder`（`ev:decision:*`），prompt 升到 `code-lookup-v2-prompt-2`，AI 解读按「位置 / 时机 / 行动 / 周期 / 风险与观察」输出；AI 不可用时回退段落也带四问。
- 2026-11-04：新增 `TencentInstrumentSearchClient`，名称/简称/拼音/代码搜索可在本地库之外兜底；只接收 A 股、ETF、指数，带缓存、最小间隔与冷却，失败返回空。
- 2026-11-04：前端输入框不再把拼音/名称当代码，`gzmt`、`茅台` 会正常触发 `/code-lookup/v2/search`；回车在有候选时选中第一条。
- 2026-11-04：低估精选扩池：股票池默认总市值前 1000 只，短名单每档 30 只；前端新增「换一批」，后端按最近 3 次历史排除已推荐个股，并在口径摘要里说明排除数量。
- 2026-11-04：价格位置补上长期指标：近 3 / 5 年年化、近 3 年最大回撤、回撤后是否修复；样本不足按 80% 覆盖率门槛留空，不拿短样本年化冒充长期收益。负数年化与「大回撤且未修复」进入个股风险清单；个股详情页同步展示。
- 2026-11-04：代码查询新增「历史条件收益」：取当前一年价格分位 ±10 个百分点的历史样本，统计之后 1 年 / 3 年的中位数、四分位与上涨占比；样本少于 20 个时只说明原因，不给数字。决策卡新增对应区块，prompt 升到 `code-lookup-v2-prompt-3`，AI 引用时必须带样本数并说明不保证。
- 2026-11-04：代码查询决策卡新增「本标的长期趋势」：近 3 / 5 年年化、近 3 年最大回撤及是否修复；长期走平或向下单独成标签，3 年与 5 年方向不一致标为 `MIXED`。样本不足（不足 3 年 / 5 年日历跨度）时留空并说明。
- 2026-11-04：筛选默认每档从 3 只调到 5 只，与扩池/换一批配合；`perBucket` 仍可显式覆盖。
- 2026-11-04：ETF 目录补齐：新增每日 `DAILY_ETF_CATALOG`，从新浪行情中心 `etf_hq_fund` 分页拉取沪深全部挂牌 ETF（实测 1717 只）写入 `md_instrument`；只补新不覆盖已有行，指数池的跟踪指数与别名不受影响。新增探针 `automation/scripts/verify_etf_catalog.py` 钉住分页上限、双市场与计数覆盖率；部署后可先跑 `python automation/scripts/warehouse_sync.py --etf-catalog` 立即补库，不必等 17:00。
- 2026-11-04：A 股目录补齐：新增每日 `DAILY_STOCK_CATALOG`，复用 `datacenter-web` 清单但只取代码/名称/市场三列、不拉报价；实测 6 页覆盖 5578 只，只补新不覆盖已有行；北交所仍跳过。部署后可用 `warehouse_sync.py --stock-catalog` 立即补库。
- 2026-11-04：修复「整页数据不足」：决策层不再因六维覆盖率不足把时机/行动一起判 `INSUFFICIENT`，改为只依赖位置与趋势并在依据/风险/执行计划里注明「六维评级暂缓，不代表可以加仓」；`PRICE_STALE` 与硬风险仍阻断时机。
- 2026-11-04：指数估值历史不足 3 年/500 点时现取中证全量历史，取到更长序列即采用；蛋卷口径没有历史接口，保留本地并说明「3/5 年分位不可用」。
- 2026-11-04：按需同步在「本地日线新鲜但少于 600 根、上市超过 3 年」时补抓一次长历史，同一标的 6 小时内只补一次；两路日线取舍新增例外，允许用「旧几天但至少 1000 根」的长序列替换 500 根以下的短序列。
- 2026-11-04：ETF 流动性在 20 日均成交额缺失时用当日成交额降级（权重减半、注明不是均值），避免腾讯日线不带成交额时整维 N/A。
- 2026-11-04：前端手机 / 平板适配：外壳在 ≤1024px 把固定侧栏改为汉堡抽屉（遮罩、Esc、路由切换关闭、滚动锁、焦点回归），桌面 >1024px 保持原样；`Admin` 邀请码表改手机卡片布局，`MarketMarkdown` 表格加横向滚动容器，`StockPick` / `ShopAnalytics` / `ContentGrowth` / `Subscription` / `Chat` / `Auth` 补小屏规则与安全区；`verify_code_lookup_v2.mjs` 移除临时隐藏侧栏的 `MOBILE_SHELL`，新增 390 / 768 整页溢出检查、抽屉开关断言与平板截图。
- 验证：后端 `mvn test` 全绿（1129 项）；前端 `npm run test` 与 `npm run build` 通过；`verify_code_lookup_v2.mjs` 假后端截图通过（个股 / ETF / 指数 / 数据不足 / 429；桌面 1440、平板 768、手机 390 均无整页横向溢出，抽屉可开可关）；另用 390px 截图抽查首页、低估精选、订阅、内容增长、店铺、AI 对话、邀请码页。Python `unittest discover` 544 项通过；ETF 目录探针实测 1717 条、沪深双市场。

## 进行中

- P1 全市场标的目录与搜索：A 股与 ETF 目录已补齐（每日 A 股 5578 只、ETF 1717 只）；smartbox 继续负责拼音与在线兜底。
  - `md_instrument` 增加拼音/首字母/状态字段（未做，当前拼音依赖 smartbox）。
  - 全量 A 股、ETF 目录同步（已完成）。
  - 搜索 API 分页、类型筛选、拼音匹配（未做）。
  - `InstrumentResolver` 北交所/港美股/场外基金/池外指数分支（未做；北交所目录暂不写入）。
- P4 长期指标：3/5 年 CAGR、3 年回撤修复、历史条件收益分布已完成；行业长期动能尚未开始。

## 下一步

1. P1：搜索体验补齐——拼音/首字母字段、搜索分页与类型筛选；`InstrumentResolver` 北交所/港美股/场外基金分支。
2. P4：行业长期动能（夕阳产业识别）。现有 `sync/industry.py` 仍走东财 `clist`，需要先做合规数据源探针。
3. P0：生产环境默认 JWT/管理员密码强制失败。
4. P5：限流 key 统一、代理策略统一、LLM token 观测、前端测试门禁（移动端导航已完成）。

## 已知问题

- 代码查询名称搜索已接入腾讯 smartbox 兜底，A 股与 ETF 目录已由每日任务补齐；smartbox 不可用时，北交所、港股、LOF、场外基金仍搜不到。
- 港股、LOF、场外基金、北交所尚未返回搜索结果，也不在 `InstrumentResolver` 分支内。
- 低估精选单次筛选的日线请求上限从 16 只升到 60 只，可能更容易触发东财限流；已保留池子与短名单两个配置旋钮可回退。
- 指数区 42 条全量展示，不是真正的「精选」，也不参与「换一批」。
- `DRAWDOWN` 已修正方向，最大回撤/长期趋势已进入风险清单，但尚未进入筛选评分权重。
- 指数 ETF 的长期指标在本地日线短于 600 根时会尝试补抓一次长历史；若源本身只回短历史、被限流或标的上市不足 3 年，仍会留空并说明原因（不是 0）。同一标的 6 小时内不会重复补抓。
- 蛋卷口径的指数估值没有历史接口，本地库一天涨一行；不足 3 年时只能给出当前分位与「3/5 年分位不可用」，不要期待自动补齐。
- 跨进程东财冷却 key 仍不统一。
- 生产默认 JWT/管理员密码尚未强制失败。
- 自托管 runner 的自动更新下载不了 GitHub（100 秒超时），每跨过 GitHub 的运行时版本下限就会「online 但不接任务」。需在版本发布 30 天内手工升级：用 `gh-proxy.com` 分片并行下载 release 包，停服务后以 `github-runner` 用户原地解压，再启动服务；旧 `bin`/`externals` 留在 `/opt/actions-runner/*.bak-2.336` 可回滚。
- 数据库迁移仍靠手工 SQL，V3/V4 版本号重复。
- 前端没有真实自动化测试。
