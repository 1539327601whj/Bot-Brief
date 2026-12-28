# 决策记录（ADR）

## 组合仓位与单笔参考

- 科技、创业板、沪深 300、红利、黄金各有计划额度和底仓比例，初始底仓目标为该类额度的 1 成。总计划比例允许低于 100%，余量留作未分配现金。
- 手工成交在当前浏览器按账户保存。按移动平均成本归集剩余持仓成本和已占额度。以实际成交更新，允许实际持仓超过计划并显示超额。
- 低位和趋势支持进场时，单笔参考上限为该类计划额度的 1 成。长短期均有企稳证据、已有底仓且放量收涨时，参考上限为 2 成。新增额受该类及总资金剩余限制。关键条件未确认时参考新增 0 成。底仓已满后新增归入波段额度，减仓参考以持仓成本计算波段上限。
- 组合联动使用日期对齐的日收益率，比较 60/120 个交易日，并统计相对强弱、基准下跌日同跌情况。新闻分析展示发布后首个完整交易日和头三个交易日的累计变化，用于核对事件与反应的时间顺序。
- 股票 ETF 的进场还需底层盈利候选成立、参考区间有效且价格已进入。黄金 ETF 使用低位和短期企稳条件，并展示 FRED 的实际利率、广义美元和美元兑人民币变化。现有新闻源每日补齐六个主题，每主题最多存四条。
- 偏高且 20 日涨跌为负时给波段减仓参考，黄金 ETF 用一年价格分位不低于 80% 识别偏高。该参考最多减少该类计划额度的 1 成，且受当前标的持仓和该类底仓保护限制。

## 股票 ETF 的低位与盈利筛选

- 保留现有估值筛选，新增「低位且盈利有支撑」条件。低位要求至少 200 根有效日线、一年价格位置不高于 30%、距一年高点至少 10%，最近日线距评估日不超过 7 个自然日。
- 使用已披露的同一期成分股营收和归母净利润同比。采用最新可比较报告期，要求至少 3 只成分股、有数据的权重达到指数的 10% 且至少覆盖已知权重的 60%。采用当前成分权重，计算同比增速的加权均值，仅描述样本。
- 两项加权增速均为正或持平，且净利润为正、同比非负的股票占样本权重至少 60%，才算盈利有支撑。仅凭量价或新闻时间不认定下跌原因。
- 同一组股票有三年前同报告期、且两期均有正营收与正利润时，展示样本三年复合增速。三年营收和利润均收缩时，即使最近一期回升也暂不入选。三年指标缺失时保留近期证据，不推断长期成长。
- 量价为查询证据。最近收盘量与此前 20 日均量相比，前后采用同源日线。低位与量价对照在上海时间 15:00 前排除当天未收盘日线。
- 美股 ETF 查询并排展示 20 个 ETF 交易日收益、联邦基金目标区间上限和 10 年期美债收益率的变化。FRED 数据截至对应 ETF 收盘日前一日，按观测日期对齐，最多容许 7 日缺口。利率比较不改变行动标签。
- 已识别的 A 股和美股跟踪标的对照同一窗口的沪深 300 ETF 或标普 500 ETF。只使用两个端点日期完全匹配的复权日线，两只基金各自保持同源。基金同跌与跑输基准用于提出待核实的解释。
- 仓库盘后利用现有财报源逐步补齐 A 股指数成分股，每个任务最多挑选 8 只。查询与筛选页不逐一外呼抓成分股财报。

> 只记「为什么这样做」，不记代码细节。新决策追加在末尾。

## ADR-001 代码查询的结论由规则算，AI 只负责解释

- 日期：2026-11-04
- 状态：已采纳
- 背景：原 prompt 明确「只解释、不做新判断」，导致页面只有几句话，无法回答「现在什么位置、是否建仓」。
- 决策：新增纯函数 `DecisionEngine`，由规则输出位置、时机、行动、长期/短期结论；AI 解读只能复述这些结论，不能改标签、改分数、发明数字。
- 理由：模型会挂、会被限流、会被校验拒绝；结论必须始终可用、可复核。
- 影响：`CoreView` 新增 `decision` 字段；前端首屏新增决策卡；AI 失败不影响结论。

## ADR-002 低估精选按需计算，不推送、不订阅、不落用户结果

- 日期：2026-11-04
- 状态：已采纳（延续既有产品边界）
- 理由：用户明确要求「按需点击实时算」；落库会带来数据新鲜度和隐私问题。
- 影响：筛选结果不写用户表；历史记录只作为匿名快照，用于「换一批」去重。

## ADR-003 免费数据源优先，东财绝不自动重试

- 日期：2026-11-04
- 状态：已采纳
- 理由：东财按 IP 限流，重试会加深封禁；用户明确要求免费优先。
- 影响：新增源必须先写探针；失败分类为 `RATE_LIMITED` / `SOURCE_UNAVAILABLE` / `INSUFFICIENT_DATA`，不静默补数。

## ADR-004 上下文持久化分四层

- 日期：2026-11-04
- 状态：已采纳
- 内容：
  1. `CLAUDE.md`：每次会话必读的项目约定。
  2. `docs/PROJECT_STATE.md`：当前阶段与下一步。
  3. `docs/DECISIONS.md`：本文。
  4. `.claude/memory/`：跨会话的用户偏好与项目事实。
- 理由：会话上下文会被压缩，换会话后只剩摘要；只有落盘文件可靠。

## ADR-005 代码查询允许封闭的行动标签

- 日期：2026-11-04
- 状态：已采纳，保留免责声明
- 标签：`分批建仓` / `持有观察` / `等待` / `回避` / `数据不足`。
- 限制：不写目标价、不写概率、不写满仓；行动只是规则倾向，不构成投资建议。
- 理由：用户明确要求「给出建议」，但完全自由的模型建议不可控；封闭标签可审计、可测试。

## ADR-006 回撤不是买入理由

- 日期：2026-11-04
- 状态：已采纳
- 背景：`ScreeningRules.Factor.DRAWDOWN` 原为 `lowerIsBetter=false`，回撤越大得分越高，与用户偏好和规则章程冲突。
- 决策：回撤方向改为「越小越好」；后续把最大回撤与长期 CAGR 组合成风险标记，而不是单独作为正向因子。
- 理由：跌得多不等于便宜；只有长期向上且能修复的回撤才可接受。

## ADR-007 标的名字搜索走腾讯 smartbox，东财 suggest 不用于输入框

- 日期：2026-11-04
- 状态：已采纳
- 背景：本地 `md_instrument` 只覆盖指数池与部分个股，用户搜不到大量 ETF/个股。东财 suggest 在本机连续请求几次就返回「未查询到数据」，且与行情接口共用封禁面。
- 决策：名称/简称/拼音/代码搜索以腾讯 smartbox 作兜底，仅接收可被 `InstrumentResolver` 解析的 A 股、ETF、指数；港股、LOF、场外基金暂不返回。
- 限流：结果缓存 10 分钟（空结果 60 秒）、外呼最小间隔 1.2 秒、被限流后冷却 120 秒、**不重试**；任何失败都返回空列表，本地库结果仍可用。
- 理由：搜索是高频低价值请求，不能把按 IP 限流的源直接放在输入框后面；失败降级比报错更符合查询体验。

## ADR-008 低估精选扩池与「换一批」用历史轮换

- 日期：2026-11-04
- 状态：已采纳
- 背景：用户反馈「每次推荐基本相同」。根因是池子只有总市值前 300、短名单每档只取 8 只，排序又是完全确定的，于是同一批数据必然得到同一结果。
- 决策：
  1. 池子默认扩到总市值前 1000 只，覆盖更多中盘价值股；预取时约 10 批行情，仍在盘后一次完成。
  2. 短名单每档从 8 只扩到 30 只，给「换一批」留出足够的后备候选。
  3. 新增 `rotate` 参数：按最近 3 次筛选历史排除已推荐个股，再走原有排雷、打分与行业分散；不改变任何筛选阈值。
  4. 排除只作用于个股，指数块不轮换；排除数量写进口径摘要。
- 取舍：抓日线的只数从最多 16 只升到最多 60 只，单次筛选更慢、更耗配额；因此触发口仍只对管理员开放，并且优先读预取库/缓存。若实际限流变频繁，先调回池子 500/300，不要加重试。
- 回退：`SCREENER_POOL_SIZE` 与 `SHORTLIST_PER_BUCKET` 都是单点常量；`rotate` 是可缺省参数，前端不传即保持原行为。

## ADR-009 长期指标只做风险提示，不参与价格位置打分

- 日期：2026-11-04
- 状态：已采纳
- 背景：用户要求不能选夕阳产业，且「长期向上」比短期回撤重要；但筛选评分里的 `position` 维度定义是「同批候选里的相对价格位置」，混入长期收益会改变这一档的含义。
- 决策：
  1. `PricePositionCalculator` 增加近 3 / 5 年年化、近 3 年最大回撤、回撤后是否修复。
  2. 长周期样本至少覆盖窗口的 80%、且日历跨度达到 2.5 / 4 年才计算；不足就留空并标「样本不足」。
  3. 负年化、以及「回撤 > 50% 且尚未回到高点」写入个股风险清单，但不直接扣分。
  4. 详情页展示这些数；指数 ETF 因本地日线覆盖短，通常为空，不为此额外外呼补抓。
- 理由：长期指标的作用是排雷（夕阳产业、无法修复的大回撤），不是挑「涨得最多」；用短样本年化冒充长期收益会给出过度乐观的结论。
- 回退：新增字段全部可空，老前端忽略即可；阈值集中为 `THREE_YEAR_WINDOW` / `FIVE_YEAR_WINDOW` / `MIN_LONG_TERM_COVERAGE`。

## ADR-010 历史条件收益只给分布，不给「胜率结论」

- 日期：2026-11-04
- 状态：已采纳
- 背景：用户要求「现在是不是建仓好时机」要有可复核的依据，且收益百分比可以给，但必须说明不保证。
- 决策：
  1. 以当前一年价格分位为条件，取历史上分位相差 ±10 个百分点的日期，统计之后 250 / 750 根日线的收益中位数、25/75 分位与上涨占比。
  2. 样本起点每 5 个交易日取一个，少于 20 个样本不出数字，只说明原因。
  3. 结果标注为「历史统计、不预测」，前端与 AI 都必须带样本数；AI 不得改写成胜率或目标价。
- 取舍：样本相互重叠、且只覆盖本标的已有历史，统计显著性和前瞻性都有限；因此它只作为位置判断的补充证据，不参与评分和行动标签。
- 回退：`ConditionalReturnCalculator` 是独立纯函数，DTO 字段可空；去掉展示不影响首屏四问。

## ADR-011 代码查询把「本标的长期趋势」和「历史条件收益」分开呈现

- 日期：2026-11-04
- 状态：已采纳
- 背景：用户最关心「长期是否向上、是不是夕阳产业」，同时要求「现在是不是建仓好时机」有历史依据。两件事数据来源相同（日线），但回答的问题不同，混成一句话会被读成收益预测。
- 决策：
  1. `longTerm` 只描述本标的自己的 3 / 5 年年化、3 年最大回撤与是否修复；3 年与 5 年方向不一致时单列 `MIXED`。
  2. `outlook` 只描述「历史上价格分位和今天相近时，之后 1 / 3 年收益如何」，必须带样本数。
  3. 两者都不参与六维评分与行动标签；行动仍由位置、时机、估值和硬约束决定。
  4. 3 年回撤同样要求日历跨度覆盖 3 年的 80%，避免把 8 个月的横盘算成 0% 回撤。
- 取舍：「长期向上」只代表历史价格，不代表行业前景；夕阳产业识别仍需行业级数据，当前尚未接入，页面上不得暗示已经判断了行业前景。
- 回退：两个字段都可空；前端对 `INSUFFICIENT` 直接显示原因，不影响首屏四问。

## ADR-012 ETF 目录用新浪行情中心补齐，不扩东财 clist

- 日期：2026-11-04
- 状态：已采纳
- 背景：`md_instrument` 的 ETF 只来自 42 只指数的代表 ETF。用户搜索池外 ETF（如 588000、159915）时本地无名字，只能靠腾讯 smartbox 在线兜底；smartbox 不可用或限流时等于搜不到。全量清单不能走东财 `clist`，项目已确认该接口会按 IP 封禁。
- 决策：
  1. 新增 `DAILY_ETF_CATALOG` 每日任务，从新浪行情中心 `etf_hq_fund` 节点分页拉取沪深全部挂牌 ETF，写入 `md_instrument` 的代码、名称与市场。
  2. 每页最多 100 条（实测传 200 也只回 100），短页即最后一页，最多 40 页；被限流不重试。
  3. **只补新、不覆盖已有行**：先查 `asset_type='ETF'` 的现有代码，已存在的跳过，避免新浪简称冲掉指数池写入的 `tracking_index_code`、`aliases` 与更完整的名称。
  4. 目录只做搜索身份，不写价格、规模或估值；行情仍由按需同步与指数池任务负责。
- 取舍：新增每日约 18 次新浪外呼（200ms 间隔），比东财风险低且与东财封禁面分离；目录不包含已退市 ETF，也不做状态回收。
- 验证：`automation/scripts/verify_etf_catalog.py` 钉住数组返回、100 条页上限、沪深双市场与计数覆盖率；实测 1717 条与计数接口一致。
- 回退：删掉 `DAILY_ETF_CATALOG` 调度即可停止；已写入的目录行不影响行情链路，搜索仍可回落到 smartbox。

## ADR-013 A 股目录单独补库，不抬高快照上限

- 日期：2026-11-04
- 状态：已采纳
- 背景：每日全市场快照只取总市值前 `WAREHOUSE_UNIVERSE_SIZE`（默认 3000）只，实测当日清单共 5578 只；剩余中小盘股在本地库里没有名字，名称搜索只能依赖腾讯 smartbox。直接把快照上限抬到 6000 会把报价请求从约 60 批增加到 120 批，并让快照写库变慢。
- 决策：
  1. 新增 `DAILY_STOCK_CATALOG`，复用 `RPT_VALUEANALYSIS_DET`，但只取 `SECURITY_CODE/SECUCODE/SECURITY_NAME_ABBR` 三列、不拉报价，实测 6 页（每页 1000 条）覆盖 5578 只。
  2. 只补 `STOCK` 中尚不存在的代码；已有行的行业、别名、上市日期不会被空字段覆盖。
  3. 北交所（`.BJ`）在源层与写入层都跳过：`InstrumentResolver` 与 `MarketCodes` 还没有北交所分支，写进目录会让搜索出现查不了的条目。已知问题保留。
  4. 目录任务与快照任务分开入队，失败互不影响；部署后可先跑 `warehouse_sync.py --stock-catalog` 立即补库。
- 取舍：多约 7 次 datacenter-web 请求/天；换来的是 2500+ 只中小盘股可被本地名称搜索命中。
- 回退：删掉 `DAILY_STOCK_CATALOG` 调度即可；目录行只服务搜索，不影响行情与筛选。

## ADR-014 代码查询不再因为「六维覆盖率不足」把四问一起判成数据不足

- 日期：2026-11-04
- 状态：已采纳
- 背景：用户截图显示池外 ETF（如 159865 养殖ETF国泰）几乎整页「数据不足」。排查发现四个互不相同的原因被同一个现象掩盖：
  1. `VerdictEngine` 在六维覆盖率不足时暂缓评级，`DecisionEngine` 又把任何暂缓都当成「四问全部 INSUFFICIENT」，连已经拿到的价格位置与趋势也不用了；
  2. 本地 `market_valuation_history` 对蛋卷口径指数一天只涨一行，约 1.3 年；`indexValuation` 只在本地**完全为空**时才现算，历史偏薄时不会去中证取全量；
  3. `OnDemandSyncService` 只要最新一根「新鲜」就不抓日线，不管本地只有 320 根；
  4. 腾讯日线不带成交额，ETF 流动性维度整块缺失，进一步压低覆盖率。
- 决策：
  1. 时机/行动只在「位置轴不足」「价格陈旧」「硬风险」时判 `INSUFFICIENT`；六维暂缓改为在依据、风险与执行计划里明确写「六维评级暂缓，时机只基于位置与趋势，不代表可以加仓」。
  2. 指数估值历史不足 3 年或不足 500 点时，现取中证全量历史；取到更长序列就用它，取不到再保留本地并说明「本地只有 N 条，3/5 年分位不可用」。
  3. 本地日线「新鲜但少于 600 根、且上市超过 3 年」时补抓一次长历史；同一标的 6 小时内只补一次（先记冷却再发请求），避免源本身只回 320 根时每次点击都外呼。上市日期未知视为「可能已上市较久」，允许补一次。
  4. 两路本地日线取舍新增例外：当前序列短于 500 根、候选至少 1000 根且落后不超过 7 天时，允许用「旧几天但长得多」的序列，避免 320 根的新数据盖掉 2600 根的完整历史。
  5. ETF 流动性在 20 日均成交额缺失时用当日成交额降级，权重减半并注明「不代表常态活跃度」。
- 取舍：补历史会新增少量东财/中证外呼，但被 6 小时冷却与「仅短历史」两个条件夹住；当日成交额是单日值，遇到异常放量会高估流动性，因此只降级、不当作均值。
- 回退：把 `MIN_PRICE_HISTORY_BARS`、`HISTORY_BACKFILL_TTL_MS`、`SHORT_SERIES_BARS`、`LONG_SERIES_BARS` 调回可关闭的边界即可；决策层改动可通过恢复 `withheld → INSUFFICIENT` 的分支回退，DTO 契约不变。

## ADR-015 ETF 低估与前景精选：策略角色、长日线防夕阳与海外纳入

- 日期：2026-12-02
- 状态：已采纳
- 背景：用户明确优先做 ETF，且已有清晰的分类实操思路：创业板/科技类低位布局高位留底仓或清波段，沪深 300 等核心宽基低位积累高位兑现波段并攒底仓，红利低位陆续收集并长期持有，纳指 100 / 标普 500 等海外优质指数同步纳入筛选（并关注场内 QDII 高溢价与场外联接定投）。但原 `/stock-pick` 指数区只是 42 只指数的全量列表，仅按 PE 分位升序排列：
  1. `index_pool_sync.py` 只推 260 根日线、`StockScreenerService` 只读 500 天，导致 ETF 在筛选页完全算不出 3/5 年年化与回撤修复，无法自动拦截长期走熊的夕阳行业；
  2. 原「低位且盈利有支撑」仅依赖 A 股成分股财报，会把纳指 100、标普 500 等海外优质指数全部排掉；
  3. 缺少「高位波段止盈观察」和按策略角色的精选汇总，且池内缺少恒生科技、科创创业 50、科创 100、红利低波、半导体等高关注度高流动性代表 ETF。
- 决策：
  1. 新增纯函数 `EtfScreeningRules`（章程 §5.12），将池内 ETF 映射为五类策略角色（`GROWTH_SWING` / `CORE_BROAD` / `DIVIDEND_HOLD` / `OVERSEAS_CORE` / `SECTOR_OTHER`），按四维绝对锚点（估值低位 35%、长期趋势防夕阳 25%、成分股盈利成长 25%、规模与流动性 15%）评估并给出五态阶段（`LOW_PICK` / `WATCH_MID` / `HIGH_TRIM` / `CAUTION_SUNSET` / `INSUFFICIENT`）。海外指数不适用 A 股成分股财报时由其余可用维度归一并强制标注 QDII 溢价与场外联接提示；严格保留原按类别+来源分组列表与禁止词表。
  2. `index_pool_sync.py` 预取窗口从 `260` 扩至 `800` 根（与 `etf_report.PRICE_HISTORY_LIMIT` 对齐，零新增外呼）；`StockScreenerService` 本地读库窗口从 `500` 天扩至 `2000` 天，并支持在短序列时通过 `EtfPriceSeriesSelector.preferCandidate` 读取仓库 `md_price_daily` 的更长同源序列（严禁混源），将 3/5 年年化与 3 年回撤修复透出到 `IndexFundItem`。
  3. 扩充 `index-pool.json` 纳入经 `verify_index_pool.py` 实测校验通过的核心成长/红利/海外指数（恒生科技、科创创业 50、科创 100、红利低波、半导体），同时 `warehouse_sync.py` 增加 `--etf-earnings` 与 `--etf-prices` 手工回填入口，`warehouse_worker.py` 的每日成分股财报上限改为可配（默认 15）。
  4. 代码查询页 `PortfolioPanel` 新增「海外（纳指/标普）」资产组并兼容旧浏览器本地存量数据。
- 取舍：四维评估里的估值低位使用各自来源的自身 PE 分位，不在不同来源间横向比原始 PE 数值；卡片与筛选区继续显式标注来源与口径，保留可复核性。
- 回退：`IndexFundItem` 新增字段均为可空扩展，旧历史快照可无损回放；关闭或隐藏前端「ETF 策略精选观察」区即可回到原全量列表视图；`POOL_PRICE_BARS`、`DB_LOOKBACK_DAYS` 与 `WAREHOUSE_ETF_EARNINGS_LIMIT` 均为单点常量/环境变量。

## ADR-016 个股低估与前景精选增强：多期财报质量、本地 PE 分位与防夕阳过滤

- 日期：2026-12-02
- 状态：已采纳
- 背景：阶段 1 完成 ETF 策略精选后，阶段 2 聚焦个股筛选。原 `/stock-pick` 个股区已有 V1–V12 硬排雷、池内相对分位与 3/5 年股价年化展示，但存在四处短板：
  1. 长期走弱/夕阳个股仅在风险清单里提示，无法在筛选条件中自动过滤，容易把「估值便宜但连跌多年」的价值陷阱排进前几名；
  2. 短名单（≤ 60 只）未复用本地数据仓库 `md_financial_report` 与 `md_valuation_daily`，缺少 3 年营收/净利复合增速、经营现金流含金量、商誉/应收风险与自身历史 PE 分位，也缺少 PEG 指标；
  3. 短名单个股抓日线每次都先打东财 `push2his`，未复用仓库 `md_price_daily` 中已有的新鲜长日线；
  4. 个股卡片缺少直达 `/code-lookup?code=...` 的深度分析入口。
- 决策：
  1. 新增纯函数 `StockProspectRules`（章程 §4.1），在保持原有池内相对分位与排雷逻辑完全兼容的前提下，对短名单个股计算多期财报质量（3 年营收/净利 CAGR、OCF/净利、商誉/净资产、应收/营收、流动比率）、同源本地自身 PE 历史分位（`md_valuation_daily` + `ValuationMath`，严禁拿 `f115` 拼接）、PEG（明确标示 3 年复合或单期口径）、长期趋势防夕阳判定（`sunsetRisk`）与四维绝对前景评估分（覆盖率向 50 收敛），严守 §1 禁止词表。
  2. `WarehouseRepository` 新增 `financialsAvailableAsOfBatch` 与 `valuationSeriesBatch`，`EtfResearch` 新增容错批量读仓方法 `warehouseStockBars` 与 `warehouseStockData`；短名单抓日线优先复用新鲜的本地仓库前复权序列，降低东财外呼消耗。
  3. `ScreenerParams` 新增 `excludeLongTermWeak`（API 未传默认 `false` 保持向后兼容，前端默认开启并在口径摘要中公开排除数）；`ScreeningRules.Selected` 末尾新增可空字段 `prospect`（保留旧构造器与历史快照反序列化兼容）。
  4. Python `automation/warehouse/sync/financials.py` 新增 `sync_top_stock_fundamentals`，`warehouse_sync.py` 暴露 `--stock-fundamentals` / `--fundamentals-limit`，按最新全市场快照市值优先低频补齐多期财报与 PE 历史，遇 429 立即中止不重试。
  5. 前端 `/stock-pick` 个股卡新增前景评估徽章、PEG、本地自身 PE 分位与多期财报核对条、四维前景条、过滤开关及直达 `/code-lookup` 链接。
- 取舍：保留原有池内相对分位作为主排序轴，把绝对前景评估作为并行展示与夕阳硬过滤层，避免打破既有测试契约和用户对历史回放得分的可比性；仓库未覆盖某只个股时显式标明「待同步」，绝不补 0。
- 回退：`Selected.prospect` 与 `ScreenerParams.excludeLongTermWeak` 均为可空/默认关闭扩展，旧筛选历史快照可无损回放；取消勾选前端「排除长期走弱/夕阳标的」即可回到全量候选视角。

## ADR-017 市场观察消息面看板：大盘实时概览、7x24 快讯详情与 ETF 双层研判

- 日期：2026-12-07
- 状态：已采纳
- 背景：原 `/market-watch` 页面仅展示每日 18:00 的静态 ETF Markdown 日报与 6 张一期占位卡片，缺少盘中/盘后可实时抓取的大盘全景（指数点位、涨跌分布、两市成交额与缩放量、大盘点评）以及结合最新消息面对主流与自选 ETF 的直观倾向判定（利好 / 利空 / 震荡等待）与对应新闻详情查看能力。
- 决策：
  1. 升级 `/market-watch` 为上下双层结构：顶部参考同花顺大盘看板展示市场交易状态、核心指数点位、全市场涨跌分布条、总成交额及较上日放缩量、大小盘对比与大盘核心要闻点评；下方展示核心主流 ETF（默认 14 只涵盖宽基/科技/行业/红利/海外与黄金，支持分类筛选与自定义添加自选 ETF）的消息面倾向与重要新闻详情，原 ETF 行情日报保留为同页折叠/切换面板。
  2. 数据源经探针实测并按封禁面严格隔离：大盘指数与 ETF 实时报价优先走腾讯 `qt.gtimg.cn` 单次批量请求（新浪 `hq.sinajs.cn` 兜底）；较上日成交额对比走搜狐指数日线 `q.stock.sohu.com/hisHq`（完全规避高封禁风险的东财 `push2his` 与 `clist`）；三市涨跌家数与大盘主力净流入走东财 `ulist.np` 单次请求（查沪/深/北三指，遇冷却/限流绝不重试并独立降级）；实时消息面与新闻正文详情主走新浪 7x24 财经快讯 `zhibo.sina.com.cn`（A股/焦点/宏观/行业/国际标签，原生带完整快讯正文与原文链接），辅以东财资讯搜索 `content` 摘要与本地 `md_event` 回退。
  3. 延续 ADR-001「规则打底、AI 增强可回退」原则：新增纯函数 `MarketPulseRuleEngine`，结合消息面极性/重要度打分与当日盘面涨跌印证输出封闭三态倾向（`BULLISH` 利好 / `BEARISH` 利空 / `WAIT` 震荡等待）及理由；配置 `DEEPSEEK_API_KEY` 时可叠加 DeepSeek 结构化消息面综合研判，超时、未配置或校验不通过时无缝回退规则结论，严守不设目标价、不承诺收益与免责声明边界。
  4. 权限与配额保护：读取看板 `GET /api/market-pulse` 对管理员与公开 Demo 开放并共享短时缓存；强制穿透缓存实时抓取重算 `POST /api/market-pulse/refresh` 仅管理员可触发。新增每日收盘后自动归档版次 `market_watch_pulse`（`15:35` 定时同步入库），复用 `market_watch*` 公共简报可见性与订阅推送链路。
- 取舍：消息面三态倾向反映近期公开资讯催化与当日盘面共振状态，不等同于长期估值低位建仓信号（后者仍由 `/stock-pick` 与 `/code-lookup` 承担），页面显式区分口径并附直达代码查询深度诊断入口。
- 回退：前端切回 `LatestWatchCard` 单卡片视图、停用 `market_pulse_report` 定时同步即可无损回退，不改动既有数据库表结构。

## ADR-018 消息面看板六维深化：估值共振、QDII 溢价风控、量价真伪、持仓打通、盘中哨兵与 T+N 账本

- 日期：2026-12-07
- 状态：已采纳
- 背景：ADR-017 建立了实时大盘与 ETF 消息面基础看板后，实战中仍需防备四类典型风险：高位出利好盲目追高或低位出利空恐慌错杀、跨境 QDII 利好当日场内被抢出极高溢价（探针实测纳指 ETF 溢价曾达 +17.86%）、L3 题材吹风早盘冲高回落“一日游”、以及消息面信号缺乏事后客观 T+N 跟踪与盘中突发即时提醒。
- 决策：
  1. **消息面 × 估值位置四象限共振**：零外呼复用本地 `market_valuation_history`（各自口径下的 PE 分位）与同源前复权长日线（1 年价格分位，供黄金等无 PE 标的回退），将每只 ETF 映射为四象限（`LOW_BULLISH` 底部共振·重点关注、`LOW_ACCUMULATE` 左侧磨底·底仓钝化观察、`HIGH_HARVEST` 高位利好·谨防波段兑现、`HIGH_DEFEND` 高位承压·严格防守）及中位观察。
  2. **实时 IOPV 溢价率熔断灯与全球隔夜风向**：从腾讯批量行情原生提取 ETF 实时参考净值 `[78]` 与折溢价率 `[77]`（经算术核验分毫不差），按 `< 2.5%` / `2.5%~5%` / `>= 5%` 三级亮灯，`DANGER` 红灯自动在研判理由前置「勿场内高溢价追买」；顶部新增全球跨市场风向条（腾讯美股纳指/标普与港股恒指/恒科 + 新浪富时 A50 期指/纽约黄金/离岸人民币）。
  3. **消息含金量三级分类与量价真伪成色校验**：将消息按实质动作分为 `L1`（硬核·真金白银/法定决策，权重 ×1.5）、`L2`（规划·部委指导/官方统计，×1.15）、`L3`（快讯·市场观点，×0.85）；结合腾讯量比 `[49]` 与日内高低价振幅留存度识别 `CONFIRMED_STRONG`（放量收强·资金真认）与 `FADE_WARNING`（冲高回落·防一日游兑现，无 L1 硬核支撑时自动降为震荡等待）。
  4. **前端组合持仓专属视角打通**：前端直接读取并监听 `/code-lookup` 本地保存的 `Portfolio`（计划资金、6 类底仓目标与实际持仓），自动将池外持仓 ETF 带入请求，支持一键筛选「我的持仓/组合」并在卡片展示当前类内已用成数、底仓达标状态与持仓浮盈亏。
  5. **高门槛盘中突发推送哨兵**：新增 `MarketPulseAlertSentinel`，仅在工作日盘中（`09:25–15:05`）命中 L1 最高级宏观重磅新快讯或核心 ETF 涨跌突破 `±2.5%` 且伴随重点消息时触发，受每日上限（默认 3 次）与 `PushLogService.claimScheduled` CAS 唯一键约束，向已订阅「ETF消息面」的用户启用渠道即时外推。
  6. **历史信号 T+1 / T+3 / T+5 回测账本**：新增 `V16__market_pulse_journal.sql` 与启动自愈 `MarketPulseSchemaRepair`，每日盘后/归档幂等写入 `market_pulse_signal_journal`，利用同源前复权日线自动对齐并回填未结算信号的 T+1 / T+3 / T+5 真实累计涨跌幅，客观统计利好/利空触发后的收涨比例与中位收益。
- 取舍：回测账本完全使用客观历史前复权序列结算，样本不足时如实展示「累积中」，严禁伪造初始胜率；盘中哨兵例行巡检只跑确定性规则不调计费 LLM，严控成本与噪音。
- 回退：`market.pulse.sentinel-enabled=false` 可一键关闭盘中突发外推；新增 DTO 字段前端均做了可空兼容，停写 `market_pulse_signal_journal` 不影响实时看板与日报生成。

## ADR-019 估值精选与代码查询数据覆盖补齐：东财域名族冷却隔离、全链路日线兜底与按需财报直连补库

- 日期：2026-12-07
- 状态：已采纳
- 背景：用户反馈「估值精选」和「代码查询」中仍有大量股票与 ETF 缺失数据（如 ETF 近 5 年年化普遍显示「样本不足」、成分股盈利成长普遍显示「待补充」、代码查询与个股精选缺失日线/估值历史/多期财报、池外热门 ETF 匹配不到跟踪指数）。现场排查定位到五处连环断层：
  1. **封禁面误连坐**：实测 `push2his.eastmoney.com`（K 线）掐连接时，`push2.eastmoney.com`（实时报价）与 `datacenter-web.eastmoney.com`（估值分析与 F10 财报）仍稳定 200 OK；但 Java 侧事后冷却共用单一 `eastmoney` 键，`push2his` 一旦被拒即顺带锁死 `datacenter-web` 与 `push2` 10 分钟。
  2. **个股日线无腾讯兜底且腾讯报价丢字段**：代码查询与低估精选的日线兜底原先只覆盖 ETF，个股在 `push2his` 受限时 100% 无日线；同时 `AltQuoteSource` 解析腾讯行情时将 `peTtm`/`pb`/`turnoverRate` 置空，导致个股降级报价丢失估值与换手。
  3. **ETF 预取日线仅 800 根（≈3.2 年）且查询上限锁死 800**：不足 5 年年化所需的 1000 根（1250×80%）门槛，导致池内老牌 ETF 近 5 年年化普遍「样本不足」。
  4. **财报采集字段不全、读取窗口过短且强依赖外部 Python worker**：旧 `RPT_DMSK_FN_BALANCE` 未返回标准流动资产、流动负债与商誉且报告期顺序不一；Java `InstrumentFactsService` 仅读 8 期季报（2 年）无法计算 3 年年报 CAGR；单后端运行或 `warehouse` 容器未拉起（部署脚本此前仅 `up backend poller`）时，`md_financial_report` 与 `md_index_constituent` 长期为空；且 Python `DAILY_INDUSTRY` 仍定时调用高封禁风险的东财 `clist`。
  5. **深证系指数无成分股来源、池外 ETF 跟踪指数匹配过严、北交所符号映射错误**：创业板（`SZ399006`）、央视 50（`SZ399550`）等无 `csindexCode` 指数无成分股权重；池外 ETF 的 `跟踪标的`（如「中证全指证券公司指数」「上证科创板50成份指数」）因精确字符串比较无法命中池内简称；北交所代码（含 `920xxx` 新号段）在东财/腾讯符号中被误判。
- 决策：
  1. **事前排队共享、事后冷却按域名族隔离**：`MarketProviders.of` 保持东财三域名共享事前 150ms 发车限速桶不变；事后封禁冷却拆分为 `eastmoney`（`push2` 行情）、`eastmoney-kline`（`push2his` 日线）、`eastmoney-datacenter`（`datacenter-web` 清单/估值/财报），任一子域限流绝不再锁死其余存活子域，严守「单源被拒绝不重试」。
  2. **个股日线与报价全面补齐腾讯兜底 + 北交所符号修复 + 仓库读侧单源锁**：代码查询（`OnDemandSyncService`）与低估精选短名单个股（`StockScreenerService`）在 `eastmoney-kline` 冷却或失败时切换腾讯前复权日线翻页兜底，严格遵循 `md_price_daily` 单标的锁定单一 `source`（已有 `eastmoney-kline` 时绝不混写 `tencent-kline`，且 `WarehouseRepository` 读侧按最新一根 `source` 强制同源过滤）；`AltQuoteSource` 恢复解析腾讯个股报文中的正 `PE(TTM)`、`PB` 与换手率，并支持 `bj` 市场符号。
  3. **F10 标准多期财报（28 期抓 / 24 期读）与代码查询、低估精选直连补库**：新增 Java `StockFinancialClient`（URL 过滤引号编码 `%22` 与线协议对齐）并同步升级 Python `eastmoney.py`，采用 `RPT_F10_FINANCE_MAINFINADATA` + `RPT_F10_FINANCE_GBALANCE` + `RPT_DMSK_FN_INCOME` 提取最多 28 期（约 7 年）完整财报（补齐流动资产、流动负债、商誉、应收账款、利息费用）；`OnDemandSyncService` 在首屏预算内对缺失或残缺财报的个股直接拉取并写入 `md_financial_report`，`EtfResearch.backfillMissingStockData` 为低估精选最终入选但尚未入仓的个股按限额补齐多期财报与同源 PE 历史并重算前景分，`InstrumentFactsService` 读取上限扩至 24 期以支撑年报 3 年 CAGR。
  4. **ETF 1500 根 5 年长日线、非中证代表 ETF 季报持仓、启动自愈预热与池外 ETF 跟踪匹配增强**：`index_pool_sync.py` 预取窗口升至 1500 根（仅在本地不足 1250 根时翻第 2 页，日常仍单页增量），`EtfPriceHistoryServiceImpl` 查询上限同步升至 2000；新增后台低频自愈预热协调器 `PoolDataWarmupRunner`，在单后端运行或容器刚拉起尚未到次日批处理时，自动差量补齐不足 1250 根的池内 ETF 5 年长日线、缺失的中证 `top10new` 与天天基金 `FundArchivesDatas.aspx?type=jjcc` 前十大持仓权重以及成分股多期财报；扩展 `InstrumentFactsService` 跟踪指数标准化别名匹配并将新命中关系回写 `md_instrument`。
  5. **Python 调度与部署闭环**：默认停用 `DAILY_INDUSTRY`（东财 `clist`，需显式开启）、新增每日高关注个股基本面回填任务 `DAILY_STOCK_FUNDAMENTALS`、优化 `DAILY_ETF_EARNINGS` 按未达标指数优先补齐成分股财报，并在 `release-backend.sh` 与 `deploy-backend.yml` 中检测 `md_sync_job` 表就绪后自动一同拉起 `warehouse` 容器。
- 取舍：按需直连补财报与启动后台预热均严格运行在 `marketRestTemplate` 150ms 限速闸门之内，任何源遇到限流立即停手进入独立子域冷却、绝不重试。
- 回退：通过 `screener.stock-kline-max-live-fetches=0`、`screener.stock-fundamentals-max-live-fetches=0`、`warehouse.pool-warmup-enabled=false`、`warehouse.on-demand-enabled=false` 或 `WAREHOUSE_INDUSTRY_ENABLED=true` 可按模块回退；所有改动复用既有 `md_*` 与 `etf_price_history` 表结构，无需新增 DDL 迁移。

## ADR-020 ETF 策略代码回测实验室：四层隔离 Python 沙箱、同源前复权撮合与外部 AI 写码协同

- 日期：2026-12-07
- 状态：已采纳
- 背景：用户习惯结合外部 AI 研究并编写量化策略代码，希望在系统内新增上传/编辑 Python（`.py`）策略文件跑历史回测的能力，第一期聚焦 ETF，验证有效后逐步演进至模拟盘跟踪与量化交易执行。直接在公网 Web 端运行用户上传代码存在沙箱逃逸与凭据泄露风险，且外部 AI 默认不了解本系统的上下文接口。
- 决策：
  1. **外部 AI 零摩擦协同 + 内置 4 套实战模板**：提供可一键复制的标准化 Markdown Prompt 规范（`AI_STRATEGY_PROMPT_SPEC`）与声明式 `STRATEGY_META` 元数据静态解析；上传或拖入 `.py` 文件时自动经 `ast.literal_eval` 提取默认 ETF 池与可调参数，同时支持内置 DeepSeek 按自然语言生成/改写策略代码并自动过安全校验。
  2. **管理员门禁 + 四层隔离 Python 沙箱**：上传、校验、保存与执行自定义策略代码严格限定管理员（`ADMIN`）；公开 Demo 账号仅展示纯内存静态演示报告（`DemoBacktestFixtures`），不触发任何子进程与数据库写操作。执行链路采用：① Python AST 白名单审计（仅允许 `math/statistics/datetime/collections/numpy` 等纯计算模块，硬拦截文件/系统/网络模块、`open/eval/exec/getattr` 与一切 `__*` 双下划线属性访问）；② 受限 `__builtins__` 命名空间；③ Java `ProcessBuilder` `environment().clear()` 彻底剥离 `DB_PASSWORD`/`JWT_SECRET`/`DEEPSEEK_API_KEY` 等全部敏感环境变量并开启 `python -I` 隔离；④ 64KB 代码上限、POSIX `rlimit` 内存/CPU 约束与 15 秒硬超时强杀。
  3. **严格防未来函数与 A 股 ETF 真实撮合**：`StrategyContext` 所有行情与同源指数估值读取均按 `bisect_right` 截断至 `<= ctx.today`（附 420 自然日指标预热窗口）；默认采用 `NEXT_OPEN`（T 日收盘信号 → T+1 开盘价 ± 滑点成交）并支持切换 `SAME_CLOSE`、100 份整手买入、`T+1` 卖出限制（可切 `T+0` 适配跨境/黄金 ETF）、停牌与一字涨跌停拦截，同步输出策略、选定基准 ETF 与标的池等权买入持有三维净值曲线。
  4. **零侵入行情复用、单目录容器构建与二期模拟盘预留**：`BacktestDataService` 优先零外呼复用 `md_price_daily` 与 `etf_price_history` 同源前复权序列，本地不足时按需走 `EtfLiveKlineService`（腾讯长日线，不碰东财封禁面）补齐落库；沙箱脚本置于 `backend/src/main/resources/backtest/` 并在 `backend/Dockerfile` 内置轻量 `python3` + `python3-numpy`，保持 `docker build ./backend` 发布脚本零改动；新增 `V17__etf_strategy_backtest.sql` 与 `BacktestSchemaRepair` 启动自动补建 `quant_strategy`（已预留 `paper_trading_enabled`、`push_channel_ids_json`、`paper_state_json` 等二期模拟盘字段）与 `quant_backtest_run`。
- 取舍：沙箱禁止任意第三方 pip 包与外部网络调用，换取公网云服务器零凭据泄露与确定性可复现回测；常规技术/估值指标由 `ctx` 原生提供，高阶矩阵回归由 `numpy` 覆盖。
- 回退：移除 `/strategy-lab` 路由入口即可在前端下线；两张 `quant_*` 表独立无外键耦合，不影响任何既有简报、筛选与代码查询链路。

## ADR-021 股票与 ETF 投研全链路联动：跨模块状态中心、AI 对话本地数仓双引擎、零 clist 行业截面、同赛道 PK 与筛选历史复盘

- 日期：2026-12-07
- 状态：已采纳
- 背景：系统已具备「市场观察（`/market-watch`）」「低估精选（`/stock-pick`）」「代码查询（`/code-lookup`）」「AI 对话（`/chat`）」与「每日科技/行业简报（`/reports/:id`）」五大板块，但在日常投研工作流中仍存在六处衔接断点与功能空白：
  1. 每日归档的 `market_watch_pulse` 未纳入 AI 对话检索库与首页日报卡片/工作日推送缺失告警，科技类 ETF 提问（如「半导体 ETF 消息面」）易被 `ChatReportRanker` 判为纯 `TECH` 倒扣 `-40` 分；且 `/chat` 仅检索文本简报，未结合本地数仓中的客观估值分位、3/5 年 CAGR 与多期财报事实。
  2. 北证 50 指数（`899050` / `BJ899050`）在 `/market-watch` 大盘卡可看，但在 `/code-lookup` 无法解析代码与行情；代码查询对 ETF 未透出腾讯原生实时 IOPV 与场内折溢价率，组合面板仅按手工成本计权、缺少实时市值/浮盈亏与 JSON 备份导入导出。
  3. 市场观察、低估精选、代码查询与科技简报详情页之间缺少统一的自选/PK 对比篮子、ETF 实时消息面与估值共振交叉透出，以及从 AI/科技热点简报一键下钻对应产业链 ETF 的桥梁。
  4. 行业长期动能此前因 `sync/industry.py` 依赖高封禁风险的东财 `clist` 而搁置；同时核心指数池缺少零外呼跨阈值状态雷达、2~4 只标的横向同台 PK 对比，以及低估精选历史快照的事后客观涨跌复盘。
- 决策：
  1. **补齐消息面衔接、北证 50 解析与 ETF 实时 IOPV 透出**：`ChatServiceImpl` 纳入 `market_watch_pulse` 检索，`ChatReportRanker` 新增 `MARKET_ANCHORS` 消除「科技主题 + ETF/行情锚点」误扣分；`Dashboard.tsx` 同步覆盖 `market_watch_pulse` 与 `MARKET_PULSE_DIGEST`；`InstrumentResolver` / `MarketCodes` / `CodeLookupPage` 全面支持 `BJ899050`（北证 50 指数，东财 `0.899050` / 腾讯 `bj899050`）与单字中文联想搜索；`AltQuoteSource` 解析腾讯 88 字段 ETF 报文 `[78]` IOPV 与折溢价率透出至 `CodeLookupV2DTO.QuoteView` 与 `EtfResearchCard`（新增契约单测守护）。
  2. **跨模块投研状态中心与多页深度联动**：前端新增 `utils/investmentStore.ts`（基于 `safeStorage` 与 `briefmind:investment-sync` 跨组件事件），打通自选观察池、最多 4 只标的的 PK 对比篮子、带中文名称的最近查询、组合实时现价市值/浮盈亏/超配提醒及一键 JSON 备份导出与恢复；代码查询页查询 ETF 时通过 `LivePulseStrip` 直接展示 `/api/market-pulse` 7×24 消息倾向与估值四象限共振；简报详情页新增 `ReportEtfAnchors`，按正文关键词自动匹配半导体/算力通信/恒生科技/软件计算机/机器人新能源等产业链代表 ETF 直达代码查询与市场观察。
  3. **AI 对话「简报 + 本地数仓客观事实」双引擎检索**：新增零外部网络请求的 `ChatMarketFactsRetriever`，自动识别提问中提及的 6 位代码或核心指数/ETF 简称，提取本地 `market_valuation_history`、`etf_price_history` 与 `md_*` 数仓中的 PE 分位、3/5 年年化、最大回撤及最近财报构成高优先级 `FactPassage` 注入上下文，并在 `ChatResponseDTO.SourceItem` 附带 `lookupCode` 供前端一键跳转 `/code-lookup?code=...` 核验。
  4. **零 `clist` 本地行业经营截面与核心池阈值观察雷达（章程 §9.14）**：新增纯函数 `IndustryMomentumRules` 与只读零外呼 `IndustryMomentumService` / `ScreenerInsightsController`（`/api/stock-screener/industry-momentum`、`/threshold-radar`），直接复用本地预取快照（`ScreenerPrefetchService`）汇总有效样本 ≥3 只行业的市值占比及较约 30 天前基线快照的份额变化、ROE/营收增速/净利增速中位数与双负收缩占比，划分为「当期扩张 / 分化修复 / 经营平稳 / 当期收缩风险」四态并在 `/stock-pick` 与 `/code-lookup` 同行对照标签页同步呈现；同时扫描 47 只核心指数与代表 ETF 提取「低位站上 MA20 / 估值低位区 / 偏高位置风险观察 / 长周期走弱警示」清单，全量文案零禁止词。
  5. **同赛道 2~4 只标的 PK 对比与历史筛选快照事后复盘**：代码查询页新增 `ComparePanel`（内置四大热门赛道预设与跨页对比篮子，同台对比估值分位、一年价格分位、3/5 年年化、回撤修复、IOPV 溢价率、六维评分及基于同源收盘序列的近 60 交易日日收益皮尔逊相关系数）；后端新增零外呼 `ScreenerHistoryReviewService`（`GET /api/stock-screener/history/{id}/review`），客观对比历史快照记录价与本地最新收盘价，统计稳健低估/低估成长/达标 ETF 三组平均及中位涨跌、正收益占比与跑赢同期沪深 300ETF（`510300`）比例，缺最新价显式标注待同步、绝不补 0。
- 取舍：行业截面、核心池雷达、AI 对话事实检索与筛选历史复盘全部坚持「100% 零外部网络请求、只读本地预取库与数仓」，彻底杜绝因页面浏览或对话触发东财封禁；PK 对比并发上限锁定 4 只以保护按需查询配额。
- 回退：`ScreenerInsightsController` 独立于 `StockScreenerController`，`ChatServiceImpl` 与 `CodeLookupV2DTO.QuoteView` 均保留旧构造器兼容；前端各联动组件在接口无数据时自动静默折叠，无需任何数据库 DDL 迁移即可按模块独立开关或回退。

## ADR-022 数据抓取防风控与每日滴灌式慢同步：休市零重复外呼、跨进程冷却互通、增量追平与数仓健康监控

- 日期：2026-12-07
- 状态：已采纳
- 背景：ADR-019 补齐数据覆盖后，持续运行仍存在六处风控放大与重复抓取隐患：① 休市/盘后（含周末）每次点击低估精选或代码查询仍重复外呼实时现价，且短名单个股现拉日线只存内存未落 `md_price_daily`；② Java `SharedRateLimitStore` 与 Python `EASTMONEY_HOST_KEYS` 的东财子域冷却 Key 不一致，一端触发 429 后另一端仍继续发车；③ 个股日线与 PE 历史缺 1 天就重拉 10 年全量，春节/国庆长假期间用自然日差判断陈旧会反复触发无效补库；④ `PoolDataWarmupRunner` 单轮启动拉 90 只且无节流停顿，易在部署重启瞬间拉高并发风险，而全市场个股财报与缺失长日线缺乏「每日拉一点、慢慢拉完」的细水长流机制；⑤ 缺少零外呼的管理员观测面板查看本地数仓覆盖率与各外部源实时冷却状态。
- 决策：
  1. **休市/盘后现价复用与短名单日线落库沉淀**：`ScreenerCache` 与 `OnDemandSyncService` 识别 A 股交易时段（工作日 `09:20–15:05`），盘中保持原实时/60 秒短缓存行为，休市时段将非空实时报价直接复用至下一交易日开盘前（`09:20`），休市期反复查股零现价外呼；`StockScreenerService` 通过 `EtfResearch.saveWarehouseStockBars` 将短名单个股实时拉回的 >=60 根前复权日线在严格满足 `md_price_daily` 单源锁后顺手落库复用。
  2. **Java / Python 跨进程限流冷却键名彻底统一**：`SharedRateLimitStore` 将 `eastmoney-kline`、`eastmoney-datacenter`、`eastmoney-notice`、`eastmoney-news` 统一映射至与 Python 完全一致的 `eastmoney:push2his`、`eastmoney:datacenter-web`、`eastmoney:notice`、`eastmoney:search`，`eastmoney` 主通道同时读写 `eastmoney:interactive` 与 `eastmoney:push2`，实现双端共享 MySQL `md_source_state` 冷却互认，遇限流绝不重试。
  3. **长历史增量追平与基准交易日防长假误刷**：`OnDemandSyncService` 对本地已有 >=250 根日线且仅缺 `<=45` 天的个股改走最近 90 根增量追平，对已有 >=400 条 PE 历史且仅缺 `<=45` 天的个股改走 `StockValuationClient.fetchRecentHistory(code, 40)` 增量追平；同时以本地 `ETF:510300` / `INDEX:SH000300` 最新收盘日作为权威最近交易日（节假日期间不再误判本地收盘价陈旧）。
  4. **财报季窗口感知 + 每日滴灌式慢同步**：`PoolDataWarmupRunner` 将每 6 小时单轮成分股财报预热上限从 `90` 温和降至 `25` 并为每只增加 `350ms` 节流停顿；Python `financials.py` 引入 `expected_latest_report_date(as_of)`，非财报披露季（非 4/8/10 月）只要已拿到预期最新报告期即视为覆盖完成不再按 30 天重复刷旧年报；`sync_top_stock_fundamentals` 与 `warehouse_worker` 每日盘后定时滴灌 20 只高市值个股（可由环境变量调节）的财报、同源 PE 历史及缺失（<250 根）腾讯前复权长日线，细水长流自然补满全库。
  5. **零外呼管理员数仓健康度与冷却监控**：新增 `GET /api/admin/warehouse-health`（纯读库零外呼，`SecurityConfig` 与 `SecurityUtils.isAdmin()` 双重管理员门禁）及 `/admin` 页面顶部「数据仓健康度与限流状态」卡片，实时展示 47 只指数池 5 年长日线/权重/财报达标数、个股入仓覆盖数、同步队列计数与各数据源冷却状态。
- 取舍：单轮降速到「每 6 小时 25 只成分股 + 每日 20 只高市值个股」会让冷库首次填满周期拉长到数周，但彻底消除了集中触发东财风控的风险；已入库标的日常增量追平几乎不消耗外呼配额。
- 回退：通过 `warehouse.pool-warmup-earnings-limit` 与 `WAREHOUSE_STOCK_FUNDAMENTALS_LIMIT` 环境变量可随时按需调大或关闭滴灌节奏；全部改动零 DDL 变更，不影响既有选股打分与查询契约。

## ADR-023 投研核心量化口径修正与双端抓取减负：前复权除权保护、位置/趋势解耦、TTM 财务年化、六维全接通与快照合并

- 日期：2026-12-12
- 状态：已采纳
- 背景：对股票与 ETF 投研全链路做深度代码审计后，识别出五处影响决策与指标严谨性的隐性缺陷，以及三处可显著降低外呼风控的冗余抓取：
  1. **前复权增量追平除权断层**：`OnDemandSyncService`（90 根增量）、`EtfLiveKlineService`（800 根尾部单页）与 `index_pool_sync.py` 在股票分红送转或 ETF 派息除权后，若仅覆盖最近 N 根新前复权日线，会在区间边界留下 -5%~-50% 假跳空断层，污染年化、最大回撤与策略回测净值。
  2. **`DecisionEngine` 位置与趋势混算**：原位置分将估值、价格、趋势三轴简单相加，导致主升浪泡沫高位（估值 -1、价格 -1、趋势 +1 → 总分 -1）永远不被判为 `HIGH` 而被判为 `NEUTRAL`/`HOLD`，且真底部下跌（+1、+1、-1 → +1）被误判 `NEUTRAL`；同时海外/港股 ETF 因无 A 股成分股财报，在代码查询 V2 被误锁在 `WAIT`。
  3. **非年报期财报口径失真**：`InvestmentScoreModel` 与 `StockProspectRules` 直接拿 Q1/Q2/Q3 季报的存量应收账款除以累计季报营收（Q1 放大约 4 倍）、直接拿单季 ROE 对比年化锚点、仅凭单季季节性负 OCF 硬判严重质量风险。
  4. **已有数仓数据未接入六维评分**：个股第 6 维「行业同行」、ETF 跟踪质量里的「实时折溢价率」、指数第 5/6 维「成份盈利 / 行业景气」均已有零外呼本地或腾讯实时数据，但评分模型仍硬编码 N/A。此外 `ScreeningRules` 稳健档维度名义权重和为 `1.05`，回测沙箱 `_limit_ratio_for_etf` 漏判创业板核心 ETF（`159915`/`159949` 等）20% 涨跌停且静默丢弃早期非正前复权日线。
  5. **每日双份全市场快照与周末无效抓取**：15:30 Java `ScreenerPrefetchTask` 与 17:00 Python `DAILY_MARKET_SNAPSHOT` 每天重复拉取全市场 `RPT_VALUEANALYSIS_DET` + `ulist`；`jobs.py` 未跳过周末导致周六日照常入队全套行情/目录抓取；`sync_top_stock_fundamentals` 在估值 30 天过期时会连带重抓 28 期财报且硬排除了 `PE>45` 的高成长科技股、红利金融股与北交所标的。
- 决策：
  1. **前复权除权漂移自动检测与全量覆盖**：在 `OnDemandSyncService`、`EtfLiveKlineService` 与 `index_pool_sync.py` 增量写入前，比对新旧同源序列重叠交易日收盘价；一旦相对偏差 `>= 0.1%` 即判定发生除权除息，自动升级全量翻页覆盖（若当次预算不足或冷却则跳过增量写并标记 `syncPending`，绝不制造断层）。
  2. **`DecisionEngine` 位置/趋势解耦 + 海外 ETF 豁免与高溢价拦截**：位置轴仅由「估值位置 + 价格位置」决定（`>= +1` 判 `LOW`、`<= -1` 判 `HIGH`、`0` 判 `NEUTRAL`），趋势轴专司时机判定；识别海外/跨境 ETF 豁免 A 股成分股财报门槛，同时对所有 ETF 启用实时 IOPV 溢价硬风控（`>= 3.0%` 阻断场内 `ACCUMULATE` 并提示场外联接定投，`>= 1.5%` 风险提示）。
  3. **统一 TTM / 年报财务口径（`FinancialMetricsMath`）**：按「年报直取 → 精确 TTM（本季 + 上年年报 − 上年同季）→ 最近 15 个月内年报回退 → 单季年化参考」四级口径计算 ROE、OCF/归母净利与应收/营收；`StockProspectRules` 仅对全年/TTM 口径负现金流触发硬性 `severeQualityRisk`。
  4. **零外呼接通六维评分全部缺失维度 + 细节修正**：`FactsSnapshot` 兼容扩展可空 `PeerContext` 与 `IndexResearchContext`，`InstrumentFactsService` 零外呼复用本地预取快照与 `EtfResearch` 填充，`InvestmentScoreModel` 升至 `code-lookup-v2-p7`（自动失效旧缓存）并接通个股同行、ETF 实时折溢价与指数成份盈利/行业景气；`ScreeningRules` 稳健档权重规整为 `35% / 30% / 20% / 15%`（总和 `1.00`）；`backtest/engine.py` 补齐创业板 ETF 20% 涨跌停并在日志显式提醒非正前复权收盘价。
  5. **双端快照合并 + 周末调度门控 + 滴灌拆单增量**：`ScreenerPrefetchTask` 盘后预取成功后零外呼镜像写入 `md_instrument` 与 `md_valuation_daily`（`source=eastmoney-quote-snapshot`），Python `snapshot.py` 检测到当日已有 `>= 500` 条记录即零外呼 `SKIPPED`（失败时自动兜底）；`jobs.py` 在周六/周日跳过行情/快照/目录/画像/快讯类任务，仅保留低频冷库滴灌；`eastmoney.py` / `valuations.py` 新增单页增量 `recent_limit=40`，`sync_top_stock_fundamentals` 拆开 `need_fin` 与 `need_val` 独立执行并放宽 PE/PB/金融/北交所覆盖范围。
- 取舍：不改动任何数据库表结构（零 DDL 迁移），不改前端 DTO 结构（六维评分维度与决策四问复用既有字段），保持所有旧构造器与旧夹具 100% 向后兼容；回测引擎继续坚守纯内存沙箱隔离。
- 回退：`FactsSnapshot` 新增字段均为空安全回退 N/A；Python `snapshot.py` 在 `md_valuation_daily` 无当日数据时自动回退原生抓取；`RULES_VERSION` 递增仅使旧分析缓存自然重算，无持久化破坏。

## ADR-024 个人实盘持仓监控中心与同花顺零风控打通（方案 A）

- 日期：2026-12-12
- 状态：已采纳
- 背景：用户实盘交易通过中国银河证券 + 同花顺完成；原先「代码查询」页里的组合持仓仅存在浏览器 `localStorage` 且只支持 ETF，无法跨设备同步、无法监控个股、无法直接承接同花顺实盘持仓，也没有盘后/盘中自动体检与推送能力。同时同花顺未向个人开放官方 REST/OAuth API，走模拟登录或桌面挂钩存在违约与封号风险。
- 决策：
  1. **云端三表持久化与启动幂等补建**：新增 `V18__user_portfolio_monitor.sql`（同步 `init.sql`）及启动自动补表组件 `PortfolioSchemaRepair` / `PortfolioSchemaRepairRunner`，创建 `user_portfolio_account`（账户设置、风控阈值、目标配比、推送开关及为未来 `MINIQMT` 预留的 `sync_source`）、`user_portfolio_holding`（股票与 ETF 统一持仓明细）与 `user_portfolio_sync_log`（同步审计日志）。
  2. **同花顺零费用多格式解析与预览确认闭环**：`TonghuashunHoldingsParser` 零额外 Maven 依赖兼容 GBK/UTF-8 `.csv`/`.tsv`/`.txt`、制表符/HTML 表格伪 `.xls`、纯 JDK ZIP+XML 解析标准 `.xlsx`、以及自由文本/手机同花顺截图文字；针对手机同花顺持仓页不显示 6 位代码的特点，借助本地 `IndexFundPool` + `md_instrument` + `screener_universe_stock` 5000+ 标的字典按简称反查代码；所有导入统一先预览、支持行内修正并选择全量覆盖或增量合并再入库。
  3. **三层截图识图策略（0 元本地优先、可选视觉 API）**：`PortfolioVisionOcrClient` 按「可选多模态视觉 API（`PORTFOLIO_VISION_API_KEY`）→ 宿主机免费离线 `rapidocr_onnxruntime` → 手机相册/微信提取文字粘贴 0 元兜底」三级优雅降级，不向后端 Docker 镜像塞入重型模型依赖。
  4. **单次批量实时行情 + 零外呼本地数仓诊断 + 自动推送**：`PortfolioService` 对持仓标的合并为 1 次带缓存（盘中 45s / 休市 10m）的腾讯批量行情请求（同时拿到 ETF 实时 IOPV 与折溢价率），其余日线 MA20/MA60、1 年价格分位、个股/指数 PE 分位、行业与市场观察四象限全部零外呼复用本地数仓与内存缓存；`PortfolioRules` 纯函数产出组合 0–100 健康分、超配/高溢价/回撤/高位浮盈/消息面预警与再平衡核算；`PortfolioMonitorScheduler` 复用既有 `PushDispatcher` 与 CAS 幂等日志在工作日 15:15 推送收盘体检，10:30 / 14:15 执行高门槛异动巡检。
  5. **权限与前端体验**：`SecurityConfig` 放通已登录用户访问 `/api/portfolio/**`，`PortfolioController` 内为公开 Demo 提供纯内存只读静态夹具（`DemoPortfolioFixtures`）并拦截写/导入/推送；前端新增独立懒加载页面 `/portfolio`（`PortfolioPage.tsx`、`TonghuashunImportModal.tsx`、`PortfolioPage.css`，100% 复用 `index.css` 语义 Token），并支持从旧 `localStorage` ETF 仓位一键迁移上云。
- 取舍：不触碰同花顺账号密码，需要用户在发生调仓时通过导表或截图/粘贴文字触发一次同步（约 5 秒）；但数据库 `sync_source` 与接口契约已预留 `MINIQMT`，未来用户若在银河开通 miniQMT，仅需新增本机推送脚本即可无缝升级为全自动同步。
- 回退：新增三张表独立于既有数仓与业务表，删除路由或将 `portfolio.monitor.enabled=false` 即可关闭自动监控推送，不影响既有任何投研功能。

## ADR-025 个人持仓每日三时段（盘前/午间/盘后）新闻政策研判与未持有优质 ETF 推荐

- 日期：2026-12-12
- 状态：已采纳
- 背景：用户希望「我的持仓」不止做仓位与盈亏体检，而是能在每个交易日**盘前（09:00 前）、午间盘中（11:30–13:00）、盘后（15:00 后）**三个关键窗口自动汇总当日新闻、政策与隔夜外盘，对每只持仓判断偏利好/偏利空并给出明确的**短线 vs 长线**参考观点，同时结合当前组合短板推荐未持有的优质 ETF。
- 决策：
  1. **三时段研判归档持久化与自动补表**：新增 `V19__portfolio_briefing_reports.sql`（同步 `init.sql`）并在 `PortfolioSchemaRepair` / `PortfolioSchemaRepairRunner` 中幂等补建 `user_portfolio_briefing` 表，按 `(user_id, trade_date, session_type)` 唯一归档盘前（`PRE_MARKET`）、午间（`MIDDAY`）、盘后（`POST_MARKET`）研判，支持历史回看与按需即时刷新。
  2. **零封禁新闻/政策与跨市场隔夜事件映射**：复用既有新浪 7×24 四路快讯（L1/L2/L3 分级与极性）及全球隔夜外盘（美股/港股/A50/纽约黄金/离岸人民币），由纯函数 `PortfolioBriefingEngine` 建立覆盖养殖、卫星军工、地产、半导体、恒生科技/中概、黄金、消费、创业板、红利等 15+ 主题关键词与跨市场映射规则，计算每只持仓的利好/利空/多空交织/中性倾向，并合成短线（1–2 周）与长线（6–24 个月）对照策略。
  3. **本地 47 池未持有优质 ETF 精选推荐**：`PortfolioBriefingService` 通过单次腾讯批量行情（含 IOPV 溢价）+ 本地批量估值与日线（零东财外呼），自动剔除用户已持有与实时溢价 ≥1.5% 的标的，输出「长线低估互补」（结合用户攻守风格缺口优先推荐防守/宽基互补）与「短线催化观察」两档精选 ETF 清单。
  4. **DeepSeek 综合总结 + 三时段定时自动推送**：`PortfolioMonitorScheduler` 在工作日 `08:40`（盘前）、`12:00`（午间）、`15:20`（盘后）自动为有持仓的用户生成并归档时段研判，对开启推送的用户走 `PushDispatcher` CAS 幂等推送；DeepSeek 超时或 Demo 态自动降级为完整纯规则总结，严守合规零禁止词。
  5. **前端工作台升级**：新增 `PortfolioBriefingSection.tsx` 嵌入 `/portfolio` 顶部主视觉区，提供三时段 Tab 切换、近 21 期历史归档下拉、重点事件流（带关联持仓高亮与安全外链）、DeepSeek 总结、逐只利好/利空与短长线对照表以及未持有 ETF 推荐卡片。
- 取舍：为防止外部高频请求触发限流，新闻流主源坚定复用稳定无封禁风险的新浪 7×24 与全球外盘风向，候选 ETF 精选严格复用本地 47 池与单次腾讯批量行情；若需要补充个股公告/深度研报，用户可一键点击持仓跳转 `/code-lookup` 按需深入。
- 回退：通过 `portfolio.monitor.enabled=false` 可一键关闭定时生成与推送，新增表与组件独立解耦，不影响既有持仓同步与监控。

## ADR-026 实时财经资讯雷达（多源 7×24 爬取、利好利空标的映射与双区筛选工作台）

- 日期：2026-12-12
- 状态：已采纳
- 背景：用户希望在侧边栏「投研与行情」中新增独立模块（位于「我的持仓」与「策略回测」之间），持续实时爬取财经快讯并沉淀历史库，让用户一眼看清每条新闻「利好/利空什么标的」、支持按「某一天 + 单选/多选 ETF（如仅选沪深 300ETF）」严格精准筛选，并将展示明确拆为上区（最重要且目前有效的资讯）与下区（按发布时间由近及远排列的时间线）。
- 决策：
  1. **多源 7×24 实时抓取与跨源印证落库**：新增 `V20__realtime_news_radar.sql`（同步 `init.sql`）与启动自动补表 `NewsRadarSchemaRepair` / `NewsRadarSchemaRepairRunner`，建表 `market_news_item`（30 天滚动保留）；`NewsRadarCrawlerClient` 隔离接入新浪财经 7×24、同花顺 7×24 快讯（自带官方标红与代码线索）、华尔街见闻 7×24（自带重要度分值）三大稳定低风控源，在 `MarketProviders` 中为 `ths-7x24` 与 `wscn-7x24` 分配独立限速冷却桶，并支持用户在单选特定 ETF 时按需触发东财定向深挖；`NewsRadarService` 白天每 3 分钟、夜间每 15 分钟自动增量抓取，并对同事件多源报道自动合并印证来源与提权。
  2. **30 只核心 ETF 字典 + 跨资产反向传导映射**：纯函数 `NewsRadarRuleEngine` 内置覆盖核心宽基、科技成长、制造军工、消费医药农业、金融地产、红利周期与黄金海外的 30 只核心 ETF 映射字典及同指数姐妹 ETF 别名映射，结合美联储鹰鸽、避险地缘、芯片管制国产替代、猪周期、医药集采等跨资产专项规则，做到单条新闻精准输出多个受影响 ETF 的独立利好/利空方向与理由，并支持严格单标的隔离筛选（如单选 `510300` 沪深 300ETF 时上下两区仅保留与沪深 300 直接或宏观政策相关的资讯，过滤无关噪音）。
  3. **分层有效时长模型与上下双区布局**：按新闻性质赋予差异化有效时长（重大政策 7 天 / 宏观重磅 3 天 / 官方数据与行业事件 48h / 热点催化 24h / 盘面播报 12h），上区「核心精选」仅展示当前筛选条件下仍在有效窗口内的高权重 L1/L2 或标红重磅消息，下区「时间线」严格按 `published_at DESC` 由近及远完整呈现并标注「生效中 / 历史参考」。
  4. **持仓联动、动态情绪条与 AI 聚焦总结**：自动联动当前用户实盘持仓支持「仅看我持仓相关」与命中持仓徽章；随筛选条件动态计算多空比例条与受影响最热 ETF 热度榜；提供一键 DeepSeek「AI 聚焦总结」（含合规禁止词拦截与 Demo/超时纯规则降级）。
  5. **侧边栏独立入口与前端体验**：在 `App.tsx`「投研与行情」分组中于「我的持仓」与「策略回测」之间新增 `/news-radar`（「实时资讯」），配套 `IconNewsRadar`、`api/newsRadar.ts`、`NewsRadarPage.tsx` 与 `NewsRadarPage.css`（100% 复用 `index.css` 语义 Token，0 硬编码色值），支持 60s 自动无感刷新与全量详情/传导理由弹窗。
- 取舍：为防止外部媒体站点反爬，仅选用无需登录/无滑块的稳定公开 JSON 快讯接口并按独立冷却桶限流；历史跨天筛选依赖系统入库沉淀（首启及手动点击自动多页补抓近期底库，单选特定 ETF 时支持按需定向深挖）。
- 回退：配置 `news.radar.scheduler-enabled=false` 即可关闭定时后台抓取，新表与路由独立解耦，不影响既有任何行情与持仓模块。

## ADR-027 跨模块多源实时资讯打通、L1 DeepSeek 异步精标、节假日门禁与未来 7 天重磅财经日历

- 日期：2026-12-12
- 状态：已采纳
- 背景：系统此前已建成 `market_news_item` 三源 7×24 实时资讯库，但「我的持仓三时段研判」「代码查询」「AI 对话」仍各自读零散单源或缺失近 7 天消息上下文；L1 重磅快讯纯规则打标在复杂语境下容易误判；定时任务未拦截中国 A 股法定节假日；且缺乏「事前预告」的未来 7 天重磅财经日程。
- 决策：
  1. **增量扩展表字段与自动补列**：新增 `V21__news_radar_ai_and_calendar.sql`（同步 `init.sql`），更新 `NewsRadarSchemaRepair` / `NewsRadarSchemaRepairRunner` 幂等为 `market_news_item` 补齐 `ai_refined`、`ai_note`、`stock_codes`、`lead_etf_code`、`t1_return_pct`、`t3_return_pct` 六列。
  2. **跨模块零外呼统一接入多源库**：`PortfolioBriefingService`（盘前拉取完整隔夜 15:00 至早盘三源重磅、午间拉上午增量）、`ChatMarketFactsRetriever`（对提及标的自动注入近 7 天多源新闻）、`LivePulseStrip.tsx`（在 `/code-lookup` 同时支持 ETF 与 A 股透出近 7 天热点并一键直达 `/news-radar?target=CODE`）统一消费 `market_news_item`。
  3. **DeepSeek L1 重磅异步精标**：新增 `NewsRadarAiRefiner`（每次最多 6 条、每日限额 40 条、严格违规词拦截），入库后异步或通过 `POST /api/news-radar/ai-refine` 手动触发，精准校正方向、传导逻辑与有效时长，前端打上 `✦ AI 精标` 徽章并展示传导精解。
  4. **中国 A 股法定节假日门禁 + 持仓 L1 突发即时直推**：新增 `ChinaTradingCalendar`（覆盖 2025–2027 法定节假日与周末门禁）接入 `PortfolioMonitorScheduler` 与 `MarketPulseService`；新增 `NewsRadarBreakingAlertService`（L1 + 非中性 + 多源印证≥2 或分值≥82 + 2 小时内 + 命中用户持仓 + 单用户每日上限 3 条防重）。
  5. **未来 7 天重磅宏观财经日历**：新增 `MacroCalendarService`（对接华尔街见闻公开宏观日程接口，30 分钟缓存，自动映射受影响 ETF 与用户持仓）及 `GET /api/news-radar/calendar`，同步呈现于 `/news-radar` 顶部与盘前早报 48 小时预警。
- 取舍：AI 精标严控每日 40 条高权重 L1/标红配额，确保 API 成本极低且不拖慢常规快讯 0 延迟入库。
- 回退：可通过 `news.radar.ai-refine-enabled=false`、`news.radar.breaking-push-enabled=false` 独立关闭精标与突发直推。

## ADR-028 实盘持仓复盘与风控深度升级（净值曲线对比沪深300、自动 diff 记账、条件预警与调仓沙盘推演）

- 日期：2026-12-12
- 状态：已采纳
- 背景：个人持仓此前仅展示静态当前盈亏快照，无法回溯每日净值走势与是否跑赢大盘，每次重新同步同花顺也缺少自动交易流水记录，且缺乏单标的价格/估值条件闹钟与调仓前的风控相关性试算工具。
- 决策：
  1. **三张复盘与风控新表 + 自动补建**：新增 `V22__portfolio_analytics_and_alerts.sql`（同步 `init.sql`）并扩展 `PortfolioSchemaRepair` / `PortfolioSchemaRepairRunner` 幂等补建 `user_portfolio_daily_snapshot`（每日收盘账户净值快照）、`user_portfolio_trade_log`（同花顺同步/编辑自动 diff 交易流水）与 `user_portfolio_price_alert`（单标的条件预警闹钟），持仓云端表体系扩至 7 张。
  2. **每日净值曲线 vs 沪深300 & 盈亏归因**：交易日 15:20 自动拍下收盘净值快照，零外呼对比本地 `510300`（沪深 300ETF）同区间收益率与动态最大回撤，并计算单只持仓盈亏贡献排行。
  3. **同花顺同步自动记账与单标的条件预警**：在 `PortfolioService`（导入确认/新增修改/删除）中自动与旧持仓比对记录 `BUY_NEW` / `ADD` / `REDUCE` / `SELL_ALL` 及成本变化；支持设定价格上下穿、PE 历史分位低估、ETF 溢价超限四类条件预警，并在交易日盘中巡检自动推送（同日同规则防重）。
  4. **调仓沙盘推演（What-If）**：新增 `POST /api/portfolio/what-if`，零外呼基于本地 60 日前复权日线即时对比「调仓前 vs 调仓后」的组合健康分、攻守风格权重与高相关性持仓对变化。
  5. **前端复盘分析中心**：新增 `PortfolioAnalyticsSection.tsx`（四 Tab 嵌入 `/portfolio`，使用主题自适应 `<EChart>` 与 100% 语义 Token 样式）。
- 取舍：净值曲线随每日收盘快照自然累积，首日即可看到当日基准与完整归因，持续使用越久曲线越具参考价值。
- 回退：新增三张表与接口完全向后兼容，停用定时任务即可关闭快照与预警推送。

## ADR-029 量化与选股深度闭环（策略回测二期模拟盘、任意 A 股资讯与 T+N 兑现验证、低估精选 AI 横向排雷）

- 日期：2026-12-12
- 状态：已采纳
- 背景：为完整闭环「选股 → 看资讯 → 管实盘 → 跑回测 → 每日收信号」投研工作流，需要落地策略回测实验室二期预留的模拟盘自动跟踪与持仓一键导入、把实时资讯从 30 只主流 ETF 扩展至 5,000+ 任意 A 股个股并自动事后验证 L1/L2 新闻的 T+1/T+3 真实涨跌幅，同时在低估精选页支持一键横向排雷对比前 8 只候选。
- 决策：
  1. **策略回测二期模拟盘自动跟踪 + 实盘持仓一键导入**：复用 `quant_strategy` 已预留字段（`paper_trading_enabled`、`paper_state_json`、`last_signal_date`），新增 `PaperTradingService` 与 `/portfolio-etfs`、`/strategies/{id}/paper-toggle`、`/strategies/{id}/paper-run` 三个端点；每个交易日 15:25（经法定节假日门禁）复用无凭据 Python 沙箱自动核算最新调仓信号与目标权重变动，触发调仓即经 `PushDispatcher` 推送；`/strategy-lab` 标的池支持「一键导入我的实盘持仓 ETF」。
  2. **任意 A 股个股实时资讯 + L1/L2 新闻 T+1/T+3 事后兑现回填**：`NewsRadarService` 注入本地 `WarehouseRepository` 开放 `GET /api/news-radar/search-stocks`（支持检索 5,000+ 本地 A 股并按 `stock_codes` + 名称严格聚焦）；新增 `NewsRadarTrackBackfillService` 与 `POST /api/news-radar/backfill-tracks`，每个交易日 15:30 零外呼利用本地同源前复权日线回填 L1/L2 新闻发布后的 T+1 / T+3 真实涨跌幅（区分盘中与盘后基准收盘价），在卡片、时间线与详情弹窗显式展示。
  3. **低估精选一键 DeepSeek 前 8 只横向排雷对比**：新增 `ScreenerAiCompareService` 与 `POST /api/stock-screener/ai-compare`，零外呼融合多期财报质量指标（3年 CAGR、OCF/净利、商誉/应收占比、估值分位）与本地 `market_news_item` 近 7 日多源新闻，在 `/stock-pick` 一键输出结构化横向对比矩阵 + DeepSeek 深度排雷报告（Demo/异常自动降级纯规则版，全量零违规词）。
- 取舍：模拟盘核算复用只读沙箱通道，不向 `quant_backtest_run` 写入每日噪音行；新闻事后验证严守本地同源前复权日线，不触发额外外部行情请求。
- 回退：通过 `strategy.paper-trading.scheduler-enabled=false` 与 `news.radar.track-backfill-enabled=false` 可独立关闭新增定时任务。

## ADR-030 投研与持仓系统第一波精准修复与性能优化（TWR 净值、盘中自刷、精标与推送防重、包瘦身、运维加固）

- 日期：2026-12-13
- 状态：已采纳
- 背景：系统十大升级上线后开展全栈代码巡检，识别出 7 处直接影响真实资金核算精度、运行成本与页面性能的隐性缺陷：简单总资产比值净值受银证转账干扰；持仓页盘中无自动刷新；AI 精标跳过条目反复重试扣额与突发推送重启失忆；任意 A 股定向深挖未写入 `stock_codes` 且事后回填未覆盖纯个股；`PortfolioPage` 全量引入 ECharts 致单包 493 KB 且饼图不随主题同步；15+ 定时任务共用 4 线程在 15:20–15:35 易排队；容器与后台缺运行态可观测指标。
- 决策：
  1. **份额法时间加权净值（TWR）**：`PortfolioAnalyticsService.buildNavCurve` 改为基于当日真实市场盈亏与有效风险本金（`totalAssets - dayPnl`）逐日复利累乘，彻底隔离银证转账与新增资金对收益率与回撤的污染。
  2. **交易时段 60s 自动静默刷新 + 前端包瘦身**：`PortfolioPage.tsx` 接入 A 股交易时段 + 可见性感知的 60s 自动刷新；将 `AllocationDonut` 替换为按需 `<EChart>` 同步深浅主题；在 `vite.config.ts` 配置 `vendor-react / vendor-echarts / vendor-antd / vendor-markdown` 稳定拆包。
  3. **精标三态防循环 + DB 持久化配额与推送防重**：`market_news_item.ai_refined` 扩展三态（`0=待标 / 1=成功 / 2=已跳过`）并按库内当日计数防重启清零；`NewsRadarBreakingAlertService` 接入 `PushLogService.claimScheduled` CAS 持久化防重并进入通知记录审计。
  4. **任意 A 股定向深挖与纯个股 T+N 回填**：`NewsRadarCrawlerClient.fetchTargetedEastMoney` 将目标 6 位代码注入 `stockCodeHints`；`NewsRadarTrackBackfillService` 在无主 ETF 时回退使用 `stock_codes` 首位查本地前复权个股日线。
  5. **调度扩容与运维可观测**：`PushDispatchConfig.taskScheduler` 扩至 8 线程；`docker-compose.yml` 补齐 `backend` / `frontend` 健康检查及 `ALLOWED_ORIGINS` / `PORTFOLIO_VISION_API_KEY` 透传；`WarehouseHealthService` 与 `Admin.tsx` 补齐资讯库、AI 精标配额与模拟盘运行态展示。
- 回退：所有修复均向后兼容既有表结构与接口，无新增 DDL。

## ADR-031 全链路体验跃迁（首页投研驾驶舱、每周五实盘周报、新闻兑现统计、全站 Ctrl+K 与模拟盘实盘偏差对照）

- 日期：2026-12-13
- 状态：已采纳
- 背景：用户每日最核心的投研信号分散在持仓、实时资讯、财经日历与策略模拟盘四个页面；已有每日快照与事后 T+N 数据但缺乏周度总结和胜率聚合统计；功能增至 16+ 页面后跨页查标的成本升高；模拟盘给出目标仓位后缺乏与真实持仓占比的直接偏差对照。
- 决策：
  1. **首页今日投研总控驾驶舱**：新增 `InvestmentCockpitStrip.tsx` 嵌入 `/` 顶部，并行非阻塞聚合实盘今日盈亏与健康分、命中持仓的重磅资讯、未来 7 天财经日历与策略模拟盘信号。
  2. **个人实盘每周五复盘周报**：新增 `PortfolioWeeklyReviewService`（`GET /api/portfolio/weekly-review`、`POST /api/portfolio/weekly-review/push` 及周五 16:00 经法定节假日门禁与 `PushLogService` CAS 防重的自动推送），汇总本周 TWR 收益 vs 沪深 300、盈亏贡献 Top3、本周同花顺 diff 流水与下周重磅日程，并在 `/portfolio` 复盘中心新增「周度复盘周报」Tab。
  3. **近 30 天重磅新闻 T+1 / T+3 历史兑现统计看板**：在 `NewsRadarTrackBackfillService` 新增 `computeTrackStats`（`GET /api/news-radar/track-stats`），在 `/news-radar` 展示利好/利空同向历史兑现占比、均值与高频标的均幅（零外呼、纯历史客观统计）。
  4. **全站 `Ctrl+K` / `⌘K` 快捷投研指令框**：新增 `CommandPalette.tsx` 挂载于 `App.tsx` 全局布局及顶栏按钮，支持键盘检索 5,000+ 本地股票/ETF 与全部工作台页面并一键直达「六维体检」或「实时资讯」。
  5. **策略模拟盘目标仓位 vs 实盘占比偏差对照**：在 `StrategyLabPage.tsx` 模拟盘卡片内自动比对策略目标权重与用户当前实盘 ETF 占比，直观标出「低配 / 超配 / 基本对齐」并可一键跳转实盘沙盘推演。
- 回退：全部为增量只读聚合与独立组件，周五周报推送受既有 `portfolio.monitor.enabled` 开关控制。

## ADR-032 事前预警财经日历闭环监督与已发生重大事件复盘（事件结果、股市利好/利空与逐只 ETF 拆解）

- 日期：2026-12-13
- 状态：已采纳
- 背景：实时资讯页（`/news-radar`）顶部「事前预警 · 未来 7 天重磅财经日历」此前仅作瞬时内存拉取并保留过去 2 小时内日程，既未严格做到「仅展示未来要发生的大事件」，也缺少对已到期重大事件的事后监督闭环——用户无法一键回看曾预警过的重大事件究竟出了什么结果、对股票整体是利好还是利空、以及具体对哪些 ETF 利好/利空。
- 决策：
  1. **财经日历监督归档表与启动幂等补建**：新增 `V23__macro_calendar_monitor.sql`（同步 `init.sql`）并扩展 `NewsRadarSchemaRepair` / `NewsRadarSchemaRepairRunner`，启动自动幂等补建 `macro_calendar_event`（45 天滚动留存），跟踪日程从 `UPCOMING`（事前预警）→ `PENDING_RESULT`（已过时待出结果）→ `SETTLED`（已获结果并研判）的完整生命周期。
  2. **事前预警严格“仅未来”**：升级 `MacroCalendarService.upcomingEvents`，严格过滤掉 `eventTime <= now` 或 `actual` 已公布的日程，仅展示未来尚未发生的重磅大事件；同步修正中国编码 `CH` 映射并扩充科技/军工/新能源/消费行业日程 ETF 覆盖，同时在响应中返回近 14 天已发生事件监督统计。
  3. **三层零幻觉事后监督与纯函数+AI 双层研判**：新增 `MacroCalendarRepository`、`MacroCalendarRuleEngine` 与 `MacroCalendarMonitorService`（每 15 分钟自动巡检 + `GET /api/news-radar/calendar/occurred` + `POST /api/news-radar/calendar/monitor`）。对已到期事件依次核验官方公布值（`actual`/`forecast`/`previous`）→ 本地三源 7×24 快讯库（`[T-6h, T+48h]` 强实体匹配）→ 华尔街见闻报道检索（严格限定 `[T-6h, T+72h]`，复用 `wscn-7x24` 冷却桶不重试）；纯函数规则引擎按宏观传导方向与跨资产规则输出客观结果、股市整体方向（利好股市 / 利空股市 / 多空交织 / 中性影响）及逐只拆分的 `bullishEtfs` / `bearishEtfs` 清单；若未捕获官方公布值或落地报道，诚实标注 `PENDING_RESULT`（持续监督中），严禁凭事前前瞻臆测；支持按日配额（30 项/日）由 DeepSeek 结合事实精标并经违规词拦截校验。
  4. **前端红框入口与已发生重大事件复盘弹窗**：在 `/news-radar` 事前预警头部右侧「收起日历」旁新增带实时计数的「已发生重大事件」按钮与「事后监督中」状态徽章；新增 `OccurredCalendarModal.tsx`（100% 复用 `index.css` 语义 Token），支持按时间窗口（近 7/14/30 天）、股市多空方向与「仅看命中我持仓」筛选，逐条直观呈现事件公布结果与预期差、对股市利好/利空结论、双栏分组的「▲ 利好 ETF / ▼ 利空 ETF」具体标的及传导理由（支持一键聚焦新闻与跳转 `/code-lookup` 体检）和关联佐证快讯。
- 取舍：为防止外部接口触发限流，事后核验优先零外呼匹配本地三源快讯库，仅对缺失结果的重要事件限额温和查询华尔街见闻文章接口（单轮最多 6 项、180ms 间隔、失败不重试）；Demo 账户可只读查看复盘但禁止手动触发核查与消耗 AI 配额。
- 回退：通过既有 `news.radar.scheduler-enabled=false` 可关闭定时监督任务，新表与新接口独立解耦，不影响既有资讯抓取与盘前财经日程前瞻。

## ADR-033 实时资讯高信噪比提纯：五源矩阵、硬噪音门禁、防误贴与分时段智能节流

- 日期：2026-12-13
- 状态：已采纳
- 背景：线上实测发现实时资讯库（`market_news_item`）中新浪综合频道（`tag_id=0`）引入大量非金融社会/气象/基建贯通/海外网络安全/纯学术杂讯；纯子串匹配导致「韩国乐天电商遭网络攻击」误贴 `主要消费ETF` 与 `中概互联ETF`、「国际电信联盟通信海缆决议」误贴 `5G通信ETF` 与 `卫星ETF` 并误报命中用户持仓；同时周末/法定节假日及夜间仍按 3 分钟频率抓外网存在无谓请求。
- 决策：
  1. **五源权威矩阵与源头瘦身**：`NewsRadarCrawlerClient` 剔除新浪杂讯最重的综合频道 `tag_id=0`（保留 A股 `10`、宏观 `9`、行业 `2`、国际 `102`），新增两大公开无签名官方快讯源——**证券时报·人民财讯 7×24**（`stcn-7x24`，自带 `isRed`/`isTop` 标红）与**东方财富 7×24 要闻**（`em-7x24`，独立资讯 CDN `np-weblist.eastmoney.com`，仅抓 `101` 焦点与 `103` A股股市，自带 `titleColor` 标红与 `stockList` 个股代码，与 `push2` 行情主链完全隔离）。财联社公开列表实测要求专有签名（`errno=10012`），遵循零反爬逆向原则未接入。
  2. **双层入库降噪门禁与存量清扫**：`NewsRadarRuleEngine` 新增 `isHardNoise`（气象预警、大桥贯通、海外企业网络攻击/会员信息泄露、纯学术猜想/手稿、奢侈品/文体花边等，含强金融政策豁免词防误杀）与 `shouldKeepOnIngest`（拦截非 L1/L2、非标红、无 ETF/个股映射的三无纯水 L3 快讯）；`NewsRadarService.purgeStoredNoise` 与 `NewsRadarRepository.deleteNoiseByIds` 温和清扫历史库中未精标且无 T+N 复盘数据的残留噪音。
  3. **防误贴与精准持仓命中**：拆分 `mapImpacts(title, content, ...)`，新增纯海外非中资事件隔离（未涉中国/中资锚点时仅允许映射黄金/原油/有色/半导体/美股等全球定价资产）、易误伤 ETF 场景排除（海缆不贴卫星、纯数学手稿不贴 AI、消费投诉不贴消费）、ASCII 英文词边界校验（杜绝 `AIRBUS`/`DETAIL`/`RAIL` 误命中 `AI`）、标题优先与正文频次门槛（L3 正文仅顺带提 1 次不贴标签）；`toView` 仅认 `relevanceScore >= 76`、直接个股代码或标题点名计入 `hitsUserHolding`，并顺手修复跨源去重合并时丢失 `stockCodes` 的问题。
  4. **默认「精简高价值」视图与分时段智能节流**：`GET /api/news-radar/feed` 新增 `highValueOnly`（默认 `true`）并在 `FeedStats` 透出 `filteredNoiseCount`，前端 `/news-radar` 默认开启「精简高价值」开关并可一键展开全部原始流；后端复用 `ChinaTradingCalendar` 动态节流——交易日活跃时段（`08:00–17:29`）3 分钟、早间/夜盘（`07:00–07:59`、`17:30–23:59`）8 分钟、凌晨（`00:00–06:59`）与周末/法定节假日全天自动降为 15 分钟。
- 回退：零 DDL 变更；`FeedStats`、`AiSummaryRequest`、`queryFeed` 与 `analyzeBatch` 均提供向后兼容重载；前端可随时取消勾选「精简高价值」查看全部原始流。

## ADR-034 投研全链路闭环跃升（AI 持仓上下文、重大事件直推、5 分钟条件预警、免打扰审计、重仓穿透、云端自选、补仓测算、巨潮公告雷达与样本外模拟净值）

- 日期：2026-12-13
- 状态：已采纳
- 背景：系统主干投研模块完备后，进一步排查出 4 处闭环断点（`/chat` 对话不知晓用户实盘持仓；已落地的高星宏观大事件未主动推给持仓用户且 AI 配额为内存计数；条件预警日仅巡检 2 次易漏盘中瞬时触价；突发直推缺夜间免打扰且条件预警/模拟盘推送未全量入 `push_log`）及 5 项高频实盘需求（ETF 底层重仓股穿透、自选观察池上云并打通资讯与到价提醒、持仓行补仓成本测算、巨潮官方一手公告防雷、模拟盘样本外净值账本与资讯自定义主题词雷达）。
- 决策：
  1. **V24 增量持久化基座与启动幂等补建**：新增 `V24__invest_closed_loop_upgrade.sql`（同步 `init.sql`）与 `InvestClosedLoopSchemaRepair` / `InvestClosedLoopSchemaRepairRunner`，幂等补建 `user_watchlist_item`、`market_cninfo_announcement`、`quant_paper_nav_daily`、`user_news_keyword_watch` 并在 `user_portfolio_account` 增补夜间免打扰 3 列（`quiet_hours_enabled`、`quiet_start_hour`、`quiet_end_hour`）。
  2. **AI 对话实盘上下文 + 夜间免打扰 + 全链路审计**：`ChatMarketFactsRetriever.retrieve(query, userId)` 零外呼注入正式登录用户的持仓明细、赛道成本占比、最新时段研判与近 48h 命中资讯（Demo 隔离），`Chat.tsx` 来源卡片直跳 `/portfolio` 与 `/news-radar`；`PortfolioRules.isWithinQuietHours` 保护 `NewsRadarBreakingAlertService` 与 `MacroCalendarMonitorService` 夜间不扰眠；`PortfolioAnalyticsService` 与 `PaperTradingService` 统一接入 `PushLogService` CAS 防重审计。
  3. **宏观事件落地直推 + 盘中 5 分钟高频条件预警**：`MacroCalendarMonitorService` 改用 `MacroCalendarRepository.countAiAnalyzedOnDate` 持久化配额，并对新落地的高星（≥3 星）且命中持仓的事件直推结果速报；`PortfolioMonitorScheduler.runFrequentConditionAlertCheck` 在交易日竞价时段每 5 分钟轻量巡检条件预警，并扩展 `PortfolioAnalyticsService.evaluateAlertRows` 对未持仓云端自选标的补拉腾讯实时现价/溢价。
  4. **实盘利器与防雷护城河**：新增 `PortfolioLookthroughService`（`GET /api/portfolio/lookthrough`，零外呼穿透多只 ETF 前十大成分股识别重叠暴露）、`WatchlistService`（`/api/portfolio/watchlist` 上云同步 + 一键建到价提醒 + 联动 `/news-radar`「含云端自选」）、`AddPositionCalcModal.tsx`（持仓行一键补仓/摊低成本与回本测算）、`CninfoAnnouncementClient` / `CninfoAnnouncementService`（`GET /api/portfolio/announcements` + 工作日 18:10 低频定向拉取关注个股一手防雷公告，独立冷却桶 `cninfo-ann`）、`PaperNavRepository`（`GET /api/strategy-backtest/strategies/{id}/paper-nav` 样本外每日跟踪净值曲线）与 `NewsKeywordWatchRepository`（`/api/news-radar/keywords` 自定义主题监控词）。
- 回退：全部新表与新接口采用独立增量设计与兼容构造器重载，不影响既有交易、回测与简报主链路；定时任务均受既有 `portfolio.monitor.enabled` / `news.radar.scheduler-enabled` / `strategy.paper-trading.scheduler-enabled` 总开关控制。

## ADR-035 全站耗时任务后台化与跨页无感保活中心（切页不中断、实时状态回显与完成直达）

- 日期：2026-12-13
- 状态：已采纳
- 背景：React Router 页面切换会卸载旧页面组件。此前「低估精选」筛选/AI 横向排雷、持仓三时段研判/AI 诊断/周报/补齐历史/巨潮公告、实时资讯爬取/AI 总结/精标/回填、策略沙箱回测/AI 生成/模拟盘核算、市场观察刷新/归档、代码查询深度加载/AI 简报、AI 对话以及内容增长/店铺分析 AI 生成均以组件局部 `useState` 管理请求状态，导致用户点击后切去其他页面再切回来时无法分辨任务是否仍在运行或已完成，且未落库的 AI 结果与聊天/策略草稿在组件卸载时丢失。
- 决策：
  1. **用户隔离的全局后台任务中心（`backgroundTasks.ts`）**：基于模块级单例与 `useSyncExternalStore` 托管在途 Promise、实时耗时、结果摘要、完整返回载荷与用户作用域页面状态缓存（`pageStateCaches`）；同 `key` 任务运行期间默认复用在途 Promise 防止重复点击触发行情源限流；监听登录态与 `SESSION_CLEARED_EVENT` 变更，切换账号或登出时立即清空所有缓存避免跨账号串数据。
  2. **全站三处统一可视反馈（`BackgroundTaskDock.tsx` / `TaskStatusBanner.tsx` / `App.tsx`）**：
     - 顶栏全局后台任务胶囊 + 下拉面板：随时显示运行中任务数/实时计时或未读完成数，一键跳回目标页面查看进度或结果；
     - 侧边栏导航项状态角标：为存在运行中或未读完成任务的页面显示「运行中 / 已完成 / 异常」视觉标记（折叠态自动收敛为圆点）；
     - 跨页完成右下角浮层通知 + 页面内统一进度横幅：在别的页面停留时任务跑完弹出「立即查看 →」，切回原页面后自动呈现实时进度或已就绪结果。
  3. **覆盖全站 8 大业务页 20+ 耗时操作**：改造 `StockPick.tsx`、`useCodeLookup.ts` / `CodeLookupPage.tsx`（含 `syncPending` 后台轮询保活）、`MarketWatch.tsx`、`Chat.tsx`（含会话消息跨页保留）、`PortfolioPage.tsx` / `PortfolioBriefingSection.tsx` / `PortfolioAnalyticsSection.tsx`、`NewsRadarPage.tsx`、`StrategyLabPage.tsx`（含编辑器草稿与回测结果跨页保留）、`ContentGrowth.tsx` 与 `ShopAnalytics.tsx`；样式 100% 复用 `index.css` 语义 Token，深浅主题自适应且 0 硬编码色值。
- 回退：纯前端无侵入架构，零后端接口与数据库变更；移除页面中对 `runBackgroundTask` 的包装即可恢复单页局部请求状态。

## ADR-036 · ETF 优先的筛选与组合研究（2026-12-13）

- 当前产品范围聚焦 ETF。/stock-pick 默认及重置只发送 index_only，HTTP 空请求也默认按指数筛选。保留原筛选模式的显式 API、旧历史回看和 ETF 成分数据。没有修改选股阈值。
- /api/stock-screener/etfs 和 /history 只读本地数据，延用管理员和 Demo 的可见范围。管理员可通过 POST /{code}/refresh 核对同组产品。每次至多读取 4 份档案，按 12 小时缓存跳过。产品名称只用于发现候选，加入同组需要已匹配的指数代码或一致的跟踪标的。增强、联接、反向和杠杆产品不按名称并入。
- 新增 V25__etf_observation.sql，已有实例启动时检查并补建 etf_observation 和 etf_product_profile。只读数据库账号需预先应用脚本。使用 etf.observations.enabled 控制自动采集，默认开启。etf.observations.cron 默认为上海时间交易日 15:35。沿用行情源冷却，按报价日期与收盘时间检查，保留有正参考净值的观测。没有历史时不会用当前值回填。
- 份额在基金档案提供明确日期与单位时按披露日独立记入。日度净申赎估算由用户在浏览器粘贴 CSV 计算，格式为代码、日期、总份额、单位净值。只使用与本地日线连续匹配的观测，不上传或留存原文件。
- 轮动简报按最近完整收盘日展示，未同步最新日线的产品不参与排名。定投最多 8 只，以同日可用的前复权收盘价格对齐，采用比例费用和可分割份额。季度再平衡在季度首月的首个共同收盘日执行，偏离触发后在下个共同收盘日执行。沙箱稳健性检查复用单次回测接口，各场景单独记录历史。
- 实盘分析页只读。收盘记录需要交易日、有效收盘报价和全部持仓成功定价。调仓缺少真实逐笔数据时从该日重设基线，断档后只呈现最近连续区间。行情来源时间替代页面获取时间，基准按 510300 读取，缺失不计算超额。穿透区分有数据的市值和已识别成分权重。
- 回退时可关闭归档并恢复旧前后端。V25 为独立增量表，不必删除。历史快照未批量改写。

## ADR-037 每日市场成交量、真实资金流（ETF 份额净申赎 / 两融 / 港股通南向）与行业拥挤度账本

- 日期：2026-12-15
- 状态：已采纳
- 背景：此前系统仅有单只个股按需查询的东财主力资金流（`md_moneyflow_daily`）与需要手动粘贴 CSV 估算的 ETF 份额净申赎，缺少市场级、交易所官方 ETF 级、行业拥挤度级与真实杠杆/跨境资金的日度持久化账本；同时传统大单“主力净流入”受算法拆单干扰明显，需要把“真增量资金流”与“大单辅助口径”分列沉淀。
- 决策：
  1. **三张增量日度账本表 + 启动自愈**：新增 `V26__market_flow_ledger.sql`（同步 `init.sql`）与 `MarketFlowSchemaRepair` / `MarketFlowSchemaRepairRunner`，幂等补建 `market_flow_daily`（沪深两市/北证50 成交额与成交量、涨跌宽度、两融余额与融资净流入、港股通南向净流入、东财大单主力辅助口径，按源独立 `COALESCE` 合并且缺失严格留 `NULL`）、`etf_share_flow_daily`（上交所/深交所官方每日披露 ETF 份额与估算净申赎）及 `market_sector_flow_daily`（零外呼本地聚合的 A 股细分行业与核心 ETF 赛道成交占比）。
  2. **先探针再接入的免费官方/数据中心源**：新增 `automation/scripts/verify_market_flow_sources.py` 自校验探针；后端新增 `com.ai.daily.marketflow` 包（`MarketFlowClient`、`MarketFlowRepository`、`MarketFlowRules`、`MarketFlowService`、`MarketFlowScheduler`、`MarketFlowController`），在 `MarketProviders` 增设 `sse-official` / `szse-official` 独立限流与冷却桶：
     - 搜狐指数日线（`zs_000001,zs_399001,zs_899050`）单次拉取近 1 年两市与北证50 成交量/成交额；
     - 上交所官方 `COMMON_SSE_ZQPZ_ETFZL_XXPL_ETFGM_SEARCH_L`（单次全量且支持按 `STAT_DATE` 回溯近 10 日）与深交所官方 `CATALOGID=1945`（JSON 元数据提取精确披露日 + 纯 JDK 安全 XLSX 解析全量精确到份的规模），自动同步核心 ETF 份额至 `etf_observation.fund_units`，并对大规模 ETF 拆分/合并造成的份额跳变做保护过滤；
     - 东财数据中心 `RPTA_RZRQ_LSHJ`（两融，元）与 `RPT_MUTUAL_DEAL_HISTORY`（港股通南向 `002/004`，明确按港元存储与展示，非 `clist`）；
     - 行业/赛道成交拥挤度 100% 零外呼从本地 `screener_universe_stock` 与 `md_price_daily` 聚合。
  3. **读写分离、交易日双时点自动归档与前端独立工作台**：`/api/market-flow/dashboard`、`/etf/{code}/history`、`/sector/trend` 100% 零外呼（管理员与公开 Demo 只读），`POST /api/market-flow/sync` 仅限管理员并接入全局后台任务中心；交易日 `09:05`（T-1 终值份额与两融）、`15:40`（当日成交量、宽度、南向与行业拥挤度）、`19:30` 自动归档；前端新增 `/market-flow`（「成交与资金」）四页签研究看板及 CSV 总账导出（0 硬编码色值、0 合规禁止词）。
- 取舍：ETF 每日份额追踪范围聚焦核心指数池 + 持仓/自选 + 沪深规模前 80 大主力 ETF，兼顾市场资金代表性与 MySQL 存储轻量；港股通南向资金保持原币种港元单独标注，不与人民币金额混加。
- 回退：设置 `market-flow.scheduler.enabled=false` 即可关闭自动调度；V26 为完全独立增量表，不影响任何既有行情、筛选与持仓链路。


## ADR-038 交易日盘前 ETF 作战简报、五源降噪打通、集合竞价防追高哨兵与 T+N 事后验证账本

- 日期：2026-12-22
- 状态：已采纳
- 背景：用户专注 ETF 投资，核心诉求是每个交易日开盘前一眼看清「上一交易日收盘至今最重要的消息面」以及「今天哪些 ETF 利好、能不能进场、适合短线还是长线」。此前系统虽已建成五源资讯库（ADR-033）、持仓三时段研判（ADR-025）与真实资金流账本（ADR-037），但存在四大断层：（1）`/market-watch` 仍走单一新浪瞬时流 + 暴力子串匹配，导致海外新闻/社会噪音误贴到 A 股券商与消费 ETF；（2）盘前隔夜窗口写死 `minusDays(1)`，周一与节后首日漏掉整个周末/假期消息，且丢弃了 `market_news_item` 已精标的逐 ETF 方向映射；（3）盘前研判硬绑定云端持仓且开盘前错拿昨日涨跌否决隔夜新利好；（4）缺乏 09:26 集合竞价防追高核验与盘前建议事后胜率账本。
- 决策：
  1. **打通五源降噪持久化库与盘前语义保护**：`MarketPulseService` 优先读取 `NewsRadarRepository` 的持久化五源降噪/AI 精标资讯与逐标的 `ImpactTarget`，仅库不足时回退新浪瞬时流；`MarketPulseRuleEngine` 复用 `NewsRadarRuleEngine` 的硬噪音拦截、海外本土主体隔离与词边界匹配，移除非宽基 ETF 的大盘泛收评倒灌，并在 `PRE_OPEN` 时段停止用昨日收盘跌幅/上影线否决隔夜新利好；`PortfolioBriefingService` 同步修复盘前隔夜窗为 `ChinaTradingCalendar.previousTradingDay(targetDate) 15:00` 并保留 `impacts` 映射。
  2. **独立「纯 ETF 盘前作战决策引擎」与 V27 归档表**：新增 `V27__pre_market_etf_briefing.sql`（同步 `init.sql`）与启动自愈 `PreMarketSchemaRepair` / `PreMarketSchemaRepairRunner` 幂等补建 `pre_market_etf_briefing` 与 `pre_market_etf_pick_track`；新增 `com.ai.daily.premarket` 包（`PreMarketEtfDTO`、`PreMarketEtfEngine`、`PreMarketEtfRepository`、`PreMarketEtfService`、`PreMarketEtfScheduler`、`PreMarketEtfController`），零持仓门槛覆盖全市场 30 只主流 ETF 赛道，融合隔夜五源精标资讯、隔夜外盘、昨日真实资金流（`/market-flow` 零外呼读库）、今日高星财经日历、指数 PE/1 年价位分位、实时 IOPV 溢价灯与 3 年 CAGR，清晰分档为「长短共振」「短线波段催化（1–2 周）」「长线低估配置（6–24 月）」「今日避坑防守」与「中性观察」。
  3. **落地反夕阳长线护栏、09:26 集合竞价哨兵与 15:35 事后验证账本**：明确区分长线底仓白名单与纯周期/高波动波段赛道（地产、煤炭、能化、有色、养殖、券商、传媒游戏等仅入短线催化，不误导为长线底仓；3 年年化深跌且空头趋势同样熔断长线推荐）；交易日 `08:32` 预同步昨日官方资金流、`08:35` 补精标隔夜 L1 重磅、`08:40` 自动生成并按企微 4096 字节防截断紧凑版推送、`09:26` 单次腾讯批量核验今早看好 ETF 集合竞价高开/溢价（仅透支预警）、`15:35` 零外呼结算 T+0/T+3/T+5 胜率账本。
  4. **统一盘前入口与体验精修**：在 `/market-watch` 顶部新增 `PreMarketBriefingPanel`（100% 复用语义 Token、0 硬编码色值），首页 `InvestmentCockpitStrip` 增加盘前作战简报直达条；修复 `/market-watch` 卡片中部留白（`align-items: start`）、将截断新闻标题 `#标签` 升级为结构化因子标签，并打通云端实盘持仓与云端自选联动。
- 回退：设置 `pre-market.scheduler.enabled=false` 即可关闭盘前自动调度；V27 为独立增量表，零破坏既有持仓与行情接口。

## ADR-042 产业商业化催化全链路捕捉、独立机器人赛道与盘前多日共振/逆势吸筹（不改推送）

- 日期：2026-12-24
- 状态：已采纳
- 背景：复盘 2026-12-24 机器人板块爆发前的 4 条已公开催化（12/18 工信部等九部门国家标准体系指南、12/22 美国 Figure The Loop 400 台真机实训、12/23 晚宇树科技 G1-D 进入汽车零部件工厂、12/23 `562500` 跌 2.99% 却获 1.4 亿官方净申购），发现系统在 6 处环节对“产业商业化催化型行情”存在系统性盲区：（1）信源偏传统金融快讯、缺前沿科技/美港股频道与未上市科技龙头一手 RSS；（2）`TARGET_CATALOG` 缺失独立机器人 ETF（`562500` 被塞入 `515070` 人工智能且缺机器人/宇树/Figure 词）；（3）分级与极性词库偏宏观货币/公告金额，把部委产业标准指南降为 L2（48h 过期）、把机器人进厂/实训降为 L3 中性 28 分，导致进不了置顶、进不了 AI 精标、在盘前被截断；（4）盘前仅看 18h 隔夜单窗，缺少 7 日赛道多日共振记忆；（5）已抓取的交易所官方 ETF 份额逆势净申购未接入 `562500` 与盘前催化判定，且 `09:05` 终值补采晚于 `08:40` 盘前生成；（6）自定义主题监控词仅做前端展示计数，未打通入库豁免与 AI 精标提权。用户明确要求**全面修复但不要新增/改动推送行为**。
- 决策：
  1. **补齐独立机器人赛道与产业商业化分级/极性规则**：在 `NewsRadarRuleEngine.TARGET_CATALOG`、`PreMarketEtfEngine.LONG_TERM_ELIGIBLE_CODES`、`MarketPulseRuleEngine.DEFAULT_ETFS`（追加末尾保持历史下标不变）、`PortfolioBriefingEngine` 与 `ChatMarketFactsRetriever` 独立新增 `562500 机器人ETF`（别名 `159530 / 159770 / 562360 / H30590`，排除扫地/客服机器人消费杂讯）；国家部委联合发布的标准体系/建设指南/产业规划升级为 `L1 产业政策`（168h / 7 天有效）；新增 `INDUSTRY_MILESTONE_WORDS`（进厂部署/量产交付/集中训练/Robotaxi/装车/首飞/流片等）叠加硬科技锚点评为 `L2 产业商业化`（额外 +10 重要度分，轻松跨过 52 置顶线与 62 AI 精标线）并补齐产业偏暖动词；海外硬科技标杆龙头（Figure/OpenAI/英伟达/SpaceX/ASML 等）允许跨市场映射到对应 A 股核心科技赛道，同时保留纯海外本土零售/外国央行严格隔离。
  2. **先探针再接入：六源多频道扩充 + 科技产业一手 RSS（均走独立冷却桶）**：新增只读探针 `automation/scripts/verify_news_radar_sources.py` 实测国内直连（`trust_env=False`）后，确认财联社公开 API 需签名故不绕过；扩充华尔街见闻至 5 频道（新增 `us-stock-channel`、`hk-stock-channel`、`tech-channel`）、东财 7×24 补齐 `102` 全球要闻、新浪 7×24 补齐 `3` 公司/`4` 数据并适度提升单页容量；新增第 6 源「科技产业 RSS」（`tech-rss` 独立冷却桶，接入量子位 + IT之家硬科技白名单并严格屏蔽国补价/手机壳等消费数码促销杂讯）；同步更新 `MarketProviders`（显式映射 `em-7x24` / `stcn-7x24` / `tech-rss`）与 `automation/scripts/daily_report.py` 机器人/具身智能词库。
  3. **自定义监控词全链路入库豁免与 AI 精标提权（零推送）**：`NewsKeywordWatchRepository.listAllDistinctKeywords()` 接入 `NewsRadarService.crawlNow()`，命中用户监控词的新闻豁免 `shouldKeepOnIngest` 丢弃、自动打标 `监控词:<kw>`、重要度 +14（最低 64）并在 `NewsRadarRepository.findUnrefinedHighPriority()` 优先进入 DeepSeek 精标配额（仍严守每日 40 条硬上限，绝不触发推送）。
  4. **盘前「7 日赛道多日催化共振」+「昨日 ETF 逆势资金吸筹」与 09:05 静默回补（零 DDL、零推送）**：`PreMarketEtfDTO.OvernightSnapshot` 向后兼容新增 `sectorResonances` 与 `contrarianFlows`（历史 JSON 缺省自动回落空集合）；`PreMarketEtfService` 零外呼补读近 7 日 L1/L2/监控词资讯，`PreMarketEtfEngine` 聚合跨日政策+产业商业化+资金净申购共振与昨日跌幅 ≤-1.0% 却净申购 ≥+0.8 亿的逆势吸筹异动，参与单只 ETF 催化评估并喂入 DeepSeek/规则版盘前策略；`MarketFlowScheduler` 在 `09:05` 官方 ETF 份额终值同步后调用 `PreMarketEtfService.refreshTodayFlowSilentlyIfArchived()` 静默更新资金流快照（保留既有 AI 策略且绝不推送）；前端 `PreMarketBriefingPanel` 与 `NewsRadarPage` 同步展示。
- 回退：全部为向后兼容增量升级，零 DDL 迁移、零推送规则改动；新科技产业 RSS 源使用独立 `tech-rss` 冷却桶，单源不可达时自动降级不影响其余 5 源与行情主链。

## ADR-043 K 线中长期区间高低点联动与全市场个股 / 国证 / 日经 PE 估值补全

- 日期：2026-12-25
- 状态：已采纳
- 背景：用户看盘复核发现两类核心体验缺口：（1）底栏固定按近 1 年（252 交易日）独立找高低点虽适合看中长期位置，但此前所有情况一律写为「距低反弹」，在先底后顶的标的上（如 `588710` 近 1 年低点 `0.480` 早于高点 `1.517`）会产生语义歧义，且顶栏切换 `2年 / 3年 / 5年 / 全部` 时底栏区间与回撤/涨幅未同步联动；（2）`KlinePeValuationResolver.resolveStock()` 仅读本地 `md_valuation_daily` 而从未按需调用已有的 `StockValuationClient`（`datacenter-web.eastmoney.com` `RPT_VALUEANALYSIS_DET`），导致绝大多数 A 股个股缺少 PE(TTM) 与 1/3/5/10 年分位；同时 134 只旗舰 ETF 目录中 8 只国证/创业板系 ETF（如 `159530` 国证机器人、`159995` 国证芯片、`159949` 创业板50）与日经 225 ETF（`513000`/`513520`）均处于 `noPeIndex` 空白状态。
- 决策：
  1. **保留中长期固定周期独立高低点 + 顶栏 1/2/3/5 年/全部联动 + 智能语义文案**：
     - 后端 `GlobalBenchmarkKlineRules.diagnose()` 保持近 1 年（252 交易日）独立极值作为权威中长期基准，在 `PositionTrendDiagnosis` 向后兼容新增 `reboundBasePrice`、`reboundBaseDate` 与 `reboundFromPostHigh`（标记低点是否晚于高点：先顶后底 = `true` / 先底后顶 = `false`），同时修复 `liveGapSkipped` 分支中 `ma5/20/60` 与 `change5d/20d/60d` 参数错位缺陷；
     - 前端新增纯函数 `computeHorizonRangeStats`（带单测 `kline-measure.test.mjs`），在 `MarketKlineTerminal.tsx` 中将底栏第 4、5 栏与顶栏中长期窗口（`1年 / 2年 / 3年 / 5年 / 全部`）同步联动；切换 `120根` 短窗时刻意锁定为 `近 1 年`（屏蔽近期小波动噪声）；并根据高低点先后顺序智能切换文案——先顶后底显示 `距高回撤 / 距低反弹`，先底后顶显示 `距高回撤 / 高于低点`，悬停标明精确极值日期与价位。
  2. **先探针再接入：补全个股、国证官网与日经官网三大免费同源 PE 链路（严禁跨源拼接）**：新增只读探针 `automation/scripts/verify_pe_sources.py` 实测确认三路免签源后落地：
     - **A 股个股按需估值回补 + 持久化落库**：`KlinePeValuationResolver.resolveStock()` 注入 `StockValuationClient`，本地数仓冷缺（`< 2` 点）或滞后 `> 7` 天时单次按需拉取全量/近 30 日 `PE_TTM` 并落入 `md_valuation_daily`（后续 0ms 本地直读），内置单票冷却与东财共享限流冷却（触发限流即降级腾讯实时 PE，绝不重试），并精准识别最新财报亏损个股，避免用过期盈利 PE 误导当前状态；
     - **国证指数官网官方滚动 PE（独立 `cnindex` 冷却桶）**：新增 `CnindexValuationClient` 缓存拉取 `www.cnindex.com.cn/index/indexList`（1,483 只国证/深证/创业板指数的 `peDynamic` / `pb`）与 `queryDay`（UTC 转上海交易日），按日幂等落库 `md_valuation_daily`（`source = "cnindex-official"`），立即为 `159530`、`159995`、`159949`、`159732`、`159206`、`159755`、`159859`、`159201` 及数百只池外国证/深证 ETF 提供官方当前滚动 PE 与 PB，并随日积累自动解锁多周期分位；
     - **日经 225 官方 10 年日频 PER（独立 `nikkei` 冷却桶）**：新增 `NikkeiValuationClient` 解析 `indexes.nikkei.co.jp` 官方月度 PER 表（固定单一口径 `Index Weight Basis`），首次打开即时同步当月 PE 并触发单飞后台温和补齐近 10 年历史落库 `md_valuation_daily`（`INDEX:N225` / `nikkei-official`），全面覆盖 `513000`、`513520` 与全球指标 `znb_NKY`；
     - **旗舰 ETF 目录扩至 138 只**：补录 `588710`（科创半导体设备）、`563530`（卫星）、`512810`（军工华宝）、`513000`（日经225易方达），并在 `MarketQuotesService` 与 `PortfolioService` 的预热/补齐入口同步纳入 `PE_CNINDEX` 与 `PE_NIKKEI`；其余 7 只客观无免费公开历史 PE 接口的恒生细分/纳指科技/标普红利子指数保持诚实降级，不编造不混拼。
- 回退：零 DDL 变更、零推送改动；新增客户端均走 `@Nullable` 注入与独立 `MarketProviders` 冷却桶，单源故障自动降级不影响 K 线主链。

## ADR-044 股票与 ETF 投研全链路 12 项系统性治理与实盘闭环升级（P0–P2）

- 日期：2026-12-28
- 状态：已采纳
- 背景：对股票与 ETF 投研全链路（行情 K 线、资金流、市场观察、盘前/盘中作战简报、实时资讯、选股与代码查询 V2、实盘持仓与复盘、量化回测沙箱与模拟盘、Python 数仓及定时调度底座）完成只读深度审计后，识别出 12 类高价值问题：包括代码查询 V2 数学公式与前后端字段错位、资金流与市场观察历史污染与 Demo 隔离漏洞、Python 回测沙箱 `numpy` 逃逸面与模拟盘断链、东财自动重试与限流桶错配引发雪崩、AI 报错落库与无止境重试、盘后 15:00–16:00 定时任务撞车与内存缓存无界膨胀，以及缺少成长主线聚焦、K 线击球价一键闭环与实盘交易纪律/真实已实现盈亏账本。
- 决策：
  1. **P0 止损与底座加固（P0-1 ~ P0-5）**：
     - 修正代码查询 V2（升级 `code-lookup-v2-p8`）：`BuyZoneCalculator` 上沿系数 `1.05`、个股估值日期排序与 ATR14 兜底；`DecisionEngine` 修复 `"scale"` 键与 `2.4–3.0` 年 `INSUFFICIENT` 长线口径；`ScenarioGenerator` 豁免海外 ETF 现金流误报；修复 `PriceBar` `turnoverRate/pctChange` 错位及前端 `ComparePanel` 维度映射；
     - 止损数据污染与 Demo 越权：`MarketFlowRepository/Service` 14 天前驱锚点与 `COALESCE` 宽度回补；`PreMarketEtfService` 历史日期只读保护与 `09:20` 后现价口径修正；`MarketPulse` 收盘结算与实时分位隔离、Demo 只读隔离、`ai:/rule:` 缓存键拆分与早盘量比 `<10min` 护栏；
     - 加固 Python 回测沙箱与模拟盘：`sandbox_ast.py` 禁用 `operator` 与危险 `numpy` 属性、`engine.py` 只读安全代理与 `SAME_CLOSE` 修正、`sandbox_runner.py` 内存/进程限额、`PythonSandboxExecutor` 并发信号量与单线程 BLAS；`BacktestDataService` 补齐第三数仓源与尾盘刷新，`PaperTradingService` 统一 `engine.py` 真实信号、连续净值链接、修正百分比缩放并迁至 `15:48`；
     - 治理限流雪崩与控制面：`MarketHttpClientConfig` 禁用东财自动重试，细化 `cls-breadth`/`eastmoney-fund`/`eastmoney-datacenter`/`eastmoney-kline` 冷却桶；统一补齐交易日节假日门禁、推送失败封闭策略（`FAIL_CLOSED`）与普通正式用户推送设置读写权限；修复夜间免打扰 `0` 点判断与 Python 脚本禁用代理；
     - 清理合规与入库死循环：`AiClientService.isErrorReply` 阻断报错文本落库与配额空转、`MacroCalendarRepository` 增加尝试态防死循环；替换 `/market-quotes` 违规字眼并补齐免责声明；补全 `init.sql` 核心表与 `backend/sql/README.md`。
  2. **P1 体验跃迁与架构提速（P1-1 ~ P1-4）**：
     - 贯通跨模块上下文（AI 对话持仓注入、盘前/盘中长线白名单与个股/ETF 官方 PE 冷却对齐）；
     - 加固持仓净值连续性（调仓日结转股数连续口径、14:59+ 尾盘快照、单票停牌容错、30 天跨长假周报基准）、同花顺解析千分位/整手干扰/XLSX 多 Sheet 与注音过滤、支持北交所 `4xxxxx` 与手动校准免记流水、巨潮公告 HTTP/定时分离且保留异常波动与高风险担保；
     - 收紧内存缓存上限（`ScreenerCache` 400 / `MarketQuotesService` 100，全部 `ConcurrentHashMap` 有界化）、消除慢 SQL `DATE()` 索引失效、前端 K 线/资金流双轴零点对齐与请求序号防竞态、rAF 节流及全站修改 CSS 零硬编码色值；
     - 重排盘后 DAG 错峰时间表（`15:05 → 15:55` 无撞车），精简 `/portfolio` 三页签布局与 `/news-radar` 高级筛选抽屉，补齐持仓穿透本地兜底。
  3. **P2 决策护城河闭环（P2-1 ~ P2-3）**：
     - 补强成长主线聚焦与反夕阳细分：`EtfScreeningRules` 新增 `TURNAROUND_WATCH`（底部拐点观察）、行情/资金流新增 13 大成长主线筛选、`ScreenerAiCompareService` 扩展 ETF 横向排雷对比；
     - 打通 K 线终端「心理击球位」虚线、静态 EPS 历史 PE 估值带开关（自动屏蔽亏损与高 PE 失真）及锚点一键设为击球价并建跌破提醒；
     - 新增 V33 持久化表（`user_portfolio_holding_plan` 与 `user_portfolio_cashflow_ledger`，同步 `init.sql` 与 `PortfolioDisciplineSchemaRepair`），上线单标的买入逻辑/冷静期/补仓台阶预警及银证出入金、分红、已实现盈亏真实总收益账本并自动融入周度复盘。
- 取舍：V33 采用独立 `PortfolioDisciplineSchemaRepair` 与既有 7 张持仓表隔离，保持历史契约测试零破坏；K 线 PE 估值带明确标注静态 EPS 口径并对亏损或 PE>300 标的隐藏，不误导成长股估值判断。
- 回退：所有新表与新接口均向后兼容增量落地，不影响既有行情、筛选与持仓核心链路。
