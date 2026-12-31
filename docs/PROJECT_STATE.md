# 项目状态

> 最后更新：2026-12-31

## 当前阶段

2026-12-31 · 完成「行业 / ETF 利好利空多周期事后验证复盘看板（T+1~T+60 + 沪深300超额收益 + 信号日估值区间与板块拆解）」全栈升级：
- **表结构幂等扩展（V34）**：新增 [V34__market_pulse_journal_multi_horizon.sql](backend/sql/V34__market_pulse_journal_multi_horizon.sql) 并同步至 [init.sql](backend/sql/init.sql)、[MarketPulseSchemaRepair.java](backend/src/main/java/com/ai/daily/config/MarketPulseSchemaRepair.java) 与 [MarketPulseSchemaRepairRunner.java](backend/src/main/java/com/ai/daily/config/MarketPulseSchemaRepairRunner.java)，启动自动幂等补齐 `market_pulse_signal_journal` 的 `t10/t20/t60_return_pct`、`t1/t3/t5/t10/t20/t60_excess_pct`（相对沪深300ETF `510300` 超额收益）、`valuation_zone`、`valuation_basis`、`valuation_percentile` 与 `sector_name` 共 13 列。
- **后端多周期结算与复盘聚合**：
  - [MarketPulseJournalService.java](backend/src/main/java/com/ai/daily/screener/MarketPulseJournalService.java) 修正 `addTradingDays` 步进上限以跨节假日精确对齐 `T+60` 交易日，升级 `trySettleRow` 同时回填短线（`T+1/T+3/T+5`）、波段（`T+10/T+20`）与中线（`T+60`）绝对涨跌及相对 `510300` 超额收益（基准缺行严格留 `null` 不补 0，`510300` 自身超额为 `0.00`）；收盘定稿写入时同步快照信号日估值区间与所属板块；新增纯函数 `buildTrackingDashboard` 按干净门禁（`2026-12-29` 起）隔离旧记录并支持多维度统计。
  - [MarketPulseDTO.java](backend/src/main/java/com/ai/daily/screener/MarketPulseDTO.java) 向后兼容扩展 `SignalBucketStats` 并新增 `SignalTrackingDashboardView` 等完整契约；[MarketPulseService.java](backend/src/main/java/com/ai/daily/screener/MarketPulseService.java) 与 [MarketPulseController.java](backend/src/main/java/com/ai/daily/screener/MarketPulseController.java) 开放 `GET /api/market-pulse/signal-tracking?includeLegacy=false`（管理员自动持久化新到期结算，公开 Demo 严格只读），并在每日收盘归档后自动顺手结算历史上新到期周期。
- **前端多周期复盘看板**：新增 [signalTrackingHelpers.ts](frontend/src/utils/signalTrackingHelpers.ts)、[SignalTrackingPanel.tsx](frontend/src/components/SignalTrackingPanel.tsx) 与 [SignalTrackingPanel.css](frontend/src/components/SignalTrackingPanel.css)（0 硬编码色值），在 [MarketWatch.tsx](frontend/src/pages/MarketWatch.tsx) 顶部新增「📈 信号跟踪复盘」独立 Tab（支持干净/旧口径切换、全部/短线/波段中线视角、全市场利好 vs 利空多周期总览、按低估/适中/高估区间对照、按行业板块/单只 ETF 命中率排行与逐笔信号台账直达 K 线复盘），同步升级单 ETF 卡片内联 `历史T+N账本`。
- **验证**：新增 [MarketPulseJournalMultiHorizonTest.java](backend/src/test/java/com/ai/daily/screener/MarketPulseJournalMultiHorizonTest.java)，后端 5 组 `MarketPulse*` 单测 **23/23 PASS**；新增 [signal-tracking-helpers.test.mjs](frontend/scripts/signal-tracking-helpers.test.mjs)，前端 `npm run test` **51/51 PASS**、`npm run build` + `check-chunk-cycles`（**50 chunks / 0 cycles**）通过；新增 CSS 硬编码色值与合规禁止词扫描均 **0 命中**。

2026-12-31 · 完成「美股隔夜复盘与 A 股开盘观察（ADR-043）」全栈首版落地与盘前摘要合流：
- **四层逻辑解耦与独立表自愈**：新增 [UsOvernightSchemaRepair.java](backend/src/main/java/com/ai/daily/config/UsOvernightSchemaRepair.java) 与 [UsOvernightSchemaRepairRunner.java](backend/src/main/java/com/ai/daily/config/UsOvernightSchemaRepairRunner.java)，启动自动幂等补建 `us_overnight_session`（按美东常规盘日期独立落库，含国内假期）、`us_overnight_briefing`（按目标 A 股交易日不可变冻结版本与 08:40 实际外发留痕）、`us_overnight_etf_attribution`（多对多主题归因）与 `us_overnight_etf_outcome`（物理主键 `(target_a_trade_date, etf_code)` 防同一 ETF 重复统计，同步采集基准宽基与无信号基线日）。
- **交易日历、免费行情源与公司行动隔离守卫**：
  - 新增 [UsTradingCalendar.java](backend/src/main/java/com/ai/daily/usovernight/UsTradingCalendar.java) 覆盖 2025–2027 美股休市与 13:00 ET 提前收盘、夏冬令时自动换算、周五接周一/美国单边休市（不复用旧数据）/国内长假多晚汇总及盘后时段区分（冬令时 08:15 仍在盘后 vs 夏令时已收盘）。
  - 新增 [UsOvernightMarketClient.java](backend/src/main/java/com/ai/daily/usovernight/UsOvernightMarketClient.java)：腾讯主源批量拉取三层观察池（4 指数 / 11 SPDR 行业 / 10 细分主题 / 龙头与同类对照，严格核对美东 `[30]` 日期），新浪 `gb_*` 兜底常规盘（核对 `[25]+[29]`，显式排除 `gb_hxc`，单列 `gb_sox`）与盘后延展（核对 `[21]/[22]/[24]`）；独立采样 A 股全映射池 + 基准宽基 09:26 真实开盘价与 10:00 价格/累计成交额（辅以限频 `minute/query` 1000 点校验补缺）；隔离直采华尔街见闻美股与新浪美股滚动（不全局放宽 `NewsRadarRuleEngine.isHardNoise`），境外 CNBC RSS 默认关闭可开关。
  - 新增纯函数引擎 [UsOvernightEngine.java](backend/src/main/java/com/ai/daily/usovernight/UsOvernightEngine.java)：内置 `CorporateActionGuard`（拦截 `SOXX 2026-11-05` 等未复权拆股跳变并停用受污染的 60 日波动率影子试算，绝不猜测复权比例、不影响当晚榜单）、多晚连乘与中途反转识别、同业一致性检验、出口管制双向分流（海外算力链 vs 国产替代分歧等待确认）、四栏追踪核验（区分延续确认 / 10:00 仍弱 / 低开后反转 / 机会跌破开盘价失效且不改写左侧 08:15 原判）、去重验证账本聚合（`<20` 样本不下胜率定论）与 AI 证据编号/禁词强校验。
- **全天分时闭环与盘前无侵入合流**：新增 [UsOvernightService.java](backend/src/main/java/com/ai/daily/usovernight/UsOvernightService.java)、[UsOvernightController.java](backend/src/main/java/com/ai/daily/usovernight/UsOvernightController.java) 与 [UsOvernightScheduler.java](backend/src/main/java/com/ai/daily/usovernight/UsOvernightScheduler.java)（06:15 纯量化快照 → 08:15 盘前冻结且每日最多 1 次 DeepSeek → 09:26:30 / 10:00:15 独立采样 → 15:40 & 17:35 严格 `bar.date == 当日` 正式收盘结算）；在 [PreMarketEtfDTO.java](backend/src/main/java/com/ai/daily/premarket/PreMarketEtfDTO.java)、[PreMarketEtfService.java](backend/src/main/java/com/ai/daily/premarket/PreMarketEtfService.java) 与 [PreMarketEtfEngine.java](backend/src/main/java/com/ai/daily/premarket/PreMarketEtfEngine.java) 无侵入注入 3–5 行美股隔夜摘要与推送留痕（不改动现有盘前评分、仓位或推送开关，严守企微 4096 字节上限）。
- **前端四栏首屏与市场观察独立页签**：新增 [usOvernight.ts](frontend/src/api/usOvernight.ts)、[UsOvernightPanel.tsx](frontend/src/components/UsOvernightPanel.tsx) 与 [UsOvernightPanel.css](frontend/src/components/UsOvernightPanel.css)（100% `index.css` 语义 Token、0 硬编码色值），在 [MarketWatch.tsx](frontend/src/pages/MarketWatch.tsx) 新增「🌙 美股隔夜」一级 Tab 并接入 K 线终端联查，在 [PreMarketBriefingPanel.tsx](frontend/src/components/PreMarketBriefingPanel.tsx) 顶部呈现 3–5 行摘要与一键跳转。
- **验证**：新增 [UsOvernightEngineTest.java](backend/src/test/java/com/ai/daily/usovernight/UsOvernightEngineTest.java) 全场景单测，后端定向 `UsOvernightEngineTest` + `PreMarketEtf*Test` 全绿通过；前端 `npm run test` 与 `npm run build` + `check-chunk-cycles` 零循环通过。

2026-12-31 · 完成「全站 K 线终端非蛋卷中证/国证行业 ETF（如养殖、基建、房地产、有色、化工、光伏、非银、国证电池等）PB、PB 多周期历史分位与 ROE 全覆盖补齐」：
- **问题根因与探针实证**：此前指数/ETF 的 PB 与 ROE 仅覆盖蛋卷估值中心 63 只核心指数及国证官网当日 PB，导致 `159865 养殖ETF国泰 (930707)`、`516970 基建ETF广发 (399995)`、`512200 房地产ETF南方 (931775)`、`512400 有色金属`、`515790 光伏`、`159530 机器人` 等大量 `主看 PB+ROE` 强周期与行业 ETF 显示「暂无免费 PB/ROE 源」。经只读探针实测，中证官网 `index/weight/top10new/{code}`（18/18 覆盖，权重 46%～82%）与国证官网 `sample-detail/detail` 均免费返回最新精确成分股权重，腾讯批量行情可单次拿到成分股实时 PB，东财 `datacenter-web` 的 `RPT_LICO_FN_CPD` 可单次批量拿到多只成分股最新多期官方加权 ROE。
- **后端四级严守同源解析链路**：
  - [OffPoolIndexClient.java](backend/src/main/java/com/ai/daily/screener/OffPoolIndexClient.java) 新增 `fetchCsindexTop10`（24h 缓存，仅留 6 位 A 股成分并过滤港股）；[CnindexValuationClient.java](backend/src/main/java/com/ai/daily/screener/CnindexValuationClient.java) 新增 `fetchTopConstituents`；[StockFinancialClient.java](backend/src/main/java/com/ai/daily/screener/StockFinancialClient.java) 新增单次批量官方财报 ROE 接口 `fetchBatchLatestRoe`（`RPT_LICO_FN_CPD`，走东财 datacenter 冷却保护不自动重试）。
  - [KlinePeValuationResolver.java](backend/src/main/java/com/ai/daily/screener/KlinePeValuationResolver.java) 保留蛋卷与国证官网原生口径最高优先级，对未覆盖 PB 或 ROE 的 A 股指数/ETF 新增「官方前十大成分股加权核算」：PB 采用金融学标准**权重调和平均**（`sum(w) / sum(w/PB)`），优先基于本地 `md_valuation_daily` 批量合成 1/3/5/10 年同源历史 PB 序列并解锁 `[PE | PB]` 原位切换；冷启动尚缺历史时立即由腾讯批量行情产出当日 PB 并由单线程后台执行器温和补齐成分股 10 年历史落库（350ms 间隔 + 冷却保护，绝不阻塞 K 线秒开）；ROE 优先查本地 `md_financial_report` 缺失时单次批量拉取 `RPT_LICO_FN_CPD`，逐股复用防 Q1 季节失真年化规则与 `|ROE|<=200%` 防畸变过滤，并如实标注「前N大成分加权(覆盖X%)」。
  - [MarketKlineTerminal.tsx](frontend/src/components/MarketKlineTerminal.tsx) 细化成分股历史 PB 后台补齐中文案提示，清晰区分「历史 PB 分位后台补齐中，稍后刷新可切多周期」与「历史分位待累计」。
- **验证**：扩展 [KlinePeValuationResolverTest.java](backend/src/test/java/com/ai/daily/screener/KlinePeValuationResolverTest.java) 覆盖解析、调和平均 PB、养殖/基建/国证电池全链路场景，后端定向 4 组单测 **49/49 PASS**；前端 `npm run test` **48/48 PASS**、`npm run build` + `check-chunk-cycles`（**50 chunks / 0 cycles**）通过。

2026-12-30 · 完成「成交量与真实资金流账本（`/market-flow`）3 年 / 5 年 / 全历史渲染卡顿根治与区间切换瘦身」全栈优化：
- **性能根因定位（Chrome Canvas2D 2× DPR 实测）**：原 `marketFlowCharts.ts` 在 `series.length > 500` 时开启 `large: true, largeThreshold: 500`，使 3 年（750 日）/ 5 年（1250 日）/ 全部（1280 日）落入 `500 < N < 3000` 区间：ECharts `BarView` `LargePath` 将上千根柱子通过 `ctx.rect` 塞进单条巨型 Path 一次性 `ctx.fill()`，在 Chromium Skia 非零环绕光栅化下触发超线性悬崖（1250 日单帧光栅化达 **507.8 ms / <2 FPS**、首帧 **588 ms**），且因未达 `progressive: 3000` 独立分层阈值导致鼠标每移动 1 像素更新十字准星就全量重绘底层柱图，同时吞掉单柱红绿涨跌色。
- **前端图表静/动 Canvas 分层与去 `large: true` 重构**：重构 [marketFlowCharts.ts](frontend/src/pages/marketFlow/marketFlowCharts.ts)（同时收口 Tab 4 两融与南向两张长历史图），全部柱图关闭 `large: true` 并恢复 3 年 / 5 年红涨绿跌着色；将网格、坐标轴与全部柱/线置于静态层 `zlevel: 0`（`silent: true` + `emphasis: { disabled: true }`，超过 260 日关闭入场动画），将 `axisPointer`（`triggerEmphasis: false`）、`legend` 与 `dataZoom` slider 置于独立交互层 `zlevel: 1`，并设 `tooltip.transitionDuration: 0`。真实 Chrome 实测 1250 日鼠标滑动由 **507.8 ms/帧降至 2.52 ms/帧（提速 ~200×、底层 0 重绘）**，4000 日（2010 至今全历史）仍保持 **~2.9 ms/帧**。
- **后端轻量区间接口与前端区间缓存**：[MarketFlowRepository.java](backend/src/main/java/com/ai/daily/marketflow/MarketFlowRepository.java) 新增两列轻量查询 `findTopNIndustryShareByDate`；[MarketFlowService.java](backend/src/main/java/com/ai/daily/marketflow/MarketFlowService.java) 与 [MarketFlowController.java](backend/src/main/java/com/ai/daily/marketflow/MarketFlowController.java) 新增只读 `GET /api/market-flow/market?days=...`（权限与 `/dashboard` 一致，零外呼且跳过与区间无关的 90 天 ETF 份额全表与行业拥挤度查询，同时修正长区间切换时行业拥挤度窗口不再被动拉宽）；[MarketFlowPage.tsx](frontend/src/pages/marketFlow/MarketFlowPage.tsx) 与 [marketFlow.ts](frontend/src/api/marketFlow.ts) 接入按 `days` 分桶的同会话 3 分钟缓存（0ms 瞬切、404 自动回退 `/dashboard` 兼容滚动发布，并顺带修复同步完成后切区间重复请求两次看板的竞态）。
- **验证**：新增 [market-flow-charts.test.mjs](frontend/scripts/market-flow-charts.test.mjs) 并接入 `npm run test`，前端 `npm run test` **48/48 PASS**、`npm run build` + `check-chunk-cycles`（**50 chunks / 0 cycles**）通过；扩展 [MarketFlowServiceAndControllerTest.java](backend/src/test/java/com/ai/daily/marketflow/MarketFlowServiceAndControllerTest.java)，后端 `MarketFlow*Test` **11/11 PASS**。

2026-12-30 · 完成「全站专业 K 线终端（`MarketKlineTerminal`）PB、PB 多周期分位、ROE、行业估值主锚与 PE×PB×ROE 客观交叉检验」全栈升级：
- **数据源实证核验**：新增只读探针 [verify_pb_roe_sources.py](automation/scripts/verify_pb_roe_sources.py) 核验免费公开源——蛋卷估值中心单次接口覆盖 63/63 核心指数的 `pb` / `pb_percentile` / `roe` / `yeild`，且 `djapi/index_eva/pb_history` 提供 6~10 年周频 PB 历史（如沪深300/证券公司/中证银行均 517 周、纳指100 515 周、恒生科技 333 周）；中证官网实测无免费公开 PB 接口（`indexCsiDsPb` 404）；A 股个股与国证指数直接复用本地 `md_valuation_daily.pb_mrq` 与 `md_financial_report.roe`，零 DDL 变更、严守单源标注且缺失留空不造 0。
- **后端估值主锚 + PB/ROE + 客观交叉检验**：
  - 新增纯函数引擎 [ValuationAnchorRules.java](backend/src/main/java/com/ai/daily/screener/ValuationAnchorRules.java)，将全市场 ETF、A 股个股、A 股指数与全球跨市场指标确定性归类为四类主锚（`PB_ROE` 主看 PB+ROE、`PE_ROE` PE+ROE 并重、`PE_GROWTH` 主看 PE/成长、`NON_EQUITY` 非权益资产，专项规避「金融科技」「黄金股」等错配），并识别 `PE高·PB低`、`PE低·PB高`、`低PB·低ROE`、`无PE·PB偏低`、`PE/PB双低·ROE稳健`、`PE/PB双高` 六类客观交叉检验信号。
  - [GlobalBenchmarkKlineDTO.java](backend/src/main/java/com/ai/daily/screener/GlobalBenchmarkKlineDTO.java) `PeValuationSummary` 向后兼容扩展 15 个可空字段（保留原有 16 参构造器）；[GlobalBenchmarkKlineRules.java](backend/src/main/java/com/ai/daily/screener/GlobalBenchmarkKlineRules.java) 抽离通用 `buildHorizonWindows` 供 PE/PB 同口径计算 1/3/5/10 年分位；[OffPoolIndexClient.java](backend/src/main/java/com/ai/daily/screener/OffPoolIndexClient.java) 在既有 `fetchDanjuanCatalog()` 中零额外外呼同步解析 `pb`/`pb_percentile`/`roe`/`yeild`（将蛋卷 `roe=0` 哨兵映射为 `null`）并新增 `fetchDanjuanPbHistory`；[KlinePeValuationResolver.java](backend/src/main/java/com/ai/daily/screener/KlinePeValuationResolver.java) 统一补齐个股（本地 `pb_mrq` 多年分位 + 腾讯快照兜底 + 防 Q1 季节失真的本地财报 ROE）与 ETF/指数（蛋卷 63 指数 PB/PB分位/ROE + 国证 PB + 本地 `EtfResearch` 成分股加权 ROE 零外呼回退）。
- **前端零压扁布局与原位 `[PE | PB]` 切换**：新增纯函数 [klineValuationView.ts](frontend/src/utils/klineValuationView.ts) 与单测 [kline-valuation-view.test.mjs](frontend/scripts/kline-valuation-view.test.mjs)；[MarketKlineTerminal.tsx](frontend/src/components/MarketKlineTerminal.tsx) & [MarketKlineTerminal.css](frontend/src/components/MarketKlineTerminal.css)（0 硬编码色值）不新增额外底部横条，在原有 `.mp-kterm-pebar` 锚点卡内紧凑透出主锚标签、原位 `[PE | PB]` 切换器（亏损无 PE 但有 PB 历史的个股自动落到 PB 4 栏分位）、PB/PB分位/ROE 与交叉检验徽标，并在右侧「位置趋势简报」增设「估值主锚 · PB 与 ROE」双卡及「客观结构解读」背离醒目提示。
- **验证**：新增 `ValuationAnchorRulesTest` 并扩展 `KlinePeValuationResolverTest`，后端 5 组定向单测 **54/54 PASS**；前端 `npm run test` **46/46 PASS**、`npm run build` + `check-chunk-cycles`（**50 chunks / 0 cycles**）通过；CSS 硬编码色值与合规禁止词扫描均 **0 命中**。

2026-12-30 · 完成「全站专业 K 线终端（`MarketKlineTerminal`）自定义均线周期、动态均线价格显示与 Y 轴移入导致 HUD 消失 bug 修复」：
- **自定义均线周期与本地持久化**：新增纯函数配置模块 [klineMaConfig.ts](frontend/src/utils/klineMaConfig.ts) 与动态计算函数 [globalKlineTransform.ts](frontend/src/utils/globalKlineTransform.ts) `computeMaSeriesMap`，支持 2~500 任意整数周期、最多 8 条同图展示（[index.css](frontend/src/index.css) 扩展 `--kterm-ma120` / `--kterm-ma250` / `--kterm-ma-extra` 深浅双色 Token）；工具栏新增 `⚙ 自定义` 弹出面板，支持原地修改周期、新增/删除、常用周期（`3/5/10/20/30/40/60/120半年/250年线`）一键切换、恢复默认（`5/10/20/40/60`）与 `localStorage` 自动持久化，日/周/月 K 线同步生效。
- **均线价格实时显示与点击锚定 + HUD 消失缺陷根治**：修复 [MarketKlineTerminal.tsx](frontend/src/components/MarketKlineTerminal.tsx) 中 `updateAxisPointer` 回退取 `axesInfo[0]` 将 Y 轴浮点价位（如 `0.502`）误写入 `hoverIndex` 导致 `bars[0.502]` 为 `undefined`、整条 OHLC 与均线价格 HUD 消失的缺陷；HUD 均线行动态渲染全部已勾选均线的彩色价格胶囊（随十字星实时更新，点击可直接锚定该均线价位测距或设为击球位），工具栏勾选悬停与自定义面板同步显示当前均线价格。
- **验证**：新增 [kline-ma-config.test.mjs](frontend/scripts/kline-ma-config.test.mjs) 并接入 `npm run test`，前端 `npm run test` **44/44 PASS**、`npm run build` + `check-chunk-cycles`（**50 chunks / 0 cycles**）通过；CSS 硬编码色值与合规禁止词扫描均 **0 命中**。

2026-12-30 · 完成「市场观察（`/market-watch`）全球与跨市场风向真实日期时间显式展示、美东/北京时区统一与陈旧数据自动提醒」：
- **后端时间戳补全与时区归一化（向后兼容、零 DDL 变更）**：
  - 修复 [MarketPulseClient.java](backend/src/main/java/com/ai/daily/screener/MarketPulseClient.java) 中离岸人民币（`fx_susdcnh`）因日期位于第 17 字段导致日期丢失的解析缺陷，并统一港股斜杠日期格式为标准 `YYYY-MM-DD HH:mm:ss`。
  - [MarketPulseDTO.java](backend/src/main/java/com/ai/daily/screener/MarketPulseDTO.java) `GlobalBenchmarkCard` 向后兼容新增 `quoteTimeBeijing`、`marketTradeDate` 与 `timeSourceNote`（保留原有 6 参构造器与美股 `quoteTime` 美东日期，确保 `GlobalBenchmarkKlineRules` K 线拼接不跨日错位）：腾讯美股（`usIXIC`/`usINX`/`usHXC`）自动按 `America/New_York → Asia/Shanghai` 换算含夏/冬令时的精确北京时间，新浪费城半导体（`gb_sox`）自动反推美东交易日与美股三指完全对齐；同步透传至 [MarketQuotesService.java](backend/src/main/java/com/ai/daily/screener/MarketQuotesService.java) 与 [MarketPulseService.java](backend/src/main/java/com/ai/daily/screener/MarketPulseService.java) 日报 Markdown。
- **前端顶部日期总览 + 单卡北京时间 + 滞后/日期不一致自动告警**：
  - 新增纯函数工具 [globalBenchmarkTime.ts](frontend/src/utils/globalBenchmarkTime.ts) 与单测 [global-benchmark-time.test.mjs](frontend/scripts/global-benchmark-time.test.mjs)，兼顾周末与各市场开收盘时差精准识别滞后数据（如周三早盘美股仍停在美东前天收盘、或美股四指日期不一致），并支持旧缓存 6 字段自动降级换算。
  - [MarketWatch.tsx](frontend/src/pages/MarketWatch.tsx) & [MarketWatch.css](frontend/src/pages/MarketWatch.css)（0 硬编码色值）在「全球与跨市场风向」标题右侧直观展示 `美股隔夜：美东 MM-DD（北京 MM-DD HH:mm）`、`港股 / 亚太与期汇日期` 及滞后琥珀警示徽标；12 张指标芯片逐一显式标注北京时间 `MM-DD HH:mm`（滞后自动标 `旧 MM-DD HH:mm` + 琥珀边框，缺失明示 `时间缺失`），悬停展示美东/北京双时区完整说明。
- **验证**：后端 `MarketPulse*`、`GlobalBenchmark*`、`MarketQuotes*`、`PreMarket*`、`Intraday*` 共 **58/58 PASS**；前端 `npm run test` **40/40 PASS**、`npm run build` + `check-chunk-cycles`（**50 chunks / 0 cycles**）全绿；CSS 硬编码色值与合规禁止词扫描均 **0 命中**。

2026-12-29 · 完成全项目可靠性治理 **B6：首页分区块独立加载、投研驾驶舱五态区分与店铺分析环比/趋势缺口修正**：
- **首页各区域独立加载与失败恢复**：重构 [Dashboard.tsx](frontend/src/pages/Dashboard.tsx) 拆解原 10 请求阻塞式 `Promise.all`，将简报统计、订阅排期与推送日志拆为三个独立加载域并即时渲染首屏 Hero / 驾驶舱 / 快捷入口；慢请求或单模块报错不再整页阻塞，也不在加载中/失败时误发虚假告警，支持单区域内联报错与点击重试，完整保持 `isDemo` / `isAdmin` / `canSeePublicDigest` 权限隔离。
- **驾驶舱明确区分加载中 / 无持仓 / 失败 / 过期缓存 / 正常五态**：新增纯函数模块 [dashboardShopHelpers.ts](frontend/src/utils/dashboardShopHelpers.ts)，重构 [InvestmentCockpitStrip.tsx](frontend/src/components/InvestmentCockpitStrip.tsx) 五路卡片独立加载与按 `userId + accountType` 隔离的 24h 历史缓存降级；持仓接口失败无缓存时展示「持仓数据加载失败 + 重试」，绝不再误报「尚未导入个人实盘持仓」。
- **店铺分析环比失真与趋势缺口修复**：[ShopTodayMetricsDTO.java](backend/src/main/java/com/ai/daily/dto/ShopTodayMetricsDTO.java) 向后兼容新增 `salesCompareStatus` / `orderCompareStatus` / `previousDayHasData` / `previousSalesAmount` / `previousOrderCount`，[ShopSalesTrendDTO.java](backend/src/main/java/com/ai/daily/dto/ShopSalesTrendDTO.java) 新增 `hasData`；[ShopAnalyticsServiceImpl.java](backend/src/main/java/com/ai/daily/service/impl/ShopAnalyticsServiceImpl.java) 严格区分「昨日缺数据 (`MISSING_PREVIOUS`)」「昨日真实零销售 (`PREVIOUS_ZERO` / `0->0=0.00%`)」「正常可比 (`COMPARABLE`)」且趋势图保留缺失日 `hasData=false`（不补 0 伪装零销售）；[ShopAnalytics.tsx](frontend/src/pages/ShopAnalytics.tsx) / [ShopAnalytics.css](frontend/src/pages/ShopAnalytics.css) 清晰展示「前一日缺数据，暂不可比」「前一日 ¥0.00，今日新增销售」及趋势图虚线缺失槽（0 硬编码色值）。
- **验证**：扩展 `ShopAnalyticsServiceImplTest`（**7/7 PASS**），新增 `frontend/scripts/dashboard-shop-helpers.test.mjs` 并接入 `npm run test`，前端 `npm run test` **37/37 PASS**、`npm run build` + `check-chunk-cycles`（50 JS chunks / 0 cycles）全绿。

2026-12-29 · 完成全项目可靠性治理 **B5：可观测性增强、部署期分级健康检查与 AI 按模块用量成本统计**：
- **区分 Python 进程存活与主循环真实进度**：[poll_loop.py](automation/poll_loop.py) 新增线程安全 `PollerRuntimeState`，向 `ops_heartbeat.detail` 发送紧凑 JSON（严格 `<=250` 字符，零 DDL 变更）记录 `state` / `loop` / `lastLoopOk` / `lastTask` / `lastDataDate` / `errCnt` / `lastErr`；[HealthCheckService.java](backend/src/main/java/com/ai/daily/service/HealthCheckService.java) 向下兼容纯文本心跳，独立暴露 `processAlive` / `loopHealthy` / `stalled` / `loopCount` / `lastSuccessTask` / `lastDataDate` / `consecutiveErrors` / `lastError`、核心表 `dataFreshness` 及顶层 `criticalOk` / `degradedReasons`。
- **部署健康检查按发布范围分级判定**：[deploy_plan.py](scripts/deploy_plan.py) 新增 `evaluate_health_response` 与 `check-health` 子命令，[release-backend.sh](scripts/release-backend.sh) 改由真实 JSON 字段校验数据库、`jwt`、`ingestToken` 及环境已配置时的 `pushChannelEncryption`，对非关键降级（如 `mail` 未配或 `poller` 短暂抖动）仅打印明确告警不误触发回滚，同时校验新 poller 启动日志无致命 import/syntax 错。
- **AI 按模块用量与估算成本统计（先积累实证再决策缓存）**：新增有界滚动 14 天线程安全统计器 [AiUsageTracker.java](backend/src/main/java/com/ai/daily/service/AiUsageTracker.java)，[AiClientServiceImpl.java](backend/src/main/java/com/ai/daily/service/impl/AiClientServiceImpl.java) 自动解析 DeepSeek `usage`（含缓存命中/未命中 Token）、耗时、失败原因码与估算 CNY 成本并打点 `ai_usage`（严禁记录敏感完整用户输入），在 [WarehouseHealthController.java](backend/src/main/java/com/ai/daily/controller/WarehouseHealthController.java) 开放管理员只读接口 `GET /api/admin/ai-usage?days=7`。
- **验证**：新增 `AiUsageTrackerTest`、扩展 `HealthCheckServiceTest`、`DataFetchOptimizationTest`、`test_poll_loop.py` 与 `test_deploy_plan.py`——后端定向 5 组单测 **20/20 PASS**，Python 全套单测 **610/610 PASS**，`release-backend.sh` 语法检查通过。

2026-12-29 · 完成全项目可靠性治理 **B4：AI 错误统一处理、阻断错单入库与对话上下文防污染**：
- **统一错误识别与低基数原因码**：扩展 [AiClientService.java](backend/src/main/java/com/ai/daily/service/AiClientService.java) 覆盖 `isErrorReply` 全部降级文案前缀并新增 `classifyErrorReason`（仅输出低基数安全原因码，不记录敏感完整输入）。
- **阻断内容增长错误入库**：修复 [ContentGrowthServiceImpl.java](backend/src/main/java/com/ai/daily/service/impl/ContentGrowthServiceImpl.java) 爆款拆解/选题推荐/改稿建议三处入口，前置 `AiClientService.isErrorReply` 校验，AI 降级或失败时严禁写入 `content_growth_analysis` 表。
- **修复 AI 对话报错污染上下文**：[ChatResponseDTO.java](backend/src/main/java/com/ai/daily/dto/ChatResponseDTO.java) 向后兼容新增 `degraded` 与 `errorMessage`；[ChatServiceImpl.java](backend/src/main/java/com/ai/daily/service/impl/ChatServiceImpl.java) 统一判错并在 `sanitize(history)` 服务端防御性剔除历史报错文案；[Chat.tsx](frontend/src/pages/Chat.tsx) 将降级响应转为错误提示，绝不写入聊天历史缓存或回传下一轮上下文。
- **全仓 AI 调用点收口**：将 `PortfolioWeeklyReviewService`、`PortfolioBriefingService`、`PortfolioService`、`PreMarketEtfService`、`MarketPulseService`、`StrategyBacktestService`、`AnalysisBrief` 全部统一复用 `AiClientService.isErrorReply` 并保留各自合规词与长度校验及纯规则降级。
- **验证**：新增 `ContentGrowthAiFallbackTest` 并扩展 `ChatServiceImplTest`，后端相关 AI 回归单测与前端 `npm run test` / `npm run build` 全绿。

2026-12-29 · 完成全项目可靠性治理 **B3：跨标签页账号隔离、旧请求防借号写入与后台任务防回写**：
- **统一会话代际与漂移拦截底座**：新增 [authSession.ts](frontend/src/utils/authSession.ts)（单调递增 `authGeneration`、每次登录生成的独立 `briefmind_session_id`、`SessionChangedError` 与按代际登记的 `AbortController` 管理器），精确区分「跨标签页登出 / 切换不同账号 / 同一账号退出后重登 / 仅用户资料刷新」。
- **请求发送前与返回后双保险**：[api.ts](frontend/src/utils/api.ts) 请求拦截器在发出非公开鉴权请求前校验 `localStorage` 最新 `token/sessionId` 与本标签页绑定会话是否漂移——若另一标签页已切号或退出而本页未同步，立即阻断本次请求（杜绝旧页面借新账号 Token 执行写操作）并触发同步；响应拦截器在成功与失败两支均核验请求代际与令牌一致性，会话变化后立即中止所有前序在途请求并将晚到结果转为 `SessionChangedError`。
- **跨标签页监听与页面状态隔离**：[AuthContext.tsx](frontend/src/context/AuthContext.tsx) 监听 `storage`、`focus`、`visibilitychange` 及漂移事件，切号/重登时重置状态、校验 `/auth/me` 并更新 `sessionScopeKey`；[App.tsx](frontend/src/App.tsx) 将 `sessionScopeKey` 透传至 `syncBackgroundTasksOwner` 并挂载于 `<main key={sessionScopeKey}>`，切号瞬间彻底卸载前序账号组件状态，同会话跨页切换保持后台任务无感保活。
- **修复后台任务切号后仍 `return data`**：[backgroundTasks.ts](frontend/src/utils/backgroundTasks.ts) 同时核验 `ownerKey` 与 `authGeneration`，会话变化时严禁返回旧数据或触发 `onSuccess`/`onError`，改为显式 reject `SessionChangedError` 阻断调用方 `await` 后回写；同步在 `Chat`/`MarketWatch`/`ContentGrowth`/`ShopAnalytics`/`IntradayBriefingPanel`/`PreMarketBriefingPanel` 静默忽略会话切换取消错误。
- **验证**：新增 `frontend/scripts/auth-session.test.mjs` 并接入 `npm run test`，前端 `npm run test` **30/30 PASS**、`npm run build` + `check-chunk-cycles` 全绿。

2026-12-29 · 完成全项目可靠性治理 **B2：订阅推送可靠性（防跨渠道串发、同渠道部分就绪宽限等待与迟到网页补全）**：
- **杜绝渠道串发与独立就绪判定**：`ReportAssemblyService` 新增 `ChannelAssemblyResult`（`assembleChannelItems` / `assembleChannelFocuses`），严格核对渠道绑定主题的已就绪与缺失清单；`ScheduledPushTask` 逐渠道独立判定就绪状态，渠道 0 主题就绪时严禁回退包含其他主题的整份网页简报（仅在旧式兼容路径且渠道与整槽主题集合完全一致时才允许回退），已就绪渠道立即推送、不被其他渠道阻塞。
- **同渠道多主题宽限等待与超时显式告知**：当同一渠道绑定多主题但仅部分就绪时，在可配置宽限期（`push.channel-wait-timeout-minutes`，默认 10 分钟、跨零点封顶 `23:59` 防回绕）内暂缓发送且不提前占用 `PushDispatcher` 幂等锁；待迟到主题到达时合并一次推送；超过宽限期仍缺主题则发出已有内容并在标题与正文顶部显式标注缺失主题，同时保持同一渠道同一时段不重复骚扰用户与 Demo/停用账号严格隔离。
- **网页个人简报迟到自动补全**：`ReportService` / `ReportServiceImpl` 新增原地更新方法 `updateUserReport`（保留原 `reportId`，内容一致时跳过写库）；`ReportAssemblyService.assembleAndPersistFocuses` 与 `assembleForWebIfReadyFocuses` 在迟到主题到达或订阅调整后自动补全已有网页简报。
- **验证**：扩展 `ReportAssemblyServiceTest`、`ScheduledPushTaskTest` 与 `ReportServiceImplTest`（覆盖多渠道隔离、同渠道等待合发、超时标注缺失、重复扫描、并发补发、修改订阅新增渠道、零点边界与网页原地补全），定向 7 组后端单测 **50/50 PASS**。

2026-12-29 · 完成全项目可靠性治理 **B1：自动部署可靠性、版本先后校验与分模块状态追踪**：
- **独立可测的发布规划与状态脚本**：新增 [scripts/deploy_plan.py](scripts/deploy_plan.py)（纯 Python 标准库 `plan` / `record` / `finalize` / `inspect` 四子命令），支持按 `frontend` / `backend` / `automation` 三端分别记录实际运行 `deployed_sha`、`synced_sha`、容器镜像与 `warehouse_included` 至 `/opt/Bot-Brief/.deploy-state.json`，平滑迁移并向后兼容 `.last-deployed-sha`（原子落盘、损坏文件直接中止）。
- **版本先后门禁与差异完整性保护**：自动部署通过 GitHub Compare API 对每个模块的基线 SHA 校验提交关系——`behind`（旧提交 CI 晚于新提交完成）安全跳过、`diverged` 或 Compare API 失败（无法确认先后关系）直接中止（不再盲退单提交列表）；`ahead` 且命中 GitHub Compare 300 文件上限 / `files` 缺失时保守全量发布；完整提取 `filename` 与 `previous_filename` 覆盖跨目录重命名；将 `scripts/deploy_plan.py` 自身变更纳入全量触发路径与 `market-data-tests.yml` `paths` 门禁。
- **封闭空 `backend_scope` 误发风险与保留人工回滚**：重构 `.github/workflows/deploy-on-server.yml` 移除 `!cancelled()` 与 `!= 'none'` 漏洞，全部发布步骤改为 `success()` + 前序步骤状态 + `decision == 'deploy'` + `backend_scope` 白名单强门禁（前端失败即中止后端发布，各模块成功后独立落盘版本状态，手工单模块发布绝不推进其他模块及 `.last-deployed-sha`）；`workflow_dispatch` 新增可选 40 位精确 `ref` 参数以支持显式人工回滚；同步加固 `scripts/release-backend.sh`（CI / `REQUIRE_EXPLICIT_SCOPE=true` 禁止空 `DEPLOY_SCOPE`、增补后端运行镜像 ID 核验）、`scripts/release-frontend.sh`（增补前端运行镜像 ID 核验）、`scripts/checkout-via-proxy.sh`（强制 40 位 SHA 校验）以及应急手动入口 `deploy-backend.yml` / `deploy-frontend.yml` 的分模块状态同步。
- **未改事项（有意保持不变）**：未触碰股票/ETF 业务代码、前端/后端业务逻辑、SQL 迁移与定时任务；B2–B6 留待后续独立批次逐批验证部署。
- **验证**：新增 `automation/tests/test_deploy_plan.py`（**26/26 PASS**，离线覆盖全部异常/重命名/300 文件截断/旧提交跳过/部分失败恢复/手动单模块/工作流契约场景），全套 Python 单元测试 **604/604 PASS**；Git Bash 实测 3 个 Shell 脚本 `bash -n` 语法全过且 6 组空/非法 `DEPLOY_SCOPE` / `TARGET_SHA` 负向用例全部安全拦截退出。

2026-12-29 · 完成「市场行情（`/market-quotes`）11 同质板块分类、多交易日板块轮动热力矩阵与历史日历复盘」全栈升级：
- **后端 11 同质板块与去重赛道引擎（零 DDL 变更、零新增外部爬取）**：
  - `MarketQuotesEtfCatalog` 保持既有 8 大分类向下兼容，新增 11 个同质轮动板块（将「海外与商品债」拆细为 `港股与中概`、`美日欧海外`、`黄金与商品`、`债券与固收`，消除异质资产涨跌相互抵消）及 `trackKey()` / `trackName()` 同指数赛道去重键（138 只旗舰 ETF → 108 条独立赛道）。
  - 新增 `MarketQuotesSectorDTO` 与纯规则引擎 `MarketQuotesSectorRules`：板块均涨跌与涨/平/跌分布按去重赛道代表等权计算（消除多只沪深300/军工/黄金姐妹 ETF 重复加权失真）；展开明细保留全部 138 只 ETF，汇总全板块成交额（今日实时精确值 / 历史日按收盘价×成交量×100估算）与交易所官方 T+1 净申赎（`etf_share_flow_daily`，缺失保持 `null` 不补 0）；轮动矩阵计算几何复利区间累计涨跌与胜/负日。
  - `MarketQuotesKlineRepository` 新增 `findDistinctTradeDatesAsc` 与 `findBetweenBatchAsc`，`MarketFlowRepository` 新增 `findEtfShareFlowsByDate`；`MarketQuotesService` 与 `MarketQuotesController` 开放 `GET /api/market-quotes/sectors/snapshot` 与 `GET /api/market-quotes/sectors/rotation`（纯历史查询 0 外呼直读 MySQL，交易日盘中自动叠合实时报价并标注「盘中临时」）。
- **前端四态看盘、热力矩阵与日历复盘**：
  - `MarketQuotesPage.tsx` 顶栏视图切换扩展为 `按板块分类 | 板块轮动 | 行情列表 | K线看盘`，支持 `?view=sectors|rotation` 直达与点击任一 ETF / 领涨领跌一键切入 `K线看盘`；盘中 45s 自动刷新在历史复盘态自动避让不打断复盘。
  - 新增 `SectorBreakdownTable.tsx`、`SectorRotationPanel.tsx`、`MarketQuotesSector.css`（100% 复用 `index.css` 语义 Token、0 硬编码色值）与纯函数工具 `sectorRotationHelpers.ts`；复用 `HistoryDatePicker` 提供历史复盘日历、前/后交易日步进、近 5/10/20/60 日热力矩阵与点击单元格联动展开当日全板块明细（含 `仅成长主线`、`仅持仓板块`、`持仓 N` 徽标与 `仅赛道代表` 切换）。
- **未改事项（有意保持不变）**：未新增或修改任何 SQL 迁移/表结构、筛选与估值阈值、限流策略及 `vite.config.ts` `manualChunks`。
- **验证**：后端 `MarketQuotesSectorTest` + `MarketQuotesServiceTest` + `SecurityConfigTest` 及 `screener`/`marketflow` 全套单测 **810/810 PASS**；前端 `npm run test` **26/26 PASS**、`npm run build` & `check-chunk-cycles`（**49 chunks / 0 cycles**）通过；CSS 硬编码色值与投研合规禁止词扫描均 **0 命中**。

2026-12-29 · 完成「第三轮精实版：阶段三真低估 vs 价值陷阱三层证据 + 阶段四前半段多日资金持续性/ETF 净申赎/股-ETF 共振 + 阶段四后半段干净样本门禁底座」：
- **阶段三 · 真低估 vs 价值陷阱三层研究证据（ETF + 个股全覆盖，零新增分类与阈值改动）**：
  - ETF 端：新增纯函数 `MarketPulseResearchAssembler` 并拓宽 `MarketPulseService` 本地长日线读取窗口（2000 天 / 1350 根，零外呼），批量零外呼读取 `etfResearch.earnings` 与长周期 3/5 年 CAGR 及回撤修复，直接复用 `EtfScreeningRules.assess` 六态输出 `ResearchEvidenceView`（长期质量 / 当前估值 / 短期催化三层证据与显式 `dataGaps`），挂载至 `/market-watch` 每张 ETF 卡片可展开三层证据条。
  - 个股与 ETF 通用端：新增纯函数 `ThreeLayerResearchBuilder` 挂接至 `CodeLookupV2Service`（零外呼补读单只 ETF 近 15 日官方净申赎），在不修改既有六维评分、决策与阈值的前提下向 `/code-lookup` 的 `DecisionCard` 透出统一三层研究证据卡与数据缺口说明（缺失绝不补 0）。
- **阶段四前半段 · 多日资金持续性与代表股/ETF 同步走强**：
  - `MarketFlowRepository.findRecentEtfShareFlowsBatch` 零外呼单次批量读取交易所官方 ETF 份额净申赎；`SectorMoneyFlowRules`/`SectorMoneyFlowService` 汇总行业 3/5/10 日资金流与关联旗舰 ETF 近 5 日官方净申赎/连申连赎天数，输出持续性标签（行业+ETF 双线持续流入 / ETF 逆势净申 / 行业活跃·ETF 反呈净赎 / 双线流出）与代表股-ETF 同步状态，同步接入 `/market-watch` 行业资金流面板与 ETF 卡片。
- **阶段四后半段底座 · 干净样本门禁、两套 T+N 口径分离与只读账本审计**：
  - `MarketPulseJournalService` 以 `2026-12-29` 为干净定稿分界日（`ruleVersion = pulse-v2-2026-12-29`），隔离门禁前历史旧行不混入胜率统计（只读保留零删改）；干净已结算样本未满 20 期时标记 `statsReliable=false`，前端改展示「干净样本积累进度（N/20）」进度条与口径声明，不展示误导性小样本胜率；开放只读 `GET /api/market-pulse/journal-audit` 供全库账本自检；`NewsRadarTrackBackfillService` 明确区分「新闻盘中昨收基准当日反应口径」与「收盘信号次日起 T+N 口径」。
- **验证**：新增 `MarketPulsePhase3And4Test` 并扩展 `CodeLookupV2JsonContractTest`，后端相关回归全绿；前端 `npm run test` **23/23 PASS**、`npm run build` + `check-chunk-cycles`（**49 chunks / 0 cycles**）通过；CSS **0 硬编码色值**、合规禁止词 **0 违规**。

2026-12-29 · 完成「市场观察、K 线终端、行业资金流、持仓自选与历史回测账本」一二阶段数据可信度治理与股票/ETF 联动升级：
- **第一阶段 · 8 项数据正确性与可靠性修复（P0/P1）**：
  1. **K 线防串标与规范身份绑定**：`MarketKlineTerminal.tsx` + `marketWatchHelpers.ts` 引入 `assetType + normalizedCode` 规范身份（彻底隔离 `SH000001` 上证指数与 `SZ000001/000001` 股票），切换失败/竞态时立即清空旧图与旧数据，仅在图表数据与当前标的完全匹配时开放击球价与提醒设置。
  2. **大盘成交额防虚假放量**：`MarketPulseRuleEngine.buildTurnover` 与 `MarketPulseService.enrichTurnoverTemperature` 在沪深任一实时成交额缺失、`<=0` 或日期不一致/滞后时，禁止将昨日全天成交额代入盘中时间曲线推算放缩量、全天预估与量能温度，改为 `historicalFallback=true` + 独立标注历史参考值。
  3. **资金流降级态透传与防混入**：`SectorMoneyFlowService` 与 `MarketPulseService` 透传交易日、采集时间与降级状态（`LIVE`/`FALLBACK_HISTORY`/`ALL_ZERO_INIT`/`UNAVAILABLE`），昨日归档与冷启动全零数据严禁冒充今日实时净流入（同步保护前端卡片与日报 Markdown）。
  4. **正式回测账本定稿门禁与盘中参考预览**：确立正式收盘归档为默认池信号唯一写入入口（阻断 `15:00:20` 盘中哨兵、普通刷新、盘中手动归档、周末/节假日访问抢先写入或覆写已定稿信号），保留池外自选 ETF 盘后 `>=15:05` `INSERT IGNORE` 跟踪；解耦 `T+1/T+3/T+5` 历史结算并强制精确交易日基准对齐（严禁行情缺失顺延基准）；校验 `sh000001` 与各 ETF 真实收盘报价时间（不再仅信系统日期回退）；修复固定 `"manual-admin"` 跨日去重键冲突并由数据库校验已定稿状态；统一前后端与 `automation/scripts/market_pulse_sync.py` 处理 6 种真实归档状态（`SAVED`/`ALREADY_FINALIZED`/`NOT_CLOSED`/`NON_TRADING_DAY`/`DATA_NOT_READY`/`FAILED`，Python 端补退避防刷）；新增只读 `GET /api/market-pulse/preview-report` 盘中参考预览。
  5. **午休/盘前自动恢复与全链路竞态保护**：`MarketWatch.tsx` 移除 `marketStatus !== 'TRADING'` 阻塞，按北京时间阶段切换与节流 `visibilitychange` 自动补刷大盘、顶栏盘中/盘前简报、行业资金流与个人持仓自选；将 `loadPulse`、后台任务回调及 `onSuccess` 缓存全部收敛到统一 `commitSnapshotIfFresh`（校验账号、自选签名、请求序号、任务批次与生成时间）。
  6. **PE 估值低位与价格低位严格分离**：`MarketPulseRuleEngine.evaluateQuadrant` 向后兼容新增 `metricBasis`（`PE_PERCENTILE`/`PRICE_1Y`/`NONE`）与 `priceZone`（不改动既有 `35/75` 与 `30/80` 阈值），无 PE 价格回退不再混入 `UNDERVALUED` 或「长线低估区」，前后端筛选、计数、标签与因子文案全面分离。
  7. **到价提醒真实状态与已停用不自动重启**：`WatchlistService` 保持数组返回契约并附加 `priceAlertStatus`/`priceAlertMessage`/`priceAlertId`/`externalPushReady`/`externalPushNote`，完整区分 `CREATED`/`ALREADY_ACTIVE`/`EXISTING_DISABLED`/`FAILED`，禁止吞异常假成功；`MarketKlineTerminal.tsx` 与 `PortfolioAnalyticsSection.tsx` 均不自动重启用户主动停用的提醒，改为明确提示并提供「重新启用提醒 / 保持关闭」按钮，同时如实提示总推送开关状态。
  8. **动态默认池与三态云端持仓防静默截断**：前端移除默认池硬编码、改由后端返回元数据与 `normalizeCustomCodesWithMeta` 先剔除 16 只默认池再限量 15 只；区分云端「有持仓 / 已清仓 / 查询失败」三态（清仓绝不复活 `localStorage` 旧持仓）；实盘持仓优先入池、超限明示截断列表、达上限拦截添加。
- **第二阶段 · 2 项股票与 ETF 联动增强**：
  1. **行业资金流 → 代表股 → 关联 ETF 联动**：`SectorMoneyFlowPanel.tsx` 将新浪 `leaderSymbol` 规范化剥离前缀并保留市场与 `STOCK` 类型（拒绝指数代码），点击行业「代表股」或关联 ETF 均可打开 `MarketKlineTerminal` 并在侧栏同组切换代表股与关联 ETF。
  2. **「我的股票与 ETF」实时观察区**：新增紧凑可折叠组件 `PersonalWatchStrip.tsx` 嵌入 `/market-watch`，按 `rawCode` 合并云端持仓与云端自选（兼容个股与 ETF，不将个股送入 ETF 专用研判规则），支持股票/ETF/近击球价筛选、异动/涨跌/浮盈/距击球价排序及直达 K 线、代码查询与提醒管理，并与手动/自动刷新及击球价保存联动。
- **未改事项（有意保持不变）**：未修改任何筛选/估值阈值、限流冷却策略、SQL 迁移顺序（0 DDL 变更）与 React `manualChunks`；第三、四阶段仅输出设计方案与只读数据覆盖评估，未改动既有评分引擎与历史账本存量记录。
- **验证**：后端定向 9 组单测 **60/60 PASS**、全套 Maven 单测 **1,377/1,377 PASS**（仅 2 个未改 SQL 的 Windows CRLF 既有对比测试）；前端 `npm run test` **23/23 PASS**、`npm run build` & `check-chunk-cycles`（**49 chunks / 0 cycles**）通过；Python `unittest` **578/578 PASS**；CSS 新增改动 **0 硬编码色值**、投研合规禁止词 **0 违规**。

## 已完成

- 2026-12-29：完成「市场观察、K 线终端、行业资金流、持仓自选与历史回测账本」一二阶段数据可信度修复（8 项）与股票/ETF 联动增强（2 项），并输出三四阶段设计方案与只读数据覆盖评估（零 DDL 变更、零阈值/限流修改、全量 DTO 向后兼容）。

- 2026-12-28：完成「股票与 ETF 投研全链路 12 项系统性治理与实盘闭环升级（ADR-044）」：
  - **P0（算法纠偏、防污染、沙箱加固、限流/控制面与合规）**：升级代码查询 V2 至 `code-lookup-v2-p8` 并更新 `code_lookup_analysis_rules.md`；修复 `MarketFlowRepository`/`PreMarketEtfService`/`MarketPulse*` 数据污染与 Demo 隔离；加固 `sandbox_ast.py`/`engine.py`/`sandbox_runner.py`/`PythonSandboxExecutor` 与 `BacktestDataService`/`PaperTradingService`；禁用 `MarketHttpClientConfig` 自动重试并细化 `MarketProviders` 冷却桶，全链路补齐 `ChinaTradingCalendar` 节假日门禁与 `FAIL_CLOSED` 推送闸门；拦截 AI 错误文案落库并同步 `init.sql` 与 `backend/sql/README.md`。
  - **P1（联动、持仓连续性、性能与 DAG 重排）**：增强 `PortfolioAnalyticsService`/`PortfolioWeeklyReviewService`/`TonghuashunHoldingsParser`/`CninfoAnnouncementService`；有界化全站后端内存缓存并消除 SQL 索引失效；修复 `MarketKlineTerminal`/`MarketFlowPage`/`MarketQuotesPage`/`IntradayBriefingPanel`/`NewsRadarPage` 竞态、性能与 CSS 语义化；重排盘后 `15:05–15:55` 定时任务 DAG 并重构 `/portfolio` 与 `/news-radar` 页面布局。
  - **P2（成长主线、K 线击球价闭环与 V33 纪律账本）**：扩展 `EtfScreeningRules`（`TURNAROUND_WATCH`）、`MarketQuotesEtfCatalog`/`SectorMoneyFlowRules`（13 大成长主线）与 `ScreenerAiCompareService`（ETF 横向排雷）；升级 `MarketKlineTerminal` 支持心理击球位虚线、PE 估值带开关与一键锚定设提醒；新增 `V33__portfolio_discipline_and_ledger.sql`、`PortfolioDisciplineSchemaRepair`、`PortfolioDisciplineRepository`/`Service` 及前端交易纪律/账本闭环。
  - **验证**：后端 1,361/1,361 PASS（排除 2 个未改文件 CRLF 既有测试）、前端 13/13 PASS + 生产构建 49 chunks / 0 cycles、Python 576/576 PASS、0 硬编码色值、0 合规禁止词。

- 2026-12-25：完成「K 线中长期区间高低点联动与全市场个股 / 国证 / 日经 PE 估值补全（ADR-043）」：
  - **中长期区间高低点联动与智能语义文案**：`GlobalBenchmarkKlineDTO.PositionTrendDiagnosis` 向后兼容新增 `reboundBasePrice`、`reboundBaseDate`、`reboundFromPostHigh`（标记先顶后底 vs 先底后顶）；前端 `globalKlineTransform.ts` 新增纯函数 `computeHorizonRangeStats` 与 `kline-measure.test.mjs` 单测，`MarketKlineTerminal.tsx` 实现底栏随 `1年 / 2年 / 3年 / 5年 / 全部` 同步联动（`120根` 锁近 1 年）并区分「距低反弹」与「高于低点」文案及悬停日期说明。
  - **个股与 ETF 全链路 PE 估值补全**：新增只读探针 `automation/scripts/verify_pe_sources.py`、国证官方客户端 `CnindexValuationClient`（`cnindex` 独立冷却桶）与日经官方客户端 `NikkeiValuationClient`（`nikkei` 独立冷却桶），更新 `MarketProviders`、`MarketQuotesEtfCatalog`（134 → 138 只、PE 覆盖 ≥121 只）、`KlinePeValuationResolver`（个股按需补全落库 + 亏损识别 + 国证日度累计 + 日经 10 年后台回补）、`MarketQuotesService` 与 `PortfolioService`。
  - **验证**：扩展 `GlobalBenchmarkKlineTest`、`KlinePeValuationResolverTest` 与 `MarketProvidersTest`，99/99 后端定向单测通过；前端 `npm run test`（9/9）、`npm run build`、`check-chunk-cycles`（48 chunks / 0 cycles）、探针脚本 `verify_pe_sources.py` 与合规禁止词扫描全绿。

- 2026-12-24：完成「产业商业化催化全链路捕捉、独立机器人 ETF 赛道与盘前多日共振/逆势吸筹（ADR-042，零新增推送）」：
  - **探针先行验证**：新增 `automation/scripts/verify_news_radar_sources.py`（禁用系统代理 `trust_env=False`、只读不重试），实测验证华尔街见闻 `us-stock-channel` / `hk-stock-channel` / `tech-channel`、东财 `102` 全球栏、新浪 `3` 公司/`4` 数据、量子位 RSS 与 IT之家 RSS 均返回 200（同时确认财联社公开 API 需签名故不绕过）。
  - **独立机器人 ETF 与产业商业化分级/极性升级**：`NewsRadarRuleEngine.TARGET_CATALOG`、`PreMarketEtfEngine.LONG_TERM_ELIGIBLE_CODES`、`MarketPulseRuleEngine.DEFAULT_ETFS`（追加末尾保持既有下标稳定）、`PortfolioBriefingEngine` 与 `ChatMarketFactsRetriever` 独立新增 `562500 机器人ETF`（兼容 `159530`/`159770`/`562360`，并排除扫地/客服机器人消费杂讯）；国家部委标准体系/建设指南/产业规划升格 `L1 产业政策`（168h / 7 天有效）；新增 `INDUSTRY_MILESTONE_WORDS` 识别进厂部署、量产交付、真机集中训练等里程碑升格 `L2 产业商业化`（重要度直达 64–78 分，进入置顶区与 DeepSeek AI 精标）并补齐产业偏暖动词与海外硬科技龙头跨市场映射。
  - **六源扩充 + 科技产业 RSS + 监控词入库豁免与提权**：`NewsRadarCrawlerClient` 扩充至 6 源并提升晚间防漏抓单页容量，新增纯 JDK 防 XXE 的 `fetchTechIndustryRss`（量子位 + IT之家硬科技白名单并严格拦截消费电子国补价/配件促销），在 `MarketProviders` 为 `em-7x24` / `stcn-7x24` / `tech-rss` 建立独立冷却桶；`NewsKeywordWatchRepository.listAllDistinctKeywords()` 打通 `NewsRadarService.crawlNow()` 与 `NewsRadarRepository.findUnrefinedHighPriority()`，命中监控词即豁免入库剪枝、打标 `监控词:` 并优先进入 AI 精标（不新增推送）；同步补齐 `automation/scripts/daily_report.py` 机器人/具身智能词库。
  - **盘前 7 日赛道多日共振 + 昨日 ETF 逆势资金吸筹与 09:05 静默补刷**：`PreMarketEtfDTO.OvernightSnapshot` 向后兼容新增 `sectorResonances` 与 `contrarianFlows`（零 DDL 变更）；`PreMarketEtfService` 零外呼补读近 7 日 L1/L2/监控词资讯，`PreMarketEtfEngine` 聚合跨日政策+产业落地+资金净申购共振以及昨跌 ≤-1.0% 却净申购 ≥+0.8 亿的逆势吸筹异动并喂入盘前决策与策略文案；`MarketFlowScheduler` 在 `09:05` 官方 ETF 份额终值同步后静默补刷今日盘前归档（保留既有 AI 策略且绝不推送）；前端 `PreMarketBriefingPanel` 新增双栏共振/逆势吸筹雷达区（0 硬编码色值、0 合规禁止词），`NewsRadarPage` 将 `562500` 加入「热门高频」。
  - **验证**：扩展 `NewsRadarRuleEngineTest`、`NewsRadarCrawlerClientTest`、`PreMarketEtfEngineTest` 与 `MarketProvidersTest`，全套后端单测、前端 `npm run test` / `npm run build` / `check-chunk-cycles` 与 Python `test_daily_report.py`（45/45）全绿。

- 2026-12-23：完成交易日「盘中实时 ETF 作战简报（09:00 → 15:00）」与昨日收评滞留修复（ADR-041）：
  - **V29 持久化表与启动自愈**：新增 `backend/sql/V29__intraday_etf_briefing.sql`（同步 `init.sql`）及 `IntradaySchemaRepair` / `IntradaySchemaRepairRunner`（`@Order(-3)`），幂等补建 `intraday_etf_briefing`（按 `trade_date` 唯一主键，零 MySQL 8.0 保留字）；本地 Docker MySQL 8.0 实测建表验证通过。
  - **盘中实时规则引擎、编排服务与分节调度**：新增 `com.ai.daily.intraday` 包（`IntradayBriefingDTO`、`IntradayBriefingEngine`、`IntradayBriefingRepository`、`IntradayBriefingService`、`IntradayBriefingScheduler`、`IntradayBriefingController`），并在 `SecurityConfig` 开放 `/api/intraday-briefing/**`；严格截取 `今日 09:00 → 此刻（上限 15:00）` 五源新消息（不混入隔夜旧闻），实时聚合 30 只主流 ETF 四档盘中定性（🔥 催化走强 / 👀 低位承接 / ⚡ 冲高·溢价预警 / 🛡️ 利空防守）与「今早盘前预判 vs 盘中实时兑现」对照表；盘中 2 分钟内存热聚合零 DeepSeek 费用并自动保留当日已落库 AI 策略，`11:35` 午间复盘 / `14:25` 尾盘决断自动触发五源拉新 + DeepSeek 研判 + 企微 4096 字节紧凑推送，`15:05` 自动静默定稿收盘归档。
  - **修复昨日收评在盘中滞留置顶**：`MarketPulseRuleEngine.pickSpotlightNews` 与 `buildRuleMarketHeadline` 对非当日 `A股收评/午评/早评` 与隔日旧闻降权避让，当今日已有新鲜快讯时不再将昨日 `15:02 A股收评` 固定置顶在「大盘点评 · 核心要闻」与「今日主线」。
  - **独立双按钮前端交互**：新增 `frontend/src/api/intradayBriefing.ts`、`IntradayBriefingPanel.tsx` 与 `IntradayBriefingPanel.css`（100% 复用 `index.css` 语义 Token、0 硬编码色值），在 `/market-watch` 顶部以「🌅 盘前 ETF 作战简报」与「⚡ 盘中实时作战简报」两个独立按钮切换展示（互不混放，交易日 09:00–15:30 默认展示盘中面板），支持 5 分钟静默滚刷、当日新闻筛选、盘前兑现对照、历史日期回看、一键 `看K线` 联动 `MarketKlineTerminal` 及管理员手动刷新/推送。

- 2026-12-23：完成「市场行情独立页面（`/market-quotes`）与全站统一专业 K 线终端（ADR-040）」：
  - **后端通用全市场行情与 K 线服务**：新增 `MarketQuotesDTO`、`MarketQuotesService` 与 `MarketQuotesController`（在 `SecurityConfig` 开放 `/api/market-quotes/**` 给全部已登录用户），提供 `/board`（9 大核心指数 / 40+ 主流 ETF / 16 只龙头个股 / 12 项全球跨市场 30s 缓存实时看板）、`/search`（融合全球 12 项 + 核心指数 + 指数池 + 本地 5,000+ `md_instrument` + 腾讯 smartbox 拼音联想 + 6 位代码直达）与 `/kline`（四合一全历史日 K 接口：全球指标直通 `GlobalBenchmarkKlineService`，个股/ETF/指数优先本地数仓、不足时温和走腾讯前复权翻页拉取并叠合实时报价，复用 `GlobalBenchmarkKlineRules.buildInstrumentView` 输出 1Y/3Y/5Y/全历史分位与均线结构）。
  - **全站统一 `MarketKlineTerminal` 交易终端组件**：抽离 `MarketKlineTerminal.tsx` + `MarketKlineTerminal.css` 支持 `modal`（Portal 挂载 + `⤢ 放大窗口` + 浏览器原生 `requestFullscreen()` 真全屏 + `F`/`Esc` 快捷键）与 `embedded`（页面直嵌）双模式；支持左侧实时过滤 + 全市场代码远程查找、日/周/月 K 聚合、`MA5/10/20/40/60` 与成交量/振幅副图、持仓成本虚线开关（`☑ 成本线`）、实时十字线 HUD 及键盘 `↑/↓` 换标的与 `←/→` 逐根步进。
  - **三大入口全面贯通**：侧边栏于「成交与资金」与「ETF 精选」之间新增 `/market-quotes`（「市场行情」，含多分组标签、顶部代码/名称查 K 线栏及「行情列表 / K 线看盘」双视图，同步接入 `CommandPalette`）；`/portfolio`（「我的持仓」）每行新增「看K线」入口（且点击现价格即可打开），左侧自动列出全部实盘持仓并绘制持仓成本线；`/market-watch`（「市场观察」）的 6 大 A 股指数卡片、12 项全球风向与 ETF 卡片统一接入同组联切看 K 线。
  - **验证**：新增 `MarketQuotesServiceTest` 并扩展 `SecurityConfigTest`，后端单测全绿；前端 `npm run test`、`npm run build`、`check-chunk-cycles`、CSS 硬编码色值扫描与合规禁止词扫描全绿。

- 2026-12-23：完成「全球与跨市场风向 12 项全历史日 K 持久化与交互式位置趋势弹窗（ADR-039）」：
  - **V28 持久化表与启动自愈**：新增 `backend/sql/V28__global_benchmark_kline.sql`（同步 `init.sql`）与 `GlobalBenchmarkSchemaRepair` / `GlobalBenchmarkSchemaRepairRunner`（`@Order(-4)`），幂等补建 `global_benchmark_daily`（主键 `(symbol, trade_date)`，支持 6 位小数精度兼容离岸人民币汇率）；`GlobalBenchmarkKlineRepository` 采用 500 行分块多行批量 `INSERT ... ON DUPLICATE KEY UPDATE`，5 万余根全历史日 K 写入仅需秒级。
  - **零付费全历史抓取与防误封隔离**：新增 `GlobalBenchmarkKlineClient`（显式关闭系统代理 `ProxySelector.of(null)`，不消耗东财共享配额），覆盖新浪美股（纳指 5,780 根 / 标普 5,783 根 / 费城半导体 3,252 根 / 中国金龙 1,881 根）、腾讯港股多页翻页（恒指 1989 至今 9,402 根 / 恒生科技发布日至今 1,580 根）、新浪国际期货（富时 A50 2,593 根 / 布伦特原油 2,587 根 / 纽约黄金 2,589 根 / 日经期指 2,235 根，带 OHLC 包络清洗）及新浪外汇（美元指数 1985 至今 10,636 根 / 离岸人民币 3,162 根）；`GlobalBenchmarkKlineService` 支持本地库优先读 + 实时快照当日预览柱叠合、首次启动表空异步回补、工作日 `08:30` / `15:40` 增量调度及管理员单标的按需追平（15 分钟冷却防重），并在 `MarketPulseController` 开放 `GET /api/market-pulse/global/{symbol}/kline?range=3m|1y|3y|5y|all` 与管理员专属 `POST /api/market-pulse/global/sync`。
  - **全序列均线/多周期分位规则与专业交易终端看盘弹窗**：新增纯函数 `GlobalBenchmarkKlineRules`（在全历史序列上先计算 `MA5 / MA20 / MA60` 再截窗，输出 `1Y / 3Y / 5Y / 全历史` 四维价格分位、近 1 年高点回撤/低点反弹、5/20/60 日累计涨跌、均线趋势、关联 ETF 导航及美元/离岸人民币反向风险提示）；前端新增 `globalKlineTransform.ts` 与专业交易终端风格的 `GlobalBenchmarkKlineModal.tsx`（在 `index.css` 增设 `[data-kterm='dark'|'light']` 独立深浅画布语义 Token、`MarketWatch.css` 0 硬编码色值），支持左侧可搜索/可收起 12 项实时品种栏、日/周/月 K 线本地聚合、`全部/5年/3年/2年/1年/120根/回到最新` 无缝缩放、MA(5/10/20/40/60) 与成交量/振幅副图双主副图、实时十字线 OHLCV/MA 读数 HUD、独立浅色/深色切换、全屏看盘（`Esc`）、键盘 `↑/↓` 换品种与 `←/→` 逐根翻看，以及右侧可收起位置简报与关联 ETF 直达。
  - **验证**：新增 `GlobalBenchmarkSchemaRepairTest` 与 `GlobalBenchmarkKlineTest` 并扩展 `MarketPulseServiceAndControllerTest`，30/30 后端单测通过；本地 Docker MySQL 8.0 实测自愈建表 + 12/12 全历史 51,480 根 12 秒落库与读回诊断全绿；前端 `npm run test`、`npm run build`、CSS 硬编码色值扫描与投研合规禁止词扫描均 0 命中。

- 2026-12-23：扩展「全球与跨市场风向」栏与跨市场决策联动（新增 5 项免费实时指标）：
  - **行情接入与解析**：`MarketPulseRuleEngine.GLOBAL_BENCHMARKS` 扩充至 12 项（美股隔夜纳指/标普、全球芯片费城半导体 `gb_sox`、中概隔夜中国金龙 `usHXC`、港股恒指/恒科、亚太日经225 `znb_NKY`、富时 A50、能源地缘布伦特原油 `hf_OIL`、商品避险纽约黄金、美元指数 `DINIW`、离岸人民币）；`MarketPulseClient` 同步补齐腾讯 `usHXC` 与新浪 `gb_*` / `znb_*` / `DINIW` 解析分支并扩展 `MarketPulseAdvancedFeaturesTest` 逐字段回归测试。
  - **盘前简报与持仓研判联动**：`PreMarketEtfEngine` 接入中国金龙（→ `513050`/`513180`）、费城半导体（→ `512480`/`588000`/`515070`）、布伦特原油大幅波动 ≥2%（→ `159981` 及地缘避险提示 `518880`）、美元指数反向风险偏好（→ `513180`/`518880`）；`PortfolioBriefingEngine` 同步补齐 5 项新指标及 `恒指` 简称对个人持仓的逐只映射。

- 2026-12-23：修复手机同花顺持仓截图导入同名 ETF 错配假暴跌警报，并补齐多图合并去重能力：
  - **全量同名候选召回 + 腾讯实时现价交叉消歧**：重构 `PortfolioService.buildLocalNameLookup()` 改为多候选索引（去基金公司后缀归一化、同花顺手机截断名如 `机器人E`→`机器人ETF` 与常见别名如 `地产ETF`/`房地产ETF`、`恒指科技`/`恒生科技`、`中概互联`/`中概互联网`、`300ETF`/`沪深300ETF`、`基建50`/`基建ETF` 扩展），新增 `enrichAndDisambiguatePreview` 批量拉取候选腾讯实时价（回退数仓收盘价），按截图现价（或 `参考市值/份额`）自动锁定误差最小代码，偏差 >8% 或存在多只近价候选时标 `WARNING` 并透出 `candidates` 候选列表。
  - **识图 Prompt 与自由文本解析加固**：`PortfolioVisionOcrClient` 识图 CSV 表头新增 `现价` 列并明确四列语义与顶部简写「可用」余额提取；`TonghuashunHoldingsParser` 修复自由文本分词被千分位金额逗号（如 `3,990.00`）误拆、无 `+` 号正盈亏（如 `45.30`）误当成本价以及顶部简写 `可用 542.87` 漏提三处缺陷。
  - **盘面体检防误报保护**：`PortfolioRules.evaluate()` 新增导入券商隐含单价 vs 实时价偏差 ≥22% 的 `CODE_MISMATCH` 识别，避免已落库错配标的继续误报「浮亏触及复核线」或假浮盈。
  - **前端多图批量上传/连续粘贴与候选切换**：`TonghuashunImportModal.tsx` 支持 `multiple` 一次选多张或连续 `Ctrl+V` 追加滚动截图（按代码/简称自动去重不翻倍、保留首页可用现金），预览表新增「截图价 / 实时价」偏差列与同名候选一键切换下拉框（`PortfolioPage.css` 100% 复用语义色 Token）。

- 2026-12-22：完成交易日「盘前 ETF 作战简报」与市场观察精准度全栈升级（ADR-038）：
  - **市场观察五源降噪打通与误匹配根治**：`MarketPulseService` 接入 `NewsRadarRepository` 优先消费五源去重/硬噪音拦截/AI 精标后的逐 ETF 映射；`MarketPulseRuleEngine` 复用 `NewsRadarRuleEngine` 的硬噪音门禁（新增体育局假赌黑/饭圈/科普杂讯）、纯海外主体隔离（杜绝菲律宾证监会误贴券商 ETF）、ASCII 词边界与标题优先门槛，禁止泛收评倒灌非宽基 ETF，并在 `PRE_OPEN` 盘前时段停止用昨日收盘跌幅/上影线误杀隔夜新利好；`PortfolioBriefingService` 与 `PortfolioBriefingEngine` 同步修复盘前窗口为 `ChinaTradingCalendar.previousTradingDay(targetDate) 15:00` 区间查询并完整保留 `impacts` 映射。
  - **纯 ETF 盘前决策引擎、V27 归档表与反夕阳护栏**：新增 `backend/sql/V27__pre_market_etf_briefing.sql`（同步 `init.sql`）与 `PreMarketSchemaRepair` / `PreMarketSchemaRepairRunner` 幂等补建 `pre_market_etf_briefing` 与 `pre_market_etf_pick_track`；新增 `com.ai.daily.premarket` 包（`PreMarketEtfDTO`、`PreMarketEtfEngine`、`PreMarketEtfRepository`、`PreMarketEtfService`、`PreMarketEtfScheduler`、`PreMarketEtfController`）并在 `SecurityConfig` 接入 `/api/pre-market/**`；零持仓门槛覆盖全市场 30 只主流 ETF，融合隔夜五源精标资讯、隔夜外盘、`/market-flow` 昨日真实资金流与官方 ETF 份额净申赎、今日高星宏观日程、本地估值/3 年 CAGR 与实时 IOPV 溢价，清晰输出「长短共振 / 短线波段催化（1–2 周）/ 长线低估配置（6–24 月）/ 今日避坑防守」，并落实周期/弱势赛道长线熔断护栏与企微 4096 字节防截断紧凑推送。
  - **09:26 集合竞价防追高哨兵 & 15:35 T+0/T+3/T+5 事后验证账本**：交易日 `09:26` 对今早进入关注榜的 ETF 拉取单次腾讯批量报价核验高开幅度与实时溢价并回写前端卡片（仅竞价透支/高溢价时发预警）；交易日 `15:35` 零外呼结算 T+0/T+3/T+5 实际涨跌幅与胜率统计。
  - **盘前作战台前端与体验修复**：新增 `frontend/src/api/preMarket.ts`、`PreMarketBriefingPanel.tsx` 与 `PreMarketBriefingPanel.css`（100% 复用 `index.css` 语义 Token、0 硬编码色值）嵌入 `/market-watch` 顶部，并在首页 `InvestmentCockpitStrip.tsx` 增加盘前直达摘要条；修复 `/market-watch` 卡片中部留白（`align-items: start` + 移除 `margin-top: auto`）、将截断新闻标题 `#标签` 改为结构化研判因子标签，并打通云端实盘持仓与云端自选池联动。

- 2026-12-15：完成「每日成交量与真实资金流账本（`/market-flow`）」全栈落地（ADR-037）：
  - **数据源探针先行验证**：新增 `automation/scripts/verify_market_flow_sources.py`（关闭系统代理 `trust_env=False`、不碰东财 `clist`），实测校验搜狐指数日线（268 交易日）、上交所官方 ETF 份额（全量 943 只 + 支持按 `STAT_DATE` 回溯）、深交所官方 ETF 份额（元数据精确披露日 + 36KB XLSX 全量 781 只精确到份）、东财数据中心两融汇总（`RPTA_RZRQ_LSHJ`）与港股通南向资金（`RPT_MUTUAL_DEAL_HISTORY`，百万港元）全部返回 200 且通过算术等式核验。
  - **V26 账本表结构与启动自愈**：新增 `backend/sql/V26__market_flow_ledger.sql`（同步 `init.sql`）与 `MarketFlowSchemaRepair` / `MarketFlowSchemaRepairRunner`，幂等补建 `market_flow_daily`、`etf_share_flow_daily` 与 `market_sector_flow_daily`，缺失一律留 `NULL`、分源独立 `COALESCE` 合并。
  - **后端采集、零外呼聚合与自动调度**：新增 `com.ai.daily.marketflow` 包（`MarketFlowDTO`、`MarketFlowRules`、`MarketFlowClient`、`MarketFlowRepository`、`MarketFlowService`、`MarketFlowScheduler`、`MarketFlowController`），在 `MarketProviders` 新增 `sse-official` / `szse-official` 独立限流冷却桶，在 `SecurityConfig` 接入 `/api/market-flow/**` 鉴权（只读接口 100% 零外呼开放给管理员与公开 Demo，同步/回补限定仅管理员）；实现纯 JDK 防 XXE 深交所 XLSX 解析、大规模 ETF 拆分跳变拦截、本地零外呼行业/ETF 赛道成交拥挤度聚合及工作日 09:05 / 15:40 / 19:30 自动调度。
  - **前端四页签研究看板**：新增 `frontend/src/api/marketFlow.ts` 与 `frontend/src/pages/marketFlow/`（`MarketFlowPage.tsx`、`MarketFlowPage.css`，100% 复用 `index.css` 语义 Token、0 硬编码色值），接入侧边栏「投研与行情 → 成交与资金」、`CommandPalette`（`Ctrl+K`）、「市场观察」快捷入口及全局后台任务中心（`backgroundTasks.ts`），提供全市场成交额/量能温度计与 CSV 总账导出、ETF 资产类别净申赎/Top 12 申赎榜与单只 ETF 份额走势下钻、A股行业/ETF 赛道拥挤度与单行业占比曲线、两融余额/融资净流入与港股通南向双图分析。

- 2026-12-13：ETF 研究首版（ADR-036）。本地已完成 ETF 专用筛选、同指数对比、收盘折溢价与份额记录、日度净申赎本地导入、轮动简报、跨资产定投与再平衡模拟及回测稳健性对照。已修正收盘记账、基准取价、持仓穿透覆盖、复盘截止日与条件收益中位数。

- 2026-12-13：完成全站耗时任务后台化与跨页无感保活中心（ADR-035）：
  - **全局后台任务底座**：新增 `frontend/src/utils/backgroundTasks.ts`（`useSyncExternalStore` 全局任务表 + 在途 Promise 防重复点击去重 + 用户作用域页面状态缓存 `pageStateCaches` + 账号切换/登出自动隔离清空）。
  - **全站统一状态感知**：新增 `BackgroundTaskDock.tsx`、`BackgroundTaskDock.css`（0 硬编码色值）与 `TaskStatusBanner.tsx` 并接入 `App.tsx`，提供顶栏全局任务胶囊与下拉任务中心、侧边栏导航项「运行中 / 已完成 / 异常」动态角标、跨页完成右下角浮层直达提醒以及各页面内实时运行/完成状态横幅。
  - **全站 8 大页面 20+ 耗时功能接入**：完整覆盖「低估精选」（实时筛选/换一批/AI 横向排雷对比 + 条件与结果跨页保留）、「我的持仓」（三时段新闻政策研判/AI 组合深度诊断/AI 复盘周报/补齐历史/校准分类/同步巨潮公告）、「实时资讯」（多源实时爬取/定向深挖/AI 聚焦总结/AI 语义精标/T+N 涨跌幅回填）、「策略回测」（沙箱回测/AI 生成改码/模拟盘核算 + 编辑草稿跨页保留）、「市场观察」（实时抓取刷新/归档今日日报）、「代码查询」（深度加载/`syncPending` 后台轮询保活/AI 综合简报）、「AI 对话」（问答生成与会话消息跨页保留）以及「内容增长」（爆款拆解/选题/改稿）与「店铺分析」（AI 经营日报）。

- 2026-12-13：修复低估精选（`/stock-pick`）「开始筛选」冷启动/限流时易超时并笼统报「筛选请求失败，请稍后重试」的稳定性缺陷：
  - **后端日线并发熔断早停与耗时预算保护**：`StockScreenerService.fetchKlines` 为东财日线批量抓取新增「首次限流立即熔断早停 + 连续 4 次失败早停 + 20s 预算上限」，避免短名单 50–60 只个股全部排队超时并加深 IP 封禁；`fetchStockKlinesFromTencent` 新增遇限流早停与 25s 预算上限；`EtfResearch.backfillMissingStockData` 为同步按需补齐多期财报与 PE 历史增加 15s 墙钟时间预算；`ScreenerPrefetchPolicy` 新增日期感知 `canReadFromDb(readEnabled, today, now)`，周末与法定节假日全天复用本地收盘预取库，避免休市日 09:30–15:00 误打实时全市场快照。
  - **前端超时对齐与精准报错**：`StockPick.tsx` 将 `POST /stock-screener/scan` 请求超时由默认 60s 放宽至 120s（与 `frontend/nginx.conf` 对齐），并在异常分支明确区分请求超时、502/504 网关超时/服务重启、401 失效与断网提示。
  - **验证**：扩展 `ScreenerPrefetchPolicyTest`、`StockScreenerServicePrefetchReadTest` 与 `StockScreenerServiceTest`，相关后端单测与前端 `tsc` / `vite build` 全绿。

- 2026-12-13：完成投研全链路 9 项闭环增强与实盘护城河升级（ADR-034）：
  - **V24 增量表与免打扰基座**：新增 `V24__invest_closed_loop_upgrade.sql`（同步 `init.sql`）与 `InvestClosedLoopSchemaRepair` / `InvestClosedLoopSchemaRepairRunner`，自动幂等补建 `user_watchlist_item`、`market_cninfo_announcement`、`quant_paper_nav_daily`、`user_news_keyword_watch` 四张表及 `user_portfolio_account` 夜间免打扰列。
  - **第一批闭环加固（#1~#4）**：`ChatMarketFactsRetriever` 与 `ChatServiceImpl` 零外呼向正式登录用户注入云端实盘持仓上下文与近期命中资讯（Demo 隔离），`Chat.tsx` 来源卡片支持直跳 `/portfolio` 与 `/news-radar`；`MacroCalendarMonitorService` 新增 DB 持久化配额与 ≥3 星已落地事件命中持仓自动速报直推；`PortfolioMonitorScheduler` 新增交易时段每 5 分钟轻量条件预警巡检；`NewsRadarBreakingAlertService` 与 `MacroCalendarMonitorService` 接入夜间免打扰窗口（可于 `/portfolio` 设置弹窗自定义起止小时），`PortfolioAnalyticsService` 与 `PaperTradingService` 统一接入 `PushLogService` CAS 落库审计。
  - **第二批实盘利器（#5~#7）**：新增 `PortfolioLookthroughService` 与 `/portfolio`「底层重仓穿透」Tab，零外呼聚合穿透多只 ETF 与直持个股识别重叠重仓暴露；新增 `WatchlistService` 与「云端自选池」Tab（支持一键迁移浏览器旧自选上云、设心理击球价自动建到价提醒、联动 `PortfolioAnalyticsService` 未持仓实时盯盘及 `/news-radar`「含云端自选」一键过滤）；新增 `AddPositionCalcModal.tsx` 在持仓明细行提供一键补仓/摊低成本与回本测算。
  - **第三批护城河（#8~#9）**：新增 `CninfoAnnouncementClient` / `CninfoAnnouncementService`（独立 `cninfo-ann` 冷却桶、工作日 18:10 定向低频拉取与「巨潮公告防雷」Tab，精准识别业绩预告、增持回购、分红、减持与监管立案并滤除水公告）；新增 `PaperNavRepository` 与 `/strategy-lab` 模拟盘「样本外净值曲线」对比图；新增 `NewsKeywordWatchRepository` 与 `/news-radar`「自定义主题雷达」关键词监控条。
  - **验证**：新增 `InvestClosedLoopSchemaRepairTest` 与 `InvestClosedLoopUnitTest`，后端全套单测、前端 `tsc --noEmit` / `vite build` / `check-chunk-cycles`、CSS 硬编码色值扫描与合规禁止词扫描全绿。

- 2026-12-13：完成实时资讯高信噪比提纯、五源矩阵升级与分时段智能节流（ADR-033）：
  - **五源权威快讯矩阵与源头瘦身**：`NewsRadarCrawlerClient` 移除新浪噪音最大的综合流 `tag_id=0`（保留 A股/宏观/行业/国际），新增「证券时报·人民财讯 7×24」（`stcn-7x24`，自带 `isRed`/`isTop` 标红）与「东方财富 7×24 要闻」（`em-7x24`，独立资讯 CDN `np-weblist.eastmoney.com`，仅抓 101 焦点 + 103 股市，自带 `titleColor` 标红与 `stockList` 个股代码，与 `push2` 行情完全隔离）。
  - **双层降噪门禁、防误贴规则与存量噪音清扫**：`NewsRadarRuleEngine` 新增 `isHardNoise`、`shouldKeepOnIngest`、`isHighValue`、纯海外非中资事件隔离、海缆/手稿/消费投诉专项场景排除、ASCII 英文词边界校验（杜绝 `AIRBUS`/`DETAIL`/`RAIL` 误中 `AI`）、标题优先与正文频次门槛及高相关（`>=76`）持仓命中判定，同时修复跨源合并丢失 `stockCodes` 的缺陷；`NewsRadarService.purgeStoredNoise` 与 `NewsRadarRepository.deleteNoiseByIds` 自动清扫历史库残留噪音。
  - **分时段节流与前端默认高价值视图**：复用 `ChinaTradingCalendar` 按交易日盘中 3 分钟 / 晚间 8 分钟 / 凌晨与周末及法定节假日 15 分钟自动节流；`GET /api/news-radar/feed` 与 `AiSummaryRequest` 新增 `highValueOnly`（默认 `true`）及 `filteredNoiseCount` 统计，前端 `NewsRadarPage.tsx` 默认开启「精简高价值（已滤杂讯 N 条）」并支持一键展开全部原始流。
  - **验证**：扩展 `NewsRadarCrawlerClientTest`（人民财讯 + 东财 7×24 解析）与 `NewsRadarRuleEngineTest`（真实截图噪音拦截、纯海外隔离、英文词边界、分时段/节假日节流全覆盖），后端测试、前端构建、CSS 硬编码色值与合规禁止词扫描全绿。

- 2026-12-13：完成「事前预警」重磅财经日历事后监督与已发生重大事件复盘功能（ADR-032）：
  - **监督归档表与启动幂等补建**：新增 `V23__macro_calendar_monitor.sql`（同步 `init.sql`）并扩展 `NewsRadarSchemaRepair` / `NewsRadarSchemaRepairRunner`，自动补建 `macro_calendar_event` 表记录日程从 `UPCOMING` → `PENDING_RESULT` → `SETTLED` 的完整监督状态。
  - **事前预警严格仅展示未来大事件 + 后端自动监督引擎**：升级 `MacroCalendarService` 使「未来 7 天重磅财经日历」严格剔除已到期或已公布日程并透出已发生监督计数；新增 `MacroCalendarRepository`、`MacroCalendarRuleEngine` 与 `MacroCalendarMonitorService`，每 15 分钟自动巡检并开放 `GET /api/news-radar/calendar/occurred` 与 `POST /api/news-radar/calendar/monitor`（Demo 只读拦截），融合官方实际值 vs 预期/前值、本地三源 7×24 快讯匹配、华尔街见闻时间窗报道核验及 DeepSeek 精标（带违规词拦截与纯规则兜底），客观产出事件结果、对股市整体利好/利空方向及拆分的利好/利空 ETF 列表。
  - **前端红框入口与已发生重大事件复盘弹窗**：更新 `frontend/src/api/newsRadar.ts`、`NewsRadarPage.tsx`、`NewsRadarPage.css` 并新增 `OccurredCalendarModal.tsx`（0 硬编码色值、0 违规禁止词），在事前预警头部「收起日历」左侧新增带数量角标的「已发生重大事件」按钮与「事后监督中」状态指示；弹窗支持按「指定某天 / 快捷日期 / 近 7·14·30 天」+「单选/多选 ETF（含名称/代码搜索、姐妹 ETF 别名映射与按所选 ETF 独立利好/利空筛选）」+「股市多空方向 / 仅看命中持仓 / 事件关键词」多维精准回查与一键监督核查，清晰展示事件公布结果、对股市利好/利空判定以及双栏「利好 ETF / 利空 ETF」具体标的与传导理由。
  - **验证**：新增 `MacroCalendarMonitorTest` 并扩展 `NewsRadarSchemaRepairTest`，CSS 硬编码色值与投研合规禁止词扫描全绿。

- 2026-12-13：完成全站 12 项精修加固与体验跃迁升级（ADR-030 / ADR-031）：
  - **第一波精准修复与性能优化（ADR-030）**：`PortfolioAnalyticsService.buildNavCurve` 升级为份额法时间加权净值（TWR，免疫银证转账与提现干扰）；`PortfolioPage.tsx` 新增 A 股交易时段 60s 自动静默刷新并将饼图迁至按需 `<EChart>`（消除全量 ECharts 引入并支持深浅主题同步），`vite.config.ts` 配置 `manualChunks` 稳定拆包；`NewsRadarAiRefiner` 改为 `ai_refined` 三态（`0/1/2`）与数据库持久化配额防重复扣额，`NewsRadarBreakingAlertService` 接入 `PushLogService.claimScheduled` CAS 持久化防重；`NewsRadarCrawlerClient` 补齐定向深挖 `stockCodeHints`，`NewsRadarTrackBackfillService` 支持纯 A 股个股前复权 T+1/T+3 回填；`PushDispatchConfig` 定时调度池扩至 8 线程，`docker-compose.yml` 补齐 `backend`/`frontend` 健康检查与环境变量透传，`WarehouseHealthService` 与 `Admin.tsx` 补齐资讯库/AI 精标配额/模拟盘运行态监控。
  - **第二波体验跃迁功能（ADR-031）**：新增 `InvestmentCockpitStrip.tsx` 升级首页 `/` 为「今日投研总控驾驶舱」；新增 `PortfolioWeeklyReviewService`（周五 16:00 自动推送 + `/portfolio`「周度复盘周报」Tab）；新增 `GET /api/news-radar/track-stats` 与 `/news-radar` 近 30 天重磅新闻 T+1/T+3 事后兑现统计看板；新增全站 `Ctrl+K` / `⌘K` 快捷投研指令框 `CommandPalette.tsx`；在 `/strategy-lab` 模拟盘卡片内接入「策略目标权重 vs 我的实盘占比偏差对照」。
  - **验证**：新增 `PortfolioWeeklyReviewServiceTest` 并扩展 `PortfolioAnalyticsServiceTest`（TWR 转账免疫测试）与 `NewsRadarTrackBackfillServiceTest`（纯个股回填与胜率聚合测试）；前后端测试、生产构建、CSS 硬编码色值扫描与合规禁止词扫描全绿。

- 2026-12-12：完成股票与 ETF 投研全链路十大优化升级（三批落地：ADR-027 / ADR-028 / ADR-029）：
  - **第一批（ADR-027 · 信息孤岛打通与全天候预警）**：新增 `V21__news_radar_ai_and_calendar.sql`（同步 `init.sql`）与启动自动补列；`ChinaTradingCalendar` 接入 2025–2027 中国 A 股法定节假日门禁；`PortfolioBriefingService`、`ChatMarketFactsRetriever` 与 `/code-lookup` `LivePulseStrip` 全面接入三源持久化库 `market_news_item`（支持跳转 `/news-radar?target=CODE`）；新增 `NewsRadarAiRefiner`（每日 40 条 L1/标红 DeepSeek 语义精标）、`NewsRadarBreakingAlertService`（持仓 L1 突发高门槛即时直推）与 `MacroCalendarService`（未来 7 天重磅财经日历 + 盘前 48h 预警）。
  - **第二批（ADR-028 · 实盘复盘与风控中心）**：新增 `V22__portfolio_analytics_and_alerts.sql`（同步 `init.sql`）与 `PortfolioSchemaRepair` 补建三张分析表（每日净值快照、自动 diff 交易流水、单标的条件预警，总计 7 张持仓表）；新增 `PortfolioAnalyticsService` / `PortfolioAnalyticsRepository` 与 `/api/portfolio/analytics`、`/alerts`、`/what-if`；在 `PortfolioService` 导入/改仓时自动 diff 记账，交易日 15:20 自动拍收盘净值快照、盘中自动触发条件预警推送；新增前端四 Tab 复盘区 `PortfolioAnalyticsSection.tsx`（含个人净值 vs 沪深 300 `<EChart>` 与调仓沙盘相关性对比）。
  - **第三批（ADR-029 · 量化模拟盘、任意 A 股资讯与 AI 横向排雷）**：新增 `PaperTradingService` 与 `/strategy-backtest/portfolio-etfs`、`paper-toggle`、`paper-run`，交易日 15:25 自动运行模拟盘信号并推送调仓提醒，`/strategy-lab` 新增模拟盘看板与「一键导入我的实盘持仓 ETF」；`NewsRadarService` 接入 5,000+ 本地 A 股库开放 `/news-radar/search-stocks`，新增 `NewsRadarTrackBackfillService` 在 15:30 零外呼回填 L1/L2 新闻 T+1/T+3 真实涨跌幅并在卡片/时间线/弹窗展示；新增 `ScreenerAiCompareService` 与 `/stock-screener/ai-compare`，在 `/stock-pick` 实现一键融合多期财报与近 7 日多源新闻的 DeepSeek 前 8 只横向排雷对比。
  - **验证**：新增 `Batch1IntegrationUnitTest`、`PortfolioAnalyticsServiceTest`、`PaperTradingServiceTest`、`NewsRadarTrackBackfillServiceTest`、`ScreenerAiCompareServiceTest`，核心三批及安全测试全绿；前端 `tsc --noEmit`、`vite build`、CSS 硬编码色值扫描与投研合规禁止词扫描全绿。

- 2026-12-12：完成侧边栏独立「实时资讯雷达（`/news-radar`）」全栈落地（ADR-026）：
  - **多源 7×24 实时抓取与持久化库**：新增 `V20__realtime_news_radar.sql`（同步 `init.sql`）与启动幂等补表 `NewsRadarSchemaRepair` / `NewsRadarSchemaRepairRunner`，建表 `market_news_item`（30 天滚动留存）；新增 `com.ai.daily.newsradar` 包（`NewsRadarDTO`、`NewsRadarCrawlerClient`、`NewsRadarRuleEngine`、`NewsRadarRepository`、`NewsRadarService`、`NewsRadarController`），隔离接入新浪财经 7×24、同花顺 7×24 快讯、华尔街见闻 7×24 三大低风控实时源（`MarketProviders` 增设 `ths-7x24` / `wscn-7x24` 独立冷却桶），支持定时每 3 分钟自动抓取、跨源 3-gram 去重与多源印证提权，以及单选 ETF 时的按需定向深挖。
  - **逐标的利好/利空映射、有效时效模型与上下双区检索**：内置 30 只核心 ETF 映射字典（含姐妹 ETF 别名兼容与用户实盘持仓联动）及跨资产专项传导规则（美联储鹰鸽/避险黄金/国产替代/猪周期/医药集采/宽基政策），支持按指定某一天或时间区间 + 单选/多选 ETF（如仅看沪深 300ETF）+ 仅看持仓 + 利好/利空 + 重要度 + 来源 + 关键词精准过滤；自动区分政策 7 天 / 宏观 3 天 / 数据 48h / 热点 24h / 盘面 12h 有效时长，上区呈现「最重要且目前有效」核心精选，下区呈现「由近及远」完整时间线，并提供一键 DeepSeek「AI 聚焦总结」（带合规拦截与规则降级）。
  - **前端侧边栏工作台**：在 `App.tsx`「投研与行情」分组中于「我的持仓」与「策略回测」之间新增 `/news-radar`（「实时资讯」）入口与 `IconNewsRadar`；新增 `frontend/src/api/newsRadar.ts`、`NewsRadarPage.tsx` 与 `NewsRadarPage.css`（100% 复用 `index.css` 语义 Token，0 硬编码色值），含 60s 自动无感刷新、动态多空比例条、受影响最热 ETF 热度榜及逐标的传导理由详情弹窗。
  - **验证**：新增 `NewsRadarRuleEngineTest`、`NewsRadarCrawlerClientTest`、`NewsRadarSchemaRepairTest` 并扩展 `SecurityConfigTest`；前端 `npm run test`、`npm run build`、CSS 硬编码色值与合规禁止词扫描全绿。

- 2026-12-12：完成个人持仓「每日三时段（盘前/午间/盘后）新闻政策研判与未持有优质 ETF 推荐」（ADR-025）：
  - **三时段归档表与启动自动补建**：新增 `V19__portfolio_briefing_reports.sql`（同步 `init.sql`）并扩展 `PortfolioSchemaRepair` / `PortfolioSchemaRepairRunner` 幂等补建 `user_portfolio_briefing`，按 `(user_id, trade_date, session_type)` 归档盘前（`PRE_MARKET`）、午间（`MIDDAY`）、盘后（`POST_MARKET`）研判与近 21 期历史回看。
  - **新闻政策/外盘映射与未持有 ETF 精选引擎**：新增 `PortfolioBriefingDTO`、`PortfolioBriefingEngine`、`PortfolioBriefingRepository` 与 `PortfolioBriefingService`；复用新浪 7×24 L1/L2/L3 快讯与全球隔夜外盘自动映射至 15+ 行业持仓，判定逐只利好/利空/多空/中性并分别产出短线（1–2 周）与长线（6–24 个月）策略对照；基于本地 47 只核心 ETF 池 + 单次腾讯批量行情（排除已持有及溢价 ≥1.5% 标的）筛选「长线低估互补」与「短线催化观察」推荐 ETF，并由 DeepSeek 生成综合总结（异常自动降级纯规则版）。
  - **三时段自动调度与前端主工作区**：更新 `PortfolioMonitorScheduler` 在工作日 `08:40`（盘前）、`12:00`（午间）、`15:20`（盘后）自动生成并向开启推送的用户 CAS 幂等推送；新增 `PortfolioController` 三个端点及前端 `PortfolioBriefingSection.tsx` 嵌入 `/portfolio` 核心区。
  - **验证**：新增 `PortfolioBriefingEngineTest` 并更新 `PortfolioSchemaRepairTest`，持仓全套 11/11 后端单测全绿；前端 `npm run test`、`npm run build` 与硬编码色值扫描全绿；经 CI 全栈门禁与腾讯云前后端自动发布上线。

- 2026-12-12：完成个人实盘持仓监控中心三大增强能力（ADR-024 演进）：
  - **细分行业分类与一键校准**：扩展 `PortfolioDTO.ASSET_GROUPS` 至 11 个资产类别（新增「消费/医药/农业」「制造/军工/新能源」「周期/地产/金融」，并将「科技/半导体」与「创业/科创宽基」精准拆分），新增 `POST /api/portfolio/reclassify` 一键重新归类既有持仓。
  - **一键补齐持仓缺失历史日线与分位**：新增 `POST /api/portfolio/backfill-history`，温和复用 `EtfLiveKlineService`（腾讯前复权单页 800 根 + 除权漂移保护）与 `OnDemandSyncService` 补齐池外 ETF（如黄金/科创半导体/卫星 ETF）与个股缺失日线/估值历史，同时修正个股本地估值历史源常量为 `CodeLookupService.SOURCE_VALUEANALYSIS`（`eastmoney-valueanalysis`）。
  - **近 60 日相关性矩阵 + DeepSeek 持仓深度诊断 + 截图直连复用**：新增 `PortfolioDeepDiagnosis` 与 `POST /api/portfolio/ai-diagnosis`，零外呼基于本地前复权日线核算攻守风格暴露（成长弹性 / 均衡消费周期 / 防守缓冲）与两两 60 日收益率皮尔逊相关系数矩阵（识别 ≥0.75 高度共振持仓对），结合 DeepSeek 生成四段式合规体检报告（超时/Demo 自动降级纯规则报告）；`PortfolioVisionOcrClient` 自动复用已配置的 `DEEPSEEK_API_KEY` 多模态识图；前端 `PortfolioPage.tsx` 全量接入上述三大交互。
  - **验证**：新增 `PortfolioDeepDiagnosisTest`（2 项）与 `PortfolioVisionOcrClientTest`（1 项），持仓模块 10/10 全绿；前端 `npm run test`、`npm run build` 与硬编码色值扫描全绿；经 GitHub Actions 全栈门禁测试与腾讯云自动发布上线。

- 2026-12-12：完成生产服务器巡检加固、容器镜像修复与 CI/CD 测试门禁流水线升级：
  - **容器打包与编排加固**：补齐 `automation/Dockerfile` 遗漏的 `scripts/market_pulse_sync.py`（消除线上 `poller` 每分钟 `ModuleNotFoundError`），并在 `automation/tests/test_poll_loop.py` 新增 `DockerfilePackagingTests` 守护测试；为 `docker-compose.yml` 全部 4 个容器配置内存上限（`backend 1280m` / `warehouse 384m` / `poller 256m` / `frontend 128m`）、`json-file` 日志轮转（20m × 3）与显式 `LOG_ERROR_FILE`。
  - **发布脚本与串行测试门禁流水线**：修复 `scripts/release-backend.sh` 在宿主机调用 `mysql -h host.docker.internal` 导致 `bot-brief-warehouse` 7 周未更新的缺陷（改为容器内 `mysql:8.0` 检测并校验升级后容器镜像与 schema），支持 `DEPLOY_SCOPE=all|backend|automation` 独立发布并新增 7 天 BuildKit 缓存自动清理；优化 `scripts/release-frontend.sh` 优先拉取纯净 `nginx:alpine` 杜绝 238 层 / 817 MB 叠层膨胀；优化 `scripts/checkout-via-proxy.sh` 为精确 SHA 拉取与两段式快速切换超时；将 `.github/workflows/deploy-on-server.yml` 升级为 `workflow_run` 串行门禁（仅 `main` 分支 `push` 的「市场数据链路测试」全绿后才触发部署，并按 `.last-deployed-sha` 精确判定三端目标）；升级 `market-data-tests.yml` 至 `actions/setup-node@v6` 并修复 `deploy-backend.yml` 未定义 `$db_host` 缺陷。
  - **生产服务器清理与安全加固**：安全释放 ~18 GB 磁盘空间（62% → 30%）；拉取纯净 `nginx:alpine`；配置 `2G` Swap（`swappiness=10`）；调优 MySQL（`performance_schema=OFF`、`max_connections=100`、`skip-name-resolve`、2 天 binlog），`mysqld` 内存由 `1,004 MB` 降至 `196 MB`；UFW 封闭公网 3306 仅放行 Docker 内网段；SSH 关闭密码登录仅留公钥；配置每日 03:30 MySQL 自动压缩备份（14 天保留）；优化外层 Nginx 恢复 `/assets/` 1 年强缓存、`/api/` 120s 超时与 10m 上传上限并收紧 TLS 1.2/1.3。
  - **验证**：Python 全量单测 `573/573` 全绿；3 个发布脚本与 `docker-compose.yml` 均在生产环境通过 `bash -n` 与 `docker compose config -q` 校验；`Deploy on server` 端到端验证通过。

- 2026-12-12：完成个人实盘持仓监控中心与同花顺零风控打通（方案 A / ADR-024）：
  - **云端持仓表与启动自动补表**：新增 `V18__user_portfolio_monitor.sql`（同步 `init.sql`）与 `PortfolioSchemaRepair` / `PortfolioSchemaRepairRunner`，启动幂等补建 `user_portfolio_account`、`user_portfolio_holding`（股票与 ETF 统一持仓）与 `user_portfolio_sync_log`（同步审计日志），并为未来 `MINIQMT` 全自动桥接预留同步来源字段。
  - **同花顺 0 元多格式导入与三层截图识图**：新增 `TonghuashunHoldingsParser`（纯 Java 零新增依赖解析 GBK/UTF-8 CSV、TSV、HTML 表格 `.xls`、纯 JDK ZIP+XML `.xlsx` 与手机截图 OCR 文本，自动剔除清仓 0 份行、提取可用资金，并支持手机同花顺无 6 位代码场景按本地 5000+ 标的字典名称反查代码）及 `PortfolioVisionOcrClient`（可选视觉 API → 本机免费 RapidOCR → 0 元手机提取文字粘贴三级降级）。
  - **零外呼持仓体检规则与自动推送**：新增 `PortfolioRules`、`PortfolioService`、`PortfolioMonitorScheduler`、`PortfolioController` 与 `DemoPortfolioFixtures`；合并为 1 次带缓存腾讯批量行情（含 ETF 实时 IOPV 溢价），零外呼批量读取本地数仓日线/估值/市场观察四象限，产出单标的与赛道超配、ETF 溢价风控、浮亏/浮盈复核、再平衡参考差额与 0–100 组合健康分；复用 `PushDispatcher` 在工作日 15:15 推送收盘体检、10:30/14:15 执行高门槛异动巡检（CAS 幂等防重）。
  - **「我的持仓」前端工作台**：新增 `frontend/src/api/portfolio.ts` 与 `frontend/src/pages/portfolio/`（`PortfolioPage.tsx`、`TonghuashunImportModal.tsx`、`PortfolioPage.css`，100% 复用 `index.css` 语义 Token），接入 `/portfolio` 侧边栏路由与 `PortfolioPanel` 快捷入口，支持 PC 导表/截图 `Ctrl+V`/文本粘贴三合一导入预览修正、ECharts 分布图、目标配比再平衡、监控阈值与渠道配置，以及从浏览器旧 `localStorage` 仓位一键迁移上云。
  - **验证**：新增 `TonghuashunHoldingsParserTest`（4 项）、`PortfolioRulesTest`（2 项）、`PortfolioSchemaRepairTest`（1 项）并扩展 `SecurityConfigTest`；后端 `mvn package -B` `1217/1217` 全绿并产出 `backend/target/daily-1.0.0.jar`；Python `unittest discover` `572/572` 全绿；前端 `npm run test` 与 `npm run build` 全绿；前端硬编码色值与后端禁止词扫描均为 0 命中。
  - **未改事项**：重启/部署最新 `backend/target/daily-1.0.0.jar` 后启动自动补建三张持仓表生效；未来若用户在银河证券开通 miniQMT，只需补充本机只读桥接脚本推入同一套持仓接口即可升级方案 C。

- 2026-12-12：完成股票量化逻辑升级与数据链路去重降风控优化（ADR-023 / `code-lookup-v2-p7`）：
  - **前复权除权断点漂移保护**：`OnDemandSyncService`、`EtfLiveKlineService` 与 `automation/scripts/index_pool_sync.py` 增量抓尾页时比对重叠交易日收盘价（阈值 `0.1%`），一旦检测到除权/分红导致前复权因子跳变，自动升级全量历史覆写或阻止脏尾页写入，杜绝新旧复权序列拼接产生假暴跌缺口。
  - **DecisionEngine 位置与趋势解耦 + 海外 ETF 豁免 + IOPV 溢价拦截**：`position` 仅由估值 + 价格位置决定、不再与趋势项抵消，使「低估下跌」归入左侧磨底观察、「高位上涨」归入警惕回撤；海外/港股 ETF 豁免 A 股成分股盈利门禁；新增 ETF 实时 IOPV 溢价门禁（`>= 3.0%` 将分批累积降级为等回撤/观望并提示溢价风险，`1.5%–3.0%` 追加风险提示）。
  - **季报 TTM/年报口径归一化**：新增 `FinancialMetricsMath` 统一处理 `ROE`、`经营现金流 / 净利润` 与 `应收账款 / 营收` 四级年化/TTM 计算（年报直读 → 精确 TTM → 15 个月内年报兜底 → 季报线性年化），同时修复 `InvestmentScoreModel` 与 `StockProspectRules` 一/二/三季报季节性失真，并将 `StockProspectRules` 的「经营现金流为负」硬熔断收紧至完整年度/TTM 现金流。
  - **六维评分接通 3 项已有零外呼数据与规则精度修复**：`RULES_VERSION` 升至 `code-lookup-v2-p7`（自动刷新旧缓存），`InstrumentFactsService` 零外呼注入 `PeerContext` 与 `IndexResearchContext`，接通个股 `peers`（同业分位 + 行业景气）、ETF `etf_premium`（实时 IOPV 折溢价）与指数 `earnings` / `industry` 维度；`ScreeningRules` 稳健档估值权重由 `0.40` 修正为 `0.35`（名义权重和严格 `1.00`）；回测引擎 `engine.py` 补齐创业板/科创/双创 20% ETF 涨跌停识别，并显式记录过滤掉的非正前复权 K 线日志。
  - **双端每日快照合并、周末非交易日门禁与财报/估值拆分增量**：`ScreenerPrefetchTask` 15:30 预取全市场快照后镜像写入 `md_instrument` 与 `md_valuation_daily`（`source="eastmoney-quote-snapshot"`），Python `snapshot.py` 检测到当日已落库 `>= 500` 条即零外呼 `SKIPPED`；`jobs.py` 周六/日跳过快照、指数持仓、目录、行业与快讯任务，仅保留慢滴灌财报补齐；`sync_top_stock_fundamentals` 拆分 `need_fin` / `need_val` 独立刷新、支持 `recent_limit=40` 单页增量 PE 追平并拓宽滴灌覆盖范围。
  - **验证**：新增 `QuantLogicUpgradeTest`（7 项）并扩展 `ScreenerPrefetchTaskTest` 与 Python 4 组测试文件；后端 `mvn package -B` `1210/1210` 全绿并产出最新 `backend/target/daily-1.0.0.jar`；Python `unittest discover` `572/572` 全绿；前端 `npm run test` 与 `npm run build` 全绿；双章程禁止词扫描 0 命中。
  - **未改事项**：零 DDL 变更；重启/部署最新 `backend/target/daily-1.0.0.jar` 后生效（`code-lookup-v2-p7` 自动刷新旧分析缓存）。

- 2026-12-07：完成数据抓取防风控、每日滴灌慢同步与数仓健康监控升级（ADR-022）：
  - **休市零重复外呼与日线落库沉淀**：`ScreenerCache` 与 `OnDemandSyncService` 区分交易时段（工作日 `09:20–15:05`）与休市窗口，休市期复用非空收盘报价至下个交易日 `09:20`（盘中保持实时）；`StockScreenerService` 通过 `EtfResearch.saveWarehouseStockBars` 将短名单个股实时拉回的 >=60 根日线在遵守 `md_price_daily` 单源锁前提下写回本地数仓复用。
  - **跨进程限流冷却统一**：`SharedRateLimitStore` 将 `eastmoney-kline` / `eastmoney-datacenter` / `eastmoney-notice` / `eastmoney-news` 与 Python `EASTMONEY_HOST_KEYS`（`eastmoney:push2his` 等）及 `eastmoney:interactive` / `eastmoney:push2` 完全对齐，双端共享 `md_source_state` 冷却互认。
  - **增量追平、基准交易日与财报季感知滴灌**：`OnDemandSyncService` 对本地已有长历史且仅缺 45 天内的日线（最近 90 根）和 PE 历史（`StockValuationClient.fetchRecentHistory(code, 40)`）改走增量追平，并用 `ETF:510300` / `INDEX:SH000300` 最新收盘日防春节/国庆长假误刷；`PoolDataWarmupRunner` 降速为每 6 小时 25 只 + 350ms 间隔温和滴灌；Python `financials.py` 与 `warehouse_worker.py` 新增 `expected_latest_report_date` 财报季窗口感知（非披露季已覆盖即跳过）并在每日 20 只高市值个股滴灌同步时一并补齐 `<250` 根的缺失腾讯前复权长日线。
  - **零外呼管理员数仓监控**：新增 `WarehouseHealthService`、`WarehouseHealthController`（`GET /api/admin/warehouse-health`）与前端 `Admin.tsx` / `Admin.css` 顶部「数据仓健康度与限流状态」卡片（100% 复用 `index.css` 语义 Token，Demo 态自动隐藏）。
  - **验证**：新增 `DataFetchOptimizationTest`（6 项）与 Python 财报季/滴灌补日线测试（2 项）；后端 `mvn package -B` `1202/1202` 全绿并产出 `backend/target/daily-1.0.0.jar`；Python `unittest discover` `567/567` 全绿；前端 `npm run test` 与 `npm run build` 全绿；禁止词与硬编码色值扫描均为 0 命中。
  - **未改事项**：零 DDL 变更；本地 `8081` 进程由用户按原有环境变量重启最新 `backend/target/daily-1.0.0.jar` 或推送部署即可生效。

- 2026-12-07：完成「估值精选（`/stock-pick`）」与「代码查询（`/code-lookup`）」股票及 ETF 数据覆盖全链路补齐（ADR-019）：
  - **东财子域冷却隔离与个股腾讯长日线/报价兜底**：保持 `MarketProviders` 事前 150ms 发车限速共享桶不变，将事后封禁冷却拆分为 `eastmoney`（`push2` 报价）、`eastmoney-kline`（`push2his` 日线）与 `eastmoney-datacenter`（`datacenter-web` 清单/估值/财报），解决 `push2his` 单子域断连误锁 `datacenter-web` 与 `push2` 10 分钟的问题；为 `OnDemandSyncService`、`StockScreenerService` 及 Python `sync_price_series`（含 `eastmoney:push2his` 冷却期对未锁源新标的平滑降级）补齐个股与沪深指数腾讯前复权翻页日线兜底，并在 `WarehouseRepository` 读侧按最新一根 `source` 强制同源过滤；`AltQuoteSource` 恢复解析腾讯个股 `PE(TTM)`、`PB`、换手率，全面打通北交所 `BJ`（含 `920xxx` 新号段与 87 列报文）东财/腾讯符号映射及 `fetch_stock_catalog` 目录收录。
  - **F10 标准多期财报（28 期抓 / 24 期读）与实时按需补库**：新增 Java `StockFinancialClient`（`%22` 引号编码兼容 `java.net.URI` 与东财线协议）并同步升级 Python `eastmoney.py` 接入 `RPT_F10_FINANCE_MAINFINADATA` + `RPT_F10_FINANCE_GBALANCE` + `RPT_DMSK_FN_INCOME`（补齐流动资产、流动负债、商誉、应收账款、利息费用及金融股营收列兼容）；`OnDemandSyncService` 在首屏预算内直连落库个股多期财报，`EtfResearch.backfillMissingStockData` 为低估精选最终入选但未入仓个股按限额补齐多期财报与同源 PE 历史并重算前景分，`InstrumentFactsService` 读取窗口从 8 期扩至 24 期以支撑年报 3 年 CAGR。
  - **ETF 1500 根 5 年长日线、非中证季报持仓与启动自愈预热**：`index_pool_sync.py` 预取窗口从 `800` 升至 `1500` 根（本地同源不足 1250 根时自动翻第 2 页），`InstrumentFactsService` 对成立满 4 年且本地不足 1250 根的池内/池外 ETF 自动走 `EtfLiveKlineService` 补齐长历史并扩展 `TRACKING_ALIAS_TO_INDEX` 标准化别名匹配；Python `index_profile.py` 与新增 Java 启动自愈协调器 `PoolDataWarmupRunner` 接入中证 `top10new` 与天天基金 `FundArchivesDatas.aspx?type=jjcc` 前十大持仓解析（补齐创业板 `159915`、央视 50 `159965` 等非中证 ETF 成分权重）及未达标指数优先的成分股财报自动预热；`release-backend.sh` 与 `deploy-backend.yml` 在 `md_sync_job` 表就绪时自动一同拉起 `warehouse` 容器，默认关闭高封禁风险的 `DAILY_INDUSTRY`。
  - **验证**：新增 `DataCoverageBackfillTest`（6 项）与 `DataCoverageV2SyncTest`（2 项），后端全量 `mvn package -B` `1196/1196` 全绿并产出 `backend/target/daily-1.0.0.jar`；Python `unittest discover` `565/565` 全绿；前端 `npm run test` 与 `npm run build` 全绿；章程 §1 禁止词扫描 0 命中。
  - **未改事项**：未改动既有筛选打分阈值与数据库表结构（零 DDL 迁移）；本地正在运行的 `8081` 进程因使用外部会话注入的临时数据库密码环境变量未直接强杀，用户用原有环境变量重启最新 `backend/target/daily-1.0.0.jar`（或推送触发部署）后，`PoolDataWarmupRunner` 将在后台自动完成池内 5 年长日线与成分股财报的差量回填。

- 2026-12-07：完成股票与 ETF 投研全链路联动、体验打磨与高阶决策辅助升级（ADR-021 / `stock_screening_rules.md` §9.14）：
  - **基础断点修复与体验打磨**：`ChatServiceImpl` 与 `ChatReportRanker` 接入 `market_watch_pulse` 并引入 `MARKET_ANCHORS` 修复科技 ETF 提问误扣分；`Dashboard.tsx` 补齐 `market_watch_pulse` 卡片展示与工作日缺失提示；`InstrumentResolver`、`MarketCodes` 与 `CodeLookupPage` 支持北证 50 指数（`899050` / `BJ899050`）解析及单字中文联想搜索；`AltQuoteSource`、`FactsSnapshot.Quote`、`CodeLookupV2DTO.QuoteView` 与 `EtfResearchCard` 透出腾讯 ETF 实时 IOPV 与场内折溢价率；`PortfolioPanel` 接入实时现价计算持仓市值、浮动盈亏、市值占比超配提醒及组合 JSON 导出/导入备份，并支持最近查询带中文名称展示。
  - **跨模块深度联动**：新增 `frontend/src/utils/investmentStore.ts` 统一跨页同步自选观察池、PK 对比篮子（最多 4 只）与组合基准；`/code-lookup` 新增 `LivePulseStrip` 在查询 ETF 时直接透出 7×24 消息倾向、估值共振象限与最新催化快讯；`ReportDetail.tsx` 新增 `ReportEtfAnchors` 在阅读 AI/科技简报时自动匹配半导体、算力通信、恒生科技、软件计算机、机器人新能源等产业链代表 ETF 一键直达代码查询；`/chat` 新增零外呼 `ChatMarketFactsRetriever` 注入本地数仓估值分位、3/5 年 CAGR 与财报事实，并在消息来源提供直达 `/code-lookup?code=...` 的核验链接。
  - **零 `clist` 行业截面、阈值雷达、同赛道 PK 与历史复盘**：后端新增纯函数 `IndustryMomentumRules`、`IndustryMomentumService`、`ScreenerHistoryReviewService` 与 `ScreenerInsightsController`（100% 零外部网络请求），提供基于本地全市场预取快照的行业扩张/收缩四态截面与约 30 天份额变化（同步接入 `/stock-pick` 与 `/code-lookup` 同行标签页）、47 只核心指数池跨阈值观察清单，以及历史筛选快照自记录日至今对比沪深 300ETF（`510300`）的事后客观收益回看；前端新增 `ScreenerInsightsPanel.tsx` 与 `ComparePanel.tsx`（内置四大热门赛道预设、多维指标并排 PK 与近 60 交易日日收益相关性矩阵）。
  - **验证**：后端全量 `mvn test` `1195/1195` 全绿（含新增 `IndustryMomentumRulesTest`、`ScreenerHistoryReviewServiceTest`、`ChatMarketFactsRetrieverTest` 及扩展 `ScreenerBeansContextTest`、`CodeLookupV2JsonContractTest` 等）；Python 全量 `unittest discover` `565/565` 全绿；前端 `npm run test` 与 `npm run build` 全绿；新增代码章程 §1 禁止词与 CSS 硬编码色值扫描均 0 命中。

- 2026-12-07：完成「ETF 策略代码回测实验室（`/strategy-lab`）」第一期全栈落地（ADR-020）：
  - **四层隔离 Python 沙箱回测引擎**：新增 `backend/src/main/resources/backtest/`（`sandbox_ast.py`、`indicators.py`、`engine.py`、`templates.py`、`sandbox_runner.py`）；实现 AST 白名单静态审计与 `STRATEGY_META` 安全字面量提取、受限 `__builtins__`、Java `ProcessBuilder` 清空敏感环境变量（零 DB/JWT/API 凭据）+ 15 秒硬超时与 POSIX `rlimit` 保护；物理截断 `<= ctx.today` 防未来函数，支持 `NEXT_OPEN`（次日开盘价撮合，默认）与 `SAME_CLOSE`、100 份整手买入、`T+1`/`T+0` 切换、停牌与一字涨跌停拦截、双边佣金/滑点/免五开关，内置 4 套 ETF 实战策略模板与一键复制给外部 AI 的完整 SDK 编写规范 Prompt。
  - **后端行情复用、持久化与权限门禁**：新增 `V17__etf_strategy_backtest.sql`（同步 `init.sql`）及启动幂等补表 `BacktestSchemaRepair` / `BacktestSchemaRepairRunner`（创建 `quant_strategy` 与 `quant_backtest_run`，预留二期模拟盘与推送渠道字段）；新增 `com.ai.daily.backtest` 包（`BacktestDataService` 零外呼优先复用同源前复权日线与指数估值、不足时走 `EtfLiveKlineService` 腾讯长日线补库，`PythonSandboxExecutor`，`BacktestRepository`，`StrategyBacktestService`，`StrategyBacktestController`）；严格限定仅管理员可执行自定义代码与保存策略，公开 Demo 返回 `DemoBacktestFixtures` 纯内存只读演示；`backend/Dockerfile` 内置带国内源加速与自动回退的轻量 `python3` + `python3-numpy`。
  - **前端策略回测工作台与三维复盘图表**：在 `App.tsx`「投研与行情」分组新增懒加载路由 `/strategy-lab`（`StrategyLabPage.tsx`、`BacktestCharts.tsx`、`StrategyLab.css`、`api/strategyBacktest.ts`）；支持点击或拖拽上传 `.py` 文件自动同步元数据参数、动态 `ctx.params` 表单/JSON 调优、全市场沪深 ETF 联想搜索入池、内置 DeepSeek 辅助生成/改码、8 宫格核心绩效卡、三维净值（策略 vs 池内等权长持 vs 基准 ETF）+ 水下回撤联动图、ETF 价格线 B/S 买卖点标记图、分年度收益对照、交割单 CSV 导出与历次改码快照对比回放；100% 复用 `index.css` 语义颜色 Token。
  - **验证**：Python 全量单测 `565/565` 全绿（含新增 `test_backtest_sandbox.py` 7 项）；后端 `BacktestSchemaRepairTest`、`StrategyBacktestServiceAndControllerTest`、`SecurityConfigTest` 10/10 全绿；前端 `npm run test` 与 `npm run build` 全绿，新增前端代码硬编码颜色扫描 0 命中。
  - **未改事项（留待二期演进）**：每日收盘定时跑模拟盘（Paper Trading）自动记账与企微/钉钉/飞书调仓信号推送（表字段已预留）、本地 miniQMT（`xtquant`）实盘桥接脚本、A 股个股多因子横截面选股回测。

- 2026-12-07：完成消息面看板六维实战能力深化（ADR-018）：
  - **消息面 × 估值分位四象限共振**：`MarketPulseService` 零外呼接入 `MarketValuationHistoryService`（指数各自口径 PE 分位）与本地同源前复权长日线（`EtfResearch` / `EtfPriceHistoryService` + `PricePositionCalculator` 1 年价格分位），`MarketPulseRuleEngine.evaluateQuadrant` 产出 `LOW_BULLISH`（底部共振·重点关注）、`LOW_ACCUMULATE`（左侧磨底·底仓钝化观察）、`HIGH_HARVEST`（高位利好·谨防波段兑现）、`HIGH_DEFEND`（高位承压·严格防守）与中位观察。
  - **QDII 实时 IOPV 溢价熔断灯与全球隔夜风向**：经探针算术核验接入腾讯 ETF 报文 `[78]` IOPV 与 `[77]` 折溢价率，实现 `< 2.5%` / `2.5%~5%` / `>= 5%` 三级风控灯（高溢价红灯自动前置风控警示）；顶部接入全球跨市场风向条（美股纳指/标普、港股恒指/恒科、富时 A50 期指、纽约黄金、离岸人民币）。
  - **消息 L1/L2/L3 硬核分级与量价成色校验**：按实质真金白银/法定决策（L1）、部委规划与官方统计（L2）、常规观点快讯（L3）分级赋权；结合腾讯量比 `[49]` 与日内高低点振幅留存度识别「放量收强·资金真认」与「冲高回落·防一日游兑现」（无 L1 硬核支撑时自动降为震荡等待）。
  - **组合持仓专属视角打通**：前端 `MarketWatch.tsx` 实时同步 `/code-lookup` 本地 `Portfolio`，自动将用户池外持仓/基准 ETF 纳入抓取，新增「🎯 我的持仓/组合」一键筛选与卡片级类内成数、底仓达标度及持仓浮盈亏提示。
  - **盘中重磅突发推送哨兵与历史 T+N 回测账本**：新增 `MarketPulseAlertSentinel`（工作日盘中巡检 L1 最高级宏观重磅与核心 ETF `±2.5%` 异动共振，每日上限 + `PushLogService.claimScheduled` CAS 幂等外推）；新增 `V16__market_pulse_journal.sql`（同步 `init.sql`）、`MarketPulseSchemaRepair` / `MarketPulseSchemaRepairRunner` 与 `MarketPulseJournalService`，盘后/归档自动记录信号并用同源前复权日线回填 T+1 / T+3 / T+5 真实涨跌幅统计。
  - **验证**：新增 `MarketPulseAdvancedFeaturesTest`，后端相关 Maven 单测、Python 554 项单测及前端 `npm run test` / `npm run build` 全部通过；前端样式硬编码颜色扫描 0 命中。

- 2026-12-07：完成前端全局外壳与核心门面页视觉及交互升级（现代专业投研 & SaaS 工作台风格）：
  - **统一线性 SVG 图标库与全局骨架屏**：新增 `frontend/src/components/Icons.tsx`（30+ 统一圆角与线宽的 SVG 图标及 `EditionSvgIcon` 版次映射），彻底替换侧栏、顶栏、用户菜单及核心页面中的粗糙 Emoji 与「市 / 选 / 查」单汉字；在 `frontend/src/index.css` 新增 `--on-vivid` 语义 token、`.tabular-nums` 等宽数字类与 `.ui-skeleton` / `.ui-page-skeleton` 流光骨架屏样式。
  - **分组可折叠侧边栏与动态面包屑顶栏**：重构 `App.tsx`、`Layout.css`、`UserMenu.tsx`、`UserMenu.css`，将侧边导航按心智拆分为「总览与助手 / 投研与行情 / 增长与经营 / 订阅与触达 / 权益与管理」五大分组，桌面端（`>1024px`）支持展开（`248px`）与精简图标态（`74px`）一键折叠切换并持久化至 `safeStorage`，移动端（`≤1024px`）完整保留汉堡抽屉、遮罩、锁滚动与 Esc 焦点回归；顶栏升级为动态分组面包屑 + 当前页面标题 + 功能说明胶囊 + 右侧「代码查询 / AI 对话」快捷药丸与主题切换。
  - **核心门面页焕新**：新增 `AuthShowcase.tsx` 并升级 `Login.tsx`、`Register.tsx`、`Auth.css` 为双栏品牌价值展示 + 毛玻璃前置图标表单门面（内置主题切换与免账号公开 Demo 入口）；重构 `Dashboard.tsx`、`Dashboard.css`，新增时段问候与 KPI 磁贴、4 宫格核心工作区快捷导航矩阵、投递健康度可视化进度条、热点标签一键跳检索、状态脉冲徽章与拟真骨架屏；精修 `History.tsx`、`History.css`（版次语义色 SVG 图标、分层筛选工具栏、卡片骨架屏与空状态引导）及 `Chat.tsx`、`Chat.css`（接入 `MarketMarkdown` 富文本回答排版、2×2 分类推荐提问卡、一键复制回答、新对话清空按钮与悬浮式 Composer 输入框）。
  - **低估精选（`/stock-pick`）页面骨架与对齐修复**：在 `StockPick.css` 独立补全此前因 `MarketWatch.css` 重构而丢失的 `.market-watch-section`、`.market-watch-section-header`、`.market-watch-risk-badge` 卡片骨架，将 6 项基础筛选框调整为 `3×2` 网格防止占位提示截断，重排首屏区块顺序（Hero → 实时筛选条件 → 状态/结果 → 本地阈值雷达 → 筛选历史），修复筛选历史操作栏「恢复这次结果」与「回看至今表现」按钮并排展示，实测浅色模式五大区块左右边距 100% 像素对齐。
  - **全站页面布局巡检与统一精修**：压缩 `Layout.css` 侧边栏导航项垂直间距，解决 960px 屏幕高度下底部「邀请码管理」被用户底栏压住半行的问题；将 `Subscription.css`、`PushChannels.css`、`Notifications.css` 与 `CodeLookupV2.css` 统一放宽至 `1480px` 并补齐卡片式 Hero 头部，优化订阅页底部悬浮保存栏、推送渠道操作按钮位置与通知记录空态线性图标；重构 `ShopAnalytics.css` 右侧 7 层竖向堆叠操作栏为紧凑 2 列网格；修复 `StrategyLab.css` 中「最低佣金（元）」下拉框文字被裁切问题；将 `Pricing.tsx` / `CreatorTools.tsx` 替换为全站统一线性 SVG 图标并拉齐 4 张套餐卡底部位置；清理全站非 `index.css` 样式文件中残余的硬编码 `#fff` 与 `black`，达成全站 CSS 硬编码颜色 0 命中。
  - **验证**：前端 `npm run test`（`tsc --noEmit`）与 `npm run build` 全绿；新增与改动文件硬编码颜色扫描 0 命中（100% 复用 `index.css` 语义 token）；无头 Edge 真机回归 `verify_report_pager.mjs`、`verify_code_lookup_v2.mjs --case stock` 及 `/stock-pick` 浅色模式实景截图全部通过。
  - **未改事项**：未改动任何后端接口契约与状态结构；`/market-watch`、`/stock-pick`、`/code-lookup`、`/subscription`、`/content-growth`、`/shop-analytics` 等业务内页保持既有功能与版式不变（后续可按需渐进接入 `Icons.tsx` 线性图标体系）。

- 2026-12-07：完成「市场观察 · 大盘与 ETF 消息面看板」全栈升级（ADR-017）：
  - **数据源探针与封禁面隔离**：新增 `MarketPulseClient` 并在 `MarketProviders` 拆分 `sina-7x24` 与 `sohu-index` 独立限速桶；大盘指数（上证、深证、创业板、科创50、沪深300、北证50、中证1000）与 ETF 实时报价走腾讯 `qt.gtimg.cn` 单次批量请求（新浪 `hq.sinajs.cn` 兜底，按完整 symbol 映射防代码冲突）；较上一交易日放缩量走搜狐指数日线 `q.stock.sohu.com/hisHq`（盘中按已开盘分钟占比同口径折算，彻底规避东财 `push2his` 与 `clist`）；三市涨跌家数与主力资金净流入走东财 `ulist.np` 单次请求（守冷却、绝不重试、单路失败独立降级）；实时消息面与完整新闻正文详情主走新浪 7x24 财经快讯（A股/焦点/行业/国际标签，带 `rich_text` 正文与 `docurl` 原文链接），辅以东财资讯 `content` 摘要按需补充检索。
  - **纯函数规则 + DeepSeek 双层研判引擎**：新增 `MarketPulseDTO`、`MarketPulseRuleEngine`、`MarketPulseService`、`MarketPulseController`（`/api/market-pulse`）；默认覆盖 15 只核心主流 ETF（宽基/科技成长/行业主题/红利防御/海外与黄金），支持自定义添加任意 6 位沪深自选 ETF 并自动扩展行业词簇；完成标题提炼、HTML 清洗、跨源 3-gram Jaccard 去重、新闻极性/重要度打分及盘面涨跌背离保护，输出封闭三态倾向（`BULLISH` 利好 / `BEARISH` 利空 / `WAIT` 震荡等待）与研判理由；支持 DeepSeek JSON 结构化增强解读（带违规目标价/承诺词硬拦截，超时或未配置自动回退规则结论；Demo 账号共享短时缓存且被动刷新不消耗 LLM 额度，强制刷新仅管理员可触发）。
  - **每日自动归档与订阅协同**：后端新增工作日 15:35 `@Scheduled` 定时归档与 `/api/market-pulse/ingest-daily`（`X-Ingest-Token` 保护），自动化侧新增 `market_pulse_sync.py` 并接入 `poll_loop.py` 日期门控，生成 `market_watch_pulse` 公共简报；`DigestTopics`、`ReportWindows`、`Subscription.tsx`、`History.tsx` 同步接入「ETF消息面」订阅主题与历史筛选。
  - **前端同花顺风格看板与新闻详情弹窗**：重构 `MarketWatch.tsx`、`MarketWatch.css` 与 `api/marketPulse.ts`，顶部呈现市场状态、6 张红涨绿跌大盘指数卡、涨跌分布条、总成交额与放缩量、主力净流入、大小盘强弱对比及核心要闻轮播；下方支持按「利好/震荡等待/利空」与板块筛选 ETF、联想搜索增删自选 ETF、点击任意消息弹出完整新闻详情阅读框（含关联 ETF 上下文、完整正文分段与 `safeHttpUrl` 原文跳转），底部切换「7×24 实时重要快讯流」与「每日归档日报（含原 18:00 ETF 日报）」；全量样式 100% 复用 `index.css` 语义 token。
  - **验证**：后端新增 `MarketPulseRuleEngineTest`、`MarketPulseClientTest`、`MarketPulseServiceAndControllerTest` 并更新 `SecurityConfigTest`，`mvn test` 相关 93 项全绿；Python `unittest discover` 554/554 全绿；前端 `npm run test` 与 `npm run build` 全绿；硬编码颜色扫描 0 命中。
  - **未改事项**：未改动既有数据库表结构（复用 `reports` 的 `market_watch*` 公共版次机制），未改动 `/stock-pick` 与 `/code-lookup` 既有长期估值筛选阈值。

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

- P1 全市场标的目录与搜索：A 股与 ETF 目录已补齐（每日 A 股 5578 只、ETF 1717 只），北交所个股符号与北证 50 指数（`BJ899050`）已支持解析；smartbox 继续负责拼音与在线兜底。
  - `md_instrument` 增加拼音/首字母/状态字段（未做，当前拼音依赖 smartbox）。
  - 全量 A 股、ETF 目录同步（已完成）。
  - 搜索 API 分页、类型筛选、拼音匹配（未做）。
  - `InstrumentResolver` 港美股/场外基金/更多池外指数分支（未做；北交所目录暂不写入）。
- P4 长期指标：3/5 年 CAGR、3 年回撤修复、历史条件收益分布及基于本地预取快照的零 `clist` 行业经营截面（`IndustryMomentumRules`）均已完成。

## 下一步

1. P1：搜索体验补齐——拼音/首字母字段、搜索分页与类型筛选；`InstrumentResolver` 港美股/场外基金分支。
2. 策略回测二期：每日收盘模拟盘（Paper Trading）自动记账与调仓信号推送、本地 miniQMT 桥接。
3. P0：生产环境默认 JWT/管理员密码强制失败。
4. P5：跨进程限流 key 彻底统一、代理策略统一、LLM token 观测、前端自动化单测框架（移动端导航已完成）。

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
