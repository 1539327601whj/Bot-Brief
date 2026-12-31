package com.ai.daily.usovernight;

import com.ai.daily.config.UsOvernightSchemaRepair;
import com.ai.daily.premarket.PreMarketEtfDTO;
import com.ai.daily.premarket.PreMarketEtfEngine;
import com.ai.daily.service.push.PushReportFormat;
import com.ai.daily.usovernight.UsOvernightDTO.EtfTimelineCheck;
import com.ai.daily.usovernight.UsOvernightDTO.HolidayWindowSummary;
import com.ai.daily.usovernight.UsOvernightDTO.NewsEvidenceItem;
import com.ai.daily.usovernight.UsOvernightDTO.PreMarketUsOvernightExcerpt;
import com.ai.daily.usovernight.UsOvernightDTO.ThemeObservationCard;
import com.ai.daily.usovernight.UsOvernightDTO.UsOvernightBriefingView;
import com.ai.daily.usovernight.UsOvernightDTO.VerificationLedgerView;
import com.ai.daily.usovernight.UsOvernightDTO.VerificationOutcomeRow;
import com.ai.daily.usovernight.UsOvernightDTO.VolatilityShadowResult;
import com.ai.daily.usovernight.UsOvernightEngine.ComputedBriefing;
import com.ai.daily.usovernight.UsOvernightEngine.EngineInput;
import com.ai.daily.usovernight.UsOvernightMarketClient.MinutePoint;
import com.ai.daily.usovernight.UsOvernightMarketClient.RawOvernightNews;
import com.ai.daily.usovernight.UsOvernightMarketClient.RawUsQuote;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 「美股隔夜复盘与 A 股开盘观察」全场景验收测试（ADR-043）。
 *
 * <p>覆盖：SOXX 1:3 未复权拆股隔离守卫、60 日标准 Z 分数、周五接周一/中美单边休市/长假连乘反转/夏冬令时与提前收盘、
 * 12-30/12-31 软件延续与半导体低开反转及机会失效四栏核验、同业分化、出口管制双向分流、纯涨跌噪音、
 * 未来新闻防污染、AI 幻觉编号与禁词拦截、同一 ETF 去重统计、以及企微 4096 字节防截断。
 */
class UsOvernightEngineTest {

    @Test
    void quarantinesSoxxUnadjustedSplitWithoutPollutingTonightQuoteAndComputesCleanStd() {
        LocalDate obsDate = LocalDate.of(2026, 12, 30);
        TreeMap<LocalDate, BigDecimal> spxCloses = new TreeMap<>();
        TreeMap<LocalDate, BigDecimal> soxxRaw = new TreeMap<>();
        TreeMap<LocalDate, BigDecimal> soxxAdjusted = new TreeMap<>();

        // 构造 61 个共同交易日（不含 obsDate），在第 25 个交易日（2026-11-05）嵌入真实 SOXX 1 拆 3 原始跳变（450.41 -> 131.90）
        LocalDate d = LocalDate.of(2026, 9, 25);
        int count = 0;
        double spxPx = 7000.0;
        double soxxPx = 420.0;
        LocalDate splitDate = LocalDate.of(2026, 11, 5);

        while (count < 61) {
            if (UsTradingCalendar.isUsTradingDay(d)) {
                double spxR = (count % 2 == 0 ? 0.004 : -0.003);
                double etfR = (count % 3 == 0 ? 0.018 : -0.012);
                spxPx = spxPx * (1.0 + spxR);
                soxxPx = soxxPx * (1.0 + etfR);

                spxCloses.put(d, BigDecimal.valueOf(spxPx));
                if (d.equals(LocalDate.of(2026, 11, 4))) {
                    soxxRaw.put(d, new BigDecimal("450.41"));
                    soxxAdjusted.put(d, new BigDecimal("150.14"));
                } else if (d.equals(splitDate)) {
                    // 原始未复权收盘 131.90（相对 450.41 跌 -70.72%）；复权口径相对 150.14 跌 -12.15%
                    soxxRaw.put(d, new BigDecimal("131.90"));
                    soxxAdjusted.put(d, new BigDecimal("131.90"));
                    soxxPx = 131.90;
                } else if (d.isBefore(splitDate)) {
                    soxxRaw.put(d, BigDecimal.valueOf(soxxPx));
                    soxxAdjusted.put(d, BigDecimal.valueOf(soxxPx / 3.0));
                } else {
                    soxxRaw.put(d, BigDecimal.valueOf(soxxPx));
                    soxxAdjusted.put(d, BigDecimal.valueOf(soxxPx));
                }
                count++;
            }
            d = d.plusDays(1);
        }

        // 1. 未复权原始序列必须触发公司行动硬熔断，绝不输出被污染的标准差
        VolatilityShadowResult rawRes = UsOvernightEngine.evaluateVolatilityShadow(
                obsDate, new BigDecimal("-0.70"), soxxRaw, spxCloses);
        assertThat(rawRes.status()).isEqualTo(UsOvernightDTO.VOL_SUSPENDED);
        assertThat(rawRes.sampleStd60dPp()).isNull();
        assertThat(rawRes.zScore60d()).isNull();
        assertThat(rawRes.anomalyDate()).isEqualTo("2026-11-05");
        assertThat(rawRes.anomalyJumpPct().doubleValue()).isLessThan(-65.0);

        // 2. 干净复权序列应正常算出样本标准差（ddof=1）与标准 Z 分数
        VolatilityShadowResult adjRes = UsOvernightEngine.evaluateVolatilityShadow(
                obsDate, new BigDecimal("-0.70"), soxxAdjusted, spxCloses);
        assertThat(adjRes.status()).isEqualTo(UsOvernightDTO.VOL_OK);
        assertThat(adjRes.sampleStd60dPp()).isNotNull();
        assertThat(adjRes.sampleStd60dPp().doubleValue()).isBetween(1.5, 4.5);
        assertThat(adjRes.zScore60d()).isNotNull();

        // 3. 交易日不足 61 日 -> INSUFFICIENT，零异常
        VolatilityShadowResult shortRes = UsOvernightEngine.evaluateVolatilityShadow(
                obsDate, new BigDecimal("-0.70"),
                Map.of(LocalDate.of(2026, 12, 29), new BigDecimal("140")),
                Map.of(LocalDate.of(2026, 12, 29), new BigDecimal("7390")));
        assertThat(shortRes.status()).isEqualTo(UsOvernightDTO.VOL_INSUFFICIENT);

        // 4. 恒定序列标准差为 0 -> SUSPENDED
        TreeMap<LocalDate, BigDecimal> flat = new TreeMap<>();
        spxCloses.keySet().forEach(k -> flat.put(k, new BigDecimal("100.00")));
        VolatilityShadowResult zeroStd = UsOvernightEngine.evaluateVolatilityShadow(
                obsDate, new BigDecimal("1.00"), flat, flat);
        assertThat(zeroStd.status()).isEqualTo(UsOvernightDTO.VOL_SUSPENDED);
    }

    @Test
    void handlesFridayToMondayUsHolidayEarlyCloseDstAndChinaLongHolidayReversal() {
        // 1. 周五美股 (2026-12-18) -> 下周一 A 股开盘 (2026-12-21)
        assertThat(UsTradingCalendar.usSessionsForATradeDate(LocalDate.of(2026, 12, 21)))
                .containsExactly(LocalDate.of(2026, 12, 18));

        // 2. 美国单边休市（2026-01-19 马丁路德金纪念日）-> 北京周二 2026-01-20 无新增美东常规盘，绝不复用上周五
        assertThat(UsTradingCalendar.usSessionsForATradeDate(LocalDate.of(2026, 1, 20))).isEmpty();
        assertThat(UsTradingCalendar.closedReasonForATradeDate(LocalDate.of(2026, 1, 20)))
                .contains("马丁路德金纪念日");

        // 3. 国内国庆长假后首个交易日（2026-10-08）聚合 09-30 至 10-07 的 6 晚美股
        List<LocalDate> octSessions = UsTradingCalendar.usSessionsForATradeDate(LocalDate.of(2026, 10, 8));
        assertThat(octSessions).containsExactly(
                LocalDate.of(2026, 9, 30),
                LocalDate.of(2026, 10, 1),
                LocalDate.of(2026, 10, 2),
                LocalDate.of(2026, 10, 5),
                LocalDate.of(2026, 10, 6),
                LocalDate.of(2026, 10, 7));

        // 长假连乘与中途反转检验（前 5 晚连涨，末晚跳水）
        Map<LocalDate, BigDecimal> spxMap = new LinkedHashMap<>();
        Map<LocalDate, BigDecimal> soxxMap = new LinkedHashMap<>();
        spxMap.put(LocalDate.of(2026, 9, 30), new BigDecimal("0.50"));
        spxMap.put(LocalDate.of(2026, 10, 1), new BigDecimal("0.60"));
        spxMap.put(LocalDate.of(2026, 10, 2), new BigDecimal("0.40"));
        spxMap.put(LocalDate.of(2026, 10, 5), new BigDecimal("0.70"));
        spxMap.put(LocalDate.of(2026, 10, 6), new BigDecimal("0.30"));
        spxMap.put(LocalDate.of(2026, 10, 7), new BigDecimal("-1.20"));
        soxxMap.put(LocalDate.of(2026, 9, 30), new BigDecimal("1.50"));
        soxxMap.put(LocalDate.of(2026, 10, 1), new BigDecimal("1.20"));
        soxxMap.put(LocalDate.of(2026, 10, 2), new BigDecimal("0.80"));
        soxxMap.put(LocalDate.of(2026, 10, 5), new BigDecimal("1.00"));
        soxxMap.put(LocalDate.of(2026, 10, 6), new BigDecimal("0.50"));
        soxxMap.put(LocalDate.of(2026, 10, 7), new BigDecimal("-2.40"));

        HolidayWindowSummary holiday = UsOvernightEngine.evaluateHolidayWindow(
                octSessions, Map.of("SPX", spxMap, "SOXX", soxxMap));
        assertThat(holiday.multiNight()).isTrue();
        assertThat(holiday.missingUsDates()).isEmpty();
        assertThat(holiday.hasReversal()).isTrue();
        var soxxMove = holiday.keyMoves().stream().filter(m -> "SOXX".equals(m.ticker())).findFirst().orElseThrow();
        assertThat(soxxMove.reversed()).isTrue();
        assertThat(soxxMove.cumulativePct()).isNotNull();

        // 缺失中间交易日时不展示完整区间累计
        Map<LocalDate, BigDecimal> incompleteSpx = new LinkedHashMap<>(spxMap);
        incompleteSpx.remove(LocalDate.of(2026, 10, 2));
        HolidayWindowSummary gapHoliday = UsOvernightEngine.evaluateHolidayWindow(
                octSessions, Map.of("SPX", incompleteSpx));
        assertThat(gapHoliday.missingUsDates()).containsExactly("2026-10-02");
        assertThat(gapHoliday.keyMoves().get(0).cumulativePct()).isNull();

        // 4. 夏令时 vs 冬令时 + 提前收盘（平安夜 13:00 ET -> 北京次日 02:00）+ 盘后时段区分
        assertThat(UsTradingCalendar.regularCloseBeijing(LocalDate.of(2026, 7, 15)).toLocalTime())
                .hasHour(4).hasMinute(0);
        assertThat(UsTradingCalendar.regularCloseBeijing(LocalDate.of(2026, 12, 30)).toLocalTime())
                .hasHour(5).hasMinute(0);
        assertThat(UsTradingCalendar.isEarlyCloseDay(LocalDate.of(2026, 12, 24))).isTrue();
        assertThat(UsTradingCalendar.regularCloseBeijing(LocalDate.of(2026, 12, 24)).toLocalTime())
                .hasHour(2).hasMinute(0);
        // 冬令时 08:15 对应美东 19:15 仍在盘后；夏令时 08:15 对应美东 20:15 盘后已收盘
        assertThat(UsTradingCalendar.describeAfterHoursPhase(
                LocalDate.of(2026, 12, 30), LocalDateTime.of(2026, 12, 31, 8, 15))).contains("进行中");
        assertThat(UsTradingCalendar.describeAfterHoursPhase(
                LocalDate.of(2026, 7, 15), LocalDateTime.of(2026, 7, 16, 8, 15))).contains("已收盘");
    }

    @Test
    void verifiesDec30AndDec31SoftwareContinuationSemiconductorReversalAndOpportunityInvalidation() {
        LocalDate usDate = LocalDate.of(2026, 12, 30);
        LocalDate aDate = LocalDate.of(2026, 12, 31);
        LocalDateTime cutoff = LocalDateTime.of(2026, 12, 31, 8, 15);

        Map<String, RawUsQuote> quotes = new LinkedHashMap<>();
        quotes.put("SPX", q("SPX", "7331.44", "-0.84", usDate));
        quotes.put("IXIC", q("IXIC", "24729.82", "-0.83", usDate));
        quotes.put("BUG", q("BUG", "65.88", "4.66", usDate));
        quotes.put("CIBR", q("CIBR", "124.30", "3.03", usDate));
        quotes.put("IGV", q("IGV", "105.59", "0.89", usDate));
        quotes.put("SOXX", q("SOXX", "137.82", "-1.54", usDate));
        quotes.put("SOX", q("SOX", "9491.35", "-1.49", usDate));
        quotes.put("NVDA", q("NVDA", "136.67", "-2.46", usDate));
        // 标普 11 行业全跌场景：用于校验上涨榜为空
        quotes.put("XLK", q("XLK", "165.25", "-0.63", usDate));
        quotes.put("XLB", q("XLB", "49.13", "-1.70", usDate));
        quotes.put("XLRE", q("XLRE", "44.29", "-1.29", usDate));

        List<RawOvernightNews> news = List.of(
                new RawOvernightNews("Google 披露测试环境 AI 模型安全外泄事件",
                        "Google 博客披露网络安全事件。", "Google Blog", UsOvernightDTO.EVIDENCE_OFFICIAL,
                        "https://blog.google/test", null, LocalDateTime.of(2026, 12, 29, 23, 0),
                        LocalDateTime.of(2026, 12, 30, 6, 0), LocalDateTime.of(2026, 12, 31, 6, 15)),
                // 未来消息（09:35 > 08:15 截止时间）：必须被严厉剔除，绝不污染历史归档！
                new RawOvernightNews("A股开盘后网络安全概念十余股涨停",
                        "盘中拉升报道。", "某媒体", UsOvernightDTO.EVIDENCE_MEDIA,
                        "https://example.com/future", null, null,
                        LocalDateTime.of(2026, 12, 31, 9, 35), LocalDateTime.of(2026, 12, 31, 9, 36)),
                // 纯涨跌播报无原因：不应判定为 REPORTED_CAUSE
                new RawOvernightNews("费城半导体收跌1.49%，英伟达跌超2%",
                        "盘面播报。", "播报源", UsOvernightDTO.EVIDENCE_MEDIA,
                        "https://example.com/chatter", null, null,
                        LocalDateTime.of(2026, 12, 31, 5, 10), LocalDateTime.of(2026, 12, 31, 6, 15))
        );

        // 注入 SOXX 波动率暂停状态，验证当晚 SOXX 仍正常进跌幅榜与暂避卡
        Map<String, VolatilityShadowResult> vol = Map.of(
                "SOXX", new VolatilityShadowResult(UsOvernightDTO.VOL_SUSPENDED, null, null, null,
                        "2026-11-05", new BigDecimal("-70.72"), "拆股停用")
        );

        ComputedBriefing c = UsOvernightEngine.compute(new EngineInput(
                aDate, usDate, List.of(usDate), false, null, cutoff, quotes, vol, null, news, Map.of()));

        // 标普行业全跌时上涨榜必须为空
        assertThat(c.sectorTopUp()).isEmpty();
        assertThat(c.sectorTopDown()).isNotEmpty();

        // 未来消息已被过滤，证据库不含 09:35 盘中报道
        assertThat(c.evidences()).noneMatch(e -> e.title().contains("十余股涨停"));

        // 网安 BUG 进机会观察；IGV (+0.89% / 超标普 +1.73pp) 进等待确认并保留相对强势提示；SOXX 进暂避风险；弱传导 XLRE 不进机会/暂避
        ThemeObservationCard cyberCard = c.opportunityCards().stream()
                .filter(card -> "cybersecurity".equals(card.themeKey())).findFirst().orElseThrow();
        ThemeObservationCard semiCard = c.avoidCards().stream()
                .filter(card -> "semiconductor".equals(card.themeKey())).findFirst().orElseThrow();
        assertThat(c.waitCards()).anyMatch(card -> "software_cloud".equals(card.themeKey()));
        assertThat(c.avoidCards()).noneMatch(card -> "us_real_estate".equals(card.themeKey()));

        // 四栏核验 1：软件 ETF 159852 温和开盘 +0.16%，10:00 相对开盘 +3.06% -> 延续确认
        BigDecimal csi300Intraday = new BigDecimal("0.74");
        EtfTimelineCheck softCheck = UsOvernightEngine.evaluateEtfTimeline(
                UsOvernightDTO.TIER_OPPORTUNITY,
                new EtfTimelineCheck("159852", "软件ETF嘉实", new BigDecimal("0.620"),
                        new BigDecimal("0.621"), "AUCTION_0926", "09:26", null, null,
                        new BigDecimal("0.640"), "10:00", "BATCH_1000", null, null,
                        new BigDecimal("0.657"), "14:11", true,
                        null, UsOvernightDTO.CLOSE_PENDING, null, null, csi300Intraday, null, null, null),
                csi300Intraday);
        assertThat(softCheck.validationStatus()).isEqualTo(UsOvernightDTO.VALID_CONTINUING);
        assertThat(softCheck.ret1000VsOpenPct()).isEqualByComparingTo("3.06");

        // 四栏核验 2：机会观察高开后回落跌破开盘价 -> INVALIDATED，左侧盘前 tier 仍为 OPPORTUNITY
        EtfTimelineCheck failedOpp = UsOvernightEngine.evaluateEtfTimeline(
                UsOvernightDTO.TIER_OPPORTUNITY,
                new EtfTimelineCheck("159852", "软件ETF嘉实", new BigDecimal("0.620"),
                        new BigDecimal("0.635"), "AUCTION_0926", "09:26", null, null,
                        new BigDecimal("0.628"), "10:00", "BATCH_1000", null, null,
                        new BigDecimal("0.626"), "10:15", true,
                        null, UsOvernightDTO.CLOSE_PENDING, null, null, csi300Intraday, null, null, null),
                csi300Intraday);
        assertThat(failedOpp.validationStatus()).isEqualTo(UsOvernightDTO.VALID_INVALIDATED);
        ThemeObservationCard enrichedCyber = UsOvernightEngine.attachOutcomesToCard(
                cyberCard, Map.of("159852", failedOpp), csi300Intraday);
        assertThat(enrichedCyber.tier()).isEqualTo(UsOvernightDTO.TIER_OPPORTUNITY);
        assertThat(enrichedCyber.cardValidationStatus()).isEqualTo(UsOvernightDTO.VALID_INVALIDATED);

        // 四栏核验 3：半导体 ETF 512480 09:26 低开 -0.55%、10:00 仍弱 -0.42%，14:11 翻红 +1.38% 跑赢沪深300 +0.74% -> REVERSED_UP
        EtfTimelineCheck semi1000 = UsOvernightEngine.evaluateEtfTimeline(
                UsOvernightDTO.TIER_AVOID,
                new EtfTimelineCheck("512480", "半导体ETF", new BigDecimal("0.725"),
                        new BigDecimal("0.721"), "AUCTION_0926", "09:26", null, null,
                        new BigDecimal("0.718"), "10:00", "BATCH_1000", null, null,
                        new BigDecimal("0.718"), "10:00", true,
                        null, UsOvernightDTO.CLOSE_PENDING, null, null, new BigDecimal("-0.10"), null, null, null),
                new BigDecimal("-0.10"));
        assertThat(semi1000.validationStatus()).isEqualTo(UsOvernightDTO.VALID_STILL_WEAK);

        EtfTimelineCheck semi1411 = UsOvernightEngine.evaluateEtfTimeline(
                UsOvernightDTO.TIER_AVOID,
                new EtfTimelineCheck("512480", "半导体ETF", new BigDecimal("0.725"),
                        new BigDecimal("0.721"), "AUCTION_0926", "09:26", null, null,
                        new BigDecimal("0.718"), "10:00", "BATCH_1000", null, null,
                        new BigDecimal("0.735"), "14:11", true,
                        null, UsOvernightDTO.CLOSE_PENDING, null, null, csi300Intraday, null, null, null),
                csi300Intraday);
        assertThat(semi1411.validationStatus()).isEqualTo(UsOvernightDTO.VALID_REVERSED_UP);
        ThemeObservationCard enrichedSemi = UsOvernightEngine.attachOutcomesToCard(
                semiCard, Map.of("512480", semi1411), csi300Intraday);
        assertThat(enrichedSemi.tier()).isEqualTo(UsOvernightDTO.TIER_AVOID);
        assertThat(enrichedSemi.cardValidationStatus()).isEqualTo(UsOvernightDTO.VALID_REVERSED_UP);
    }

    @Test
    void enforcesExportControlSplitPeerDivergenceAiEvidenceGuardDedupAndWecomLimit() {
        LocalDate usDate = LocalDate.of(2026, 12, 30);
        LocalDate aDate = LocalDate.of(2026, 12, 31);
        LocalDateTime cutoff = LocalDateTime.of(2026, 12, 31, 8, 15);

        // 1. 出口管制双向分流 + 网安同业分化（BUG 涨但 CIBR 跌）
        Map<String, RawUsQuote> quotes = new LinkedHashMap<>();
        quotes.put("SPX", q("SPX", "7331.44", "-0.40", usDate));
        quotes.put("SOXX", q("SOXX", "137.82", "-2.20", usDate));
        quotes.put("SOX", q("SOX", "9491.35", "-2.10", usDate));
        quotes.put("NVDA", q("NVDA", "136.67", "-3.10", usDate));
        quotes.put("BUG", q("BUG", "65.88", "2.10", usDate));
        quotes.put("CIBR", q("CIBR", "124.30", "-0.90", usDate));

        List<RawOvernightNews> news = List.of(
                new RawOvernightNews("美国商务部升级对华高端AI芯片出口管制规则",
                        "限制先进半导体设备及算力芯片对华出口。", "路透社", UsOvernightDTO.EVIDENCE_OFFICIAL,
                        "https://example.com/export", null, null,
                        LocalDateTime.of(2026, 12, 31, 4, 30), LocalDateTime.of(2026, 12, 31, 6, 15))
        );

        ComputedBriefing c = UsOvernightEngine.compute(new EngineInput(
                aDate, usDate, List.of(usDate), false, null, cutoff, quotes, Map.of(), null, news, Map.of()));

        // 同业分化 -> cybersecurity 必须降级到 WAIT_CONFIRM
        assertThat(c.opportunityCards()).noneMatch(card -> "cybersecurity".equals(card.themeKey()));
        assertThat(c.waitCards()).anyMatch(card -> "cybersecurity".equals(card.themeKey()));

        // 出口管制 -> 半导体拆分为「海外算力供应链(AVOID)」与「国产替代半导体(WAIT_CONFIRM)」
        assertThat(c.avoidCards()).anyMatch(card -> "semiconductor_supply".equals(card.themeKey()));
        assertThat(c.waitCards()).anyMatch(card -> "semiconductor_domestic".equals(card.themeKey()));

        // 2. AI 幻觉证据编号与禁词强校验
        List<NewsEvidenceItem> validEvs = c.evidences();
        assertThat(UsOvernightEngine.isValidAiMarkdown(
                "### 一、昨晚美股\n- 根据 [E1] 出口管制消息，半导体硬件承压，开盘需防低开并在 10:00 核验国产替代与海外链分化，仅供参考不构成投资建议。"
                        + "进一步观察 515880 与 588200 的量价承接，严防追高。", validEvs)).isTrue();
        assertThat(UsOvernightEngine.isValidAiMarkdown(
                "### 一、昨晚美股\n- 根据 [E99] 未知消息大涨，建议进一步观察全市场板块表现，避免盲目操作，以上仅供研究参考。", validEvs)).isFalse();
        assertThat(UsOvernightEngine.isValidAiMarkdown(
                "### 一、昨晚美股\n- 根据 [E1] 消息，明日半导体必涨无疑，建议满仓冲进去把握大机会，以上内容仅供内部交流参考。", validEvs)).isFalse();

        // 3. 同一 ETF 冲突去重统计 + 样本量 <20 守卫
        VerificationLedgerView ledger = UsOvernightEngine.aggregateVerificationLedger(30, List.of(
                new VerificationOutcomeRow("2026-12-31", "515030", "新能源车ETF", "OPPORTUNITY", "机会观察", 2,
                        new BigDecimal("0.60"), new BigDecimal("0.40"), new BigDecimal("1.10"), new BigDecimal("1.70"),
                        new BigDecimal("0.50"), "SETTLED", "CONTINUING"),
                // 重复的同日同代码行必须被防御性去重
                new VerificationOutcomeRow("2026-12-31", "515030", "新能源车ETF", "OPPORTUNITY", "机会观察", 2,
                        new BigDecimal("0.60"), new BigDecimal("0.40"), new BigDecimal("1.10"), new BigDecimal("1.70"),
                        new BigDecimal("0.50"), "SETTLED", "CONTINUING")
        ));
        assertThat(ledger.totalDistinctSamples()).isEqualTo(1);
        assertThat(ledger.buckets().get(0).sufficientSample()).isFalse();

        // 4. 企微 4096 字节上限与零禁词验证（单独推送 + 合流盘前推送）
        String ruleMd = UsOvernightEngine.buildRuleSummaryMarkdown(aDate, usDate, c);
        UsOvernightBriefingView view = new UsOvernightBriefingView(
                true, 1L, 1, UsOvernightDTO.STAGE_PRE_OPEN_0815, aDate.toString(), usDate.toString(),
                List.of(usDate.toString()), false, null, "2026-12-31 08:15", null, false,
                UsOvernightDTO.RULE_VERSION, c.headlineSummary(), null,
                c.benchmarks(), c.sectorTopUp(), c.sectorTopDown(), c.allSectors(),
                c.thematicTopUp(), c.thematicTopDown(), c.allThematics(), c.controls(),
                c.afterHoursAlerts(), c.evidences(), c.opportunityCards(), c.avoidCards(), c.waitCards(),
                ruleMd, false, null, null, "2026-12-31 08:15", List.of(), ledger, UsOvernightDTO.DISCLAIMER);
        String pushTitle = UsOvernightEngine.buildPushTitle(view);
        String pushMd = UsOvernightEngine.formatCompactPushMarkdown(view);
        String wecom = PushReportFormat.wecomMarkdown(pushTitle, pushMd, 4096);
        assertThat(wecom.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(4096);
        assertThat(UsOvernightEngine.containsBannedWord(pushMd)).isFalse();
        assertThat(UsOvernightEngine.containsBannedWord(ruleMd)).isFalse();

        PreMarketUsOvernightExcerpt excerpt = UsOvernightEngine.buildPreMarketExcerpt(view);
        assertThat(excerpt).isNotNull();
        assertThat(excerpt.summaryLines()).hasSizeBetween(2, 5);
        assertThat(PreMarketEtfEngine.containsBannedWord(String.join("\n", excerpt.summaryLines()))).isFalse();

        // 5. 四表 SchemaRepair 完整性校验
        assertThat(UsOvernightSchemaRepair.missingTables(List.of())).containsExactly(
                UsOvernightSchemaRepair.TABLE_SESSION,
                UsOvernightSchemaRepair.TABLE_BRIEFING,
                UsOvernightSchemaRepair.TABLE_ATTRIBUTION,
                UsOvernightSchemaRepair.TABLE_OUTCOME);
        assertThat(UsOvernightSchemaRepair.missingTables(UsOvernightSchemaRepair.allTables())).isEmpty();
    }

    @Test
    void parsesSinaAfterHoursRejectsGbHxcAndValidatesTencentMinuteDate() {
        String sinaBody = ""
                + "var hq_str_gb_bug=\"BUG,65.8800,4.66,2026-12-31 14:07:20,2.9348,64.66,67.14,64.40,0,0,0,0,0,0,0,0,0,0,0,0,0,"
                + "66.9300,1.59,1.05,Dec 31 01:07AM EST,Dec 30 04:00PM EST,62.9451,0,1,2026,0,0,0,0,0,0,0,0\";\n"
                + "var hq_str_gb_hxc=\"HXC,22.6150,0.00,2026-12-31 14:06:51,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,"
                + "0,0,0,,Dec 30 09:30AM EST,22.6400,0,1,2026,0,0,0,0,0,0,0,0\";";

        Map<String, RawUsQuote> parsed = new LinkedHashMap<>();
        UsOvernightMarketClient.parseSinaUsQuotes(sinaBody, LocalDateTime.of(2026, 12, 31, 8, 15), parsed);

        assertThat(parsed).containsKey("BUG");
        assertThat(parsed).doesNotContainKey("HXC"); // gb_hxc 必须被显式排除
        RawUsQuote bug = parsed.get("BUG");
        assertThat(bug.regularSessionDate()).isEqualTo(LocalDate.of(2026, 12, 30));
        assertThat(bug.closePrice()).isEqualByComparingTo("65.88");
        assertThat(bug.afterHoursPrice()).isEqualByComparingTo("66.93");
        assertThat(bug.afterHoursPct()).isEqualByComparingTo("1.59");

        String minJson = "{\"code\":0,\"data\":{\"sh512480\":{\"data\":{\"date\":\"20261231\",\"data\":["
                + "\"0930 0.721 18155 1308976.00\",\"1000 0.718 980000 70400000.00\"]}}}}";
        MinutePoint okPt = UsOvernightMarketClient.parseTencentMinutePoint(
                minJson, "sh512480", LocalDate.of(2026, 12, 31), "1000");
        assertThat(okPt).isNotNull();
        assertThat(okPt.price()).isEqualByComparingTo("0.718");
        assertThat(okPt.cumulativeTurnoverYuan()).isEqualByComparingTo("70400000.00");

        // 日期不匹配时必须返回 null，禁止错用历史分时
        assertThat(UsOvernightMarketClient.parseTencentMinutePoint(
                minJson, "sh512480", LocalDate.of(2026, 12, 30), "1000")).isNull();
    }

    private static RawUsQuote q(String ticker, String px, String pct, LocalDate date) {
        return new RawUsQuote(
                ticker, "us" + ticker, new BigDecimal(px), null, new BigDecimal(pct),
                date, date + " 16:00:01", "tencent", null, null, null, null, null);
    }
}
