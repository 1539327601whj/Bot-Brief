package com.ai.daily.portfolio;

import com.ai.daily.portfolio.CninfoAnnouncementClient.RawAnnouncement;
import com.ai.daily.portfolio.CninfoAnnouncementRepository.AnnouncementRow;
import com.ai.daily.portfolio.PortfolioLookthroughService.LookthroughResponse;
import com.ai.daily.portfolio.PortfolioLookthroughService.UnderlyingStockExposure;
import com.ai.daily.screener.ChinaTradingCalendar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 持仓 / 自选个股与重仓成分股巨潮一手公告防雷雷达服务（ADR-034）。
 *
 * <p>只保留高价值基本面与防雷类公告（业绩预告/快报、增持回购、分红派息、减持提示、并购重组、监管问询/立案/ST风险、定期报告），
 * 自动滤除独立董事意见、法律意见书、会议通知、募集资金日常理财等程序性水公告。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CninfoAnnouncementService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final int MAX_TRACKED_STOCKS_PER_USER = 15;

    private final CninfoAnnouncementClient client;
    private final CninfoAnnouncementRepository repository;
    private final PortfolioRepository portfolioRepository;
    private final WatchlistRepository watchlistRepository;
    private final PortfolioLookthroughService lookthroughService;

    @Value("${portfolio.monitor.enabled:true}")
    private boolean schedulerEnabled = true;

    public record AnnouncementItemView(
            String announcementId,
            String secCode,
            String secName,
            String title,
            String category,
            String importance,
            String polarity,
            String polarityLabel,
            String publishTime,
            String publishDate,
            String pdfUrl,
            String relationTag
    ) {}

    public record AnnouncementRadarResponse(
            int trackedStockCount,
            int totalCount,
            int riskAlertCount,
            int bullishCount,
            List<AnnouncementItemView> items,
            String note
    ) {}

    public record ClassifiedAnnouncement(String category, String importance, String polarity) {}

    /** 工作日收盘后 18:10 低频温和拉取所有活跃用户的关注个股一手公告，并在凌晨清理 90 天前归档。 */
    @Scheduled(cron = "0 10 18 * * MON-FRI", zone = "Asia/Shanghai")
    public void scheduledEveningSync() {
        if (!schedulerEnabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        try {
            Set<String> stockCodes = new LinkedHashSet<>();
            for (Long uid : portfolioRepository.findUserIdsWithHoldings()) {
                stockCodes.addAll(resolveTrackedStockRelations(uid, false).keySet());
                if (stockCodes.size() >= 45) break;
            }
            for (String code : watchlistRepository.listAllDistinctCodes(45)) {
                if (isAStockCode(code)) stockCodes.add(code);
                if (stockCodes.size() >= 45) break;
            }
            int synced = syncStockList(List.copyOf(stockCodes), 30, 45);
            repository.deleteOlderThan(today.minusDays(90));
            if (synced > 0) {
                log.info("巨潮官方公告晚间防雷同步完成：覆盖 {} 只关注个股，新增重要公告 {} 条", stockCodes.size(), synced);
            }
        } catch (Exception e) {
            log.debug("巨潮官方公告定时同步跳过：{}", e.getMessage());
        }
    }

    /** 查询当前用户的持仓个股 + 自选个股 + 持仓 ETF 底层前排重仓股的巨潮官方公告防雷列表。 */
    public AnnouncementRadarResponse getUserRadar(Long userId, boolean demoMode, int days, boolean forceSync) {
        int safeDays = Math.max(7, Math.min(90, days));
        if (demoMode) {
            return new AnnouncementRadarResponse(
                    2, 2, 0, 2,
                    List.of(
                            new AnnouncementItemView("demo-1", "600519", "贵州茅台",
                                    "贵州茅台2026年中期权益分派实施公告", "分红派息", "L1", "BULLISH", "偏暖/分红",
                                    LocalDate.now(SHANGHAI) + " 18:00", LocalDate.now(SHANGHAI).toString(),
                                    null, "ETF重仓穿透"),
                            new AnnouncementItemView("demo-2", "300750", "宁德时代",
                                    "宁德时代关于回购公司股份进展的公告", "增持回购", "L1", "BULLISH", "偏暖/回购",
                                    LocalDate.now(SHANGHAI).minusDays(1) + " 19:20", LocalDate.now(SHANGHAI).minusDays(1).toString(),
                                    null, "ETF重仓穿透")),
                    "公开演示模式：展示巨潮官方一手公告防雷雷达示例，登录正式账号后自动跟踪您的持仓、自选及 ETF 穿透重仓龙头股。");
        }

        Map<String, String> tracked = resolveTrackedStockRelations(userId, false);
        if (tracked.isEmpty()) {
            return new AnnouncementRadarResponse(0, 0, 0, 0, List.of(),
                    "当前暂无可跟踪的 A 股个股或已穿透 ETF 成分股，添加个股持仓/自选或补齐 ETF 成分后即可监控巨潮官方公告。");
        }

        List<String> codes = List.copyOf(tracked.keySet());
        LocalDate fromDate = LocalDate.now(SHANGHAI).minusDays(safeDays);
        List<AnnouncementRow> stored = repository.queryByCodes(codes, fromDate, 80);

        if (forceSync || stored.isEmpty()) {
            // 手动/冷启动仅同步前 8 只避免 HTTP 长阻塞，其余标的异步温和补齐
            int inlineCap = 8;
            syncStockList(codes, safeDays, inlineCap);
            if (codes.size() > inlineCap) {
                List<String> tail = List.copyOf(codes.subList(inlineCap, Math.min(codes.size(), MAX_TRACKED_STOCKS_PER_USER)));
                java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try {
                        syncStockList(tail, safeDays, tail.size());
                    } catch (Exception ignored) {
                    }
                });
            }
            stored = repository.queryByCodes(codes, fromDate, 80);
        }

        int riskCnt = 0;
        int bullCnt = 0;
        List<AnnouncementItemView> views = new ArrayList<>(stored.size());
        for (AnnouncementRow r : stored) {
            if ("BEARISH".equals(r.polarity())) riskCnt++;
            else if ("BULLISH".equals(r.polarity())) bullCnt++;
            String polLabel = switch (r.polarity()) {
                case "BULLISH" -> "偏暖催化";
                case "BEARISH" -> "防雷警示";
                default -> "客观披露";
            };
            views.add(new AnnouncementItemView(
                    r.announcementId(),
                    r.secCode(),
                    r.secName(),
                    r.title(),
                    r.category(),
                    r.importance(),
                    r.polarity(),
                    polLabel,
                    r.publishTime().format(DT_FMT),
                    r.publishDate().toString(),
                    r.pdfUrl(),
                    tracked.getOrDefault(r.secCode(), "关注个股")));
        }

        String note = String.format("已监控 %d 只关联 A 股（直持个股 + 云端自选 + ETF 穿透前排龙头），近 %d 天捕获高价值一手公告 %d 条（防雷警示 %d 条 / 偏暖催化 %d 条）。",
                codes.size(), safeDays, views.size(), riskCnt, bullCnt);
        return new AnnouncementRadarResponse(codes.size(), views.size(), riskCnt, bullCnt, views, note);
    }

    /** 汇总用户应跟踪的 A 股代码及关系标签（上限 15 只，避免过度外呼）。 */
    private Map<String, String> resolveTrackedStockRelations(Long userId, boolean demoMode) {
        Map<String, String> map = new LinkedHashMap<>();
        if (userId == null) return map;
        try {
            for (PortfolioRepository.HoldingRow h : portfolioRepository.listHoldings(userId)) {
                if (h.shares() > 0 && isAStockCode(h.rawCode())) {
                    map.putIfAbsent(h.rawCode().trim(), "实盘持仓");
                }
            }
            for (WatchlistRepository.WatchlistRow w : watchlistRepository.listByUser(userId)) {
                if (isAStockCode(w.rawCode())) {
                    map.putIfAbsent(w.rawCode().trim(), "云端自选");
                }
            }
            if (map.size() < MAX_TRACKED_STOCKS_PER_USER) {
                LookthroughResponse lt = lookthroughService.analyze(userId, demoMode);
                if (lt != null && lt.topUnderlyings() != null) {
                    for (UnderlyingStockExposure u : lt.topUnderlyings()) {
                        if (map.size() >= MAX_TRACKED_STOCKS_PER_USER) break;
                        String digits = u.stockCode() == null ? "" : u.stockCode().replaceAll("\\D", "");
                        if (isAStockCode(digits)) {
                            map.putIfAbsent(digits, "ETF重仓穿透");
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("汇总巨潮跟踪个股跳过：{}", e.getMessage());
        }
        return map;
    }

    private int syncStockList(List<String> stockCodes, int days, int maxCount) {
        int insertedTotal = 0;
        int lim = Math.min(stockCodes.size(), Math.max(1, maxCount));
        for (int i = 0; i < lim; i++) {
            String code = stockCodes.get(i);
            List<RawAnnouncement> rawList = client.fetchStockAnnouncements(code, days, 15);
            List<AnnouncementRow> worthy = new ArrayList<>();
            for (RawAnnouncement raw : rawList) {
                ClassifiedAnnouncement cls = classifyImportantAnnouncement(raw.title());
                if (cls == null) continue;
                worthy.add(new AnnouncementRow(
                        null,
                        raw.announcementId(),
                        raw.secCode(),
                        raw.secName(),
                        raw.title(),
                        cls.category(),
                        cls.importance(),
                        cls.polarity(),
                        raw.publishTime(),
                        raw.publishTime().toLocalDate(),
                        raw.pdfUrl()));
            }
            if (!worthy.isEmpty()) {
                insertedTotal += repository.upsertAll(worthy);
            }
            if (i < lim - 1) {
                try {
                    Thread.sleep(160);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return insertedTotal;
    }

    /**
     * 纯函数高价值公告过滤与多空防雷分类（返回 null 表示程序性水公告，直接忽略）。
     */
    public static ClassifiedAnnouncement classifyImportantAnnouncement(String title) {
        if (title == null || title.isBlank()) return null;
        String t = title.trim();

        // 过滤程序性、辅助性水公告（保留含核心风险/利好事项的决议公告；不再一刀切误杀提供担保与交易异动）
        for (String noise : List.of(
                "法律意见书", "独立董事", "核查意见", "鉴证报告", "审计报告", "会议通知", "召开股东大会",
                "决议公告", "募集资金", "闲置自有资金", "现金管理", "关联交易", "换届",
                "续聘会计师", "证券事务代表", "投资者关系活动", "可转债转股结果")) {
            if (t.contains(noise)
                    && !containsAny(t, "立案", "处罚", "减持", "分红", "权益分派", "利润分配",
                    "重组", "收购", "业绩", "回购", "增持", "违约", "退市", "违规担保", "逾期担保", "中标", "重大合同")) {
                return null;
            }
        }

        // 1. 强防雷警示（L1 / BEARISH）
        if (containsAny(t, "立案调查", "立案告知", "行政处罚", "风险警示", "退市风险", "问询函", "警示函", "监管函", "债务违约", "冻结", "被查", "违规担保", "逾期担保")) {
            return new ClassifiedAnnouncement("监管风险", "L1", "BEARISH");
        }
        if (containsAny(t, "减持计划", "拟减持", "大宗交易减持", "减持股份", "减持超过", "权益变动") && t.contains("减持")) {
            return new ClassifiedAnnouncement("减持提示", "L1", "BEARISH");
        }
        if (containsAny(t, "股票交易异常波动", "严重异常波动", "交易风险提示")) {
            return new ClassifiedAnnouncement("异动风险", "L2", "BEARISH");
        }
        if (containsAny(t, "提供担保", "对外担保") && containsAny(t, "超额", "超过", "逾期", "诉讼", "代偿", "反担保")) {
            return new ClassifiedAnnouncement("担保风险", "L2", "BEARISH");
        }

        // 2. 业绩预告/快报（L1）
        if (containsAny(t, "业绩预告", "业绩快报", "业绩预增", "业绩预减", "业绩预亏", "业绩扭亏")) {
            if (containsAny(t, "预亏", "预减", "首亏", "续亏", "亏损", "下滑", "下降")) {
                return new ClassifiedAnnouncement("业绩预告", "L1", "BEARISH");
            }
            if (containsAny(t, "预增", "扭亏", "增长", "预盈", "大增")) {
                return new ClassifiedAnnouncement("业绩预告", "L1", "BULLISH");
            }
            return new ClassifiedAnnouncement("业绩预告", "L1", "NEUTRAL");
        }

        // 3. 增持回购 & 分红派息（L1 / BULLISH）
        if (containsAny(t, "回购股份", "回购公司股份", "增持计划", "拟增持", "增持股份", "增持公司股份") && !t.contains("减持")) {
            return new ClassifiedAnnouncement("增持回购", "L1", "BULLISH");
        }
        if (containsAny(t, "权益分派", "利润分配", "现金分红", "特别分红", "中期分红")) {
            return new ClassifiedAnnouncement("分红派息", "L1", "BULLISH");
        }

        // 4. 并购重组 / 重大合同中标（L1/L2）
        if (containsAny(t, "重大资产重组", "发行股份购买资产", "吸收合并", "收购股权", "要约收购")) {
            return new ClassifiedAnnouncement("并购重组", "L1", "NEUTRAL");
        }
        if (containsAny(t, "重大合同", "中标公告", "项目中标", "签署战略合作", "获得药品注册", "获批上市")) {
            return new ClassifiedAnnouncement("重大事项", "L2", "BULLISH");
        }

        // 5. 定期报告（年报/半年报/季报正文或摘要，排除更正/取消）
        if (containsAny(t, "年度报告摘要", "半年度报告摘要", "第一季度报告", "第三季度报告", "年年度报告")
                && !containsAny(t, "英文版", "更正", "补充", "提示性")) {
            return new ClassifiedAnnouncement("定期报告", "L2", "NEUTRAL");
        }

        return null;
    }

    private static boolean containsAny(String s, String... words) {
        for (String w : words) {
            if (s.contains(w)) return true;
        }
        return false;
    }

    private static boolean isAStockCode(String code) {
        return code != null && code.trim().matches("^(00|30|60|68|83|87|92)\\d{4}$");
    }
}
