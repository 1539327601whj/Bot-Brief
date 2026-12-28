package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioAnalyticsRepository.TradeLogRow;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDisciplineRepository.CashflowLedgerRow;
import com.ai.daily.portfolio.PortfolioDisciplineRepository.HoldingPlanRow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 个人实盘交易纪律（买入逻辑、补仓跌幅台阶、冷静期守护）与出入金/分红/已实现盈亏账本服务（ADR-043）。
 */
@Slf4j
@Service
public class PortfolioDisciplineService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final BigDecimal DEFAULT_ADD_STEP_PCT = new BigDecimal("8.00");
    private static final int DEFAULT_COOL_DAYS = 5;
    private static final Set<String> ALLOWED_FLOW_TYPES = Set.of(
            PortfolioDisciplineRepository.FLOW_DEPOSIT,
            PortfolioDisciplineRepository.FLOW_WITHDRAW,
            PortfolioDisciplineRepository.FLOW_DIVIDEND,
            PortfolioDisciplineRepository.FLOW_REALIZED_PNL);

    public record UpsertHoldingPlanRequest(
            String rawCode,
            String name,
            String thesis,
            BigDecimal addStepPct,
            Integer minAddIntervalDays,
            BigDecimal maxWeightPct
    ) {}

    public record CreateCashflowRequest(
            String flowDate,
            String flowType,
            String rawCode,
            String name,
            BigDecimal amount,
            String note
    ) {}

    public record HoldingDisciplineItem(
            String rawCode,
            String name,
            String thesis,
            BigDecimal addStepPct,
            int minAddIntervalDays,
            BigDecimal maxWeightPct,
            String lastBuyDate,
            BigDecimal lastBuyPrice,
            Integer daysSinceLastBuy,
            BigDecimal dropFromLastBuyPct,
            boolean inCooldown,
            String cooldownNotice,
            String updatedAt
    ) {}

    public record CashflowItemView(
            Long id,
            String flowDate,
            String flowType,
            String flowTypeLabel,
            String rawCode,
            String name,
            BigDecimal amount,
            String note,
            String createdAt
    ) {}

    public record LedgerSummary(
            BigDecimal totalDeposit,
            BigDecimal totalWithdraw,
            BigDecimal netCashIn,
            BigDecimal totalDividend,
            BigDecimal totalRealizedPnl,
            BigDecimal currentUnrealizedPnl,
            BigDecimal trueTotalReturnYuan
    ) {}

    public record DisciplineDashboardView(
            List<HoldingDisciplineItem> plans,
            List<CashflowItemView> cashflows,
            LedgerSummary summary
    ) {}

    private final PortfolioDisciplineRepository repository;
    private final PortfolioService portfolioService;
    @Nullable
    private final PortfolioAnalyticsRepository analyticsRepository;
    private final Clock clock;

    @Autowired
    public PortfolioDisciplineService(
            PortfolioDisciplineRepository repository,
            PortfolioService portfolioService,
            @Nullable PortfolioAnalyticsRepository analyticsRepository) {
        this(repository, portfolioService, analyticsRepository, Clock.system(SHANGHAI));
    }

    PortfolioDisciplineService(
            PortfolioDisciplineRepository repository,
            PortfolioService portfolioService,
            @Nullable PortfolioAnalyticsRepository analyticsRepository,
            Clock clock) {
        this.repository = repository;
        this.portfolioService = portfolioService;
        this.analyticsRepository = analyticsRepository;
        this.clock = clock;
    }

    public DisciplineDashboardView getDashboard(Long userId, boolean demoMode) {
        LocalDate today = LocalDate.now(clock);
        if (demoMode) {
            return buildDemoDashboard(today);
        }
        PortfolioOverviewView overview = portfolioService.overview(userId);
        List<HoldingPlanRow> planRows = repository.listPlans(userId);
        List<CashflowLedgerRow> flowRows = repository.listCashflows(userId, 120);
        List<TradeLogRow> tradeLogs = analyticsRepository == null
                ? List.of() : analyticsRepository.listTradeLogs(userId, 120);
        return assembleDashboard(today, overview, planRows, flowRows, tradeLogs);
    }

    public DisciplineDashboardView upsertPlan(Long userId, UpsertHoldingPlanRequest req) {
        if (req == null || req.rawCode() == null || !req.rawCode().trim().matches("^[01345689]\\d{5}$")) {
            throw new IllegalArgumentException("请输入有效的 6 位证券代码");
        }
        String code = req.rawCode().trim();
        String name = req.name() == null ? null : trim(req.name(), 120);
        String thesis = req.thesis() == null ? null : trim(req.thesis(), 300);
        BigDecimal step = req.addStepPct() == null ? DEFAULT_ADD_STEP_PCT : req.addStepPct();
        if (step.doubleValue() < 1.0 || step.doubleValue() > 50.0) {
            throw new IllegalArgumentException("分批加仓跌幅台阶须在 1%–50% 之间");
        }
        int coolDays = req.minAddIntervalDays() == null ? DEFAULT_COOL_DAYS : req.minAddIntervalDays();
        if (coolDays < 0 || coolDays > 180) {
            throw new IllegalArgumentException("冷静期天数须在 0–180 天之间");
        }
        BigDecimal maxW = req.maxWeightPct();
        if (maxW != null && (maxW.doubleValue() < 1.0 || maxW.doubleValue() > 100.0)) {
            throw new IllegalArgumentException("单标的上限仓位须在 1%–100% 之间");
        }
        repository.upsertPlan(userId, code, name, thesis,
                step.setScale(2, RoundingMode.HALF_UP), coolDays,
                maxW == null ? null : maxW.setScale(2, RoundingMode.HALF_UP));
        return getDashboard(userId, false);
    }

    public DisciplineDashboardView addCashflow(Long userId, CreateCashflowRequest req) {
        if (req == null || req.flowType() == null) {
            throw new IllegalArgumentException("请选择账本记录类型");
        }
        String type = req.flowType().trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_FLOW_TYPES.contains(type)) {
            throw new IllegalArgumentException("不支持的账本类型：" + type);
        }
        if (req.amount() == null || req.amount().compareTo(BigDecimal.ZERO) == 0) {
            throw new IllegalArgumentException("请输入非零金额");
        }
        BigDecimal amount = req.amount().setScale(2, RoundingMode.HALF_UP);
        if (!PortfolioDisciplineRepository.FLOW_REALIZED_PNL.equals(type) && amount.signum() < 0) {
            amount = amount.abs();
        }
        LocalDate date;
        try {
            date = (req.flowDate() == null || req.flowDate().isBlank())
                    ? LocalDate.now(clock) : LocalDate.parse(req.flowDate().trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("发生日期格式无效，请使用 YYYY-MM-DD");
        }
        String rawCode = (req.rawCode() == null || req.rawCode().isBlank()) ? null : req.rawCode().trim();
        if (rawCode != null && !rawCode.matches("^[01345689]\\d{5}$")) {
            throw new IllegalArgumentException("关联代码须为 6 位数字或留空");
        }
        repository.insertCashflow(
                userId, date, type, rawCode,
                trim(req.name(), 120), amount, trim(req.note(), 255));
        return getDashboard(userId, false);
    }

    public DisciplineDashboardView deleteCashflow(Long userId, Long id) {
        if (id == null || id <= 0) {
            throw new IllegalArgumentException("账本记录 ID 无效");
        }
        repository.deleteCashflow(userId, id);
        return getDashboard(userId, false);
    }

    static DisciplineDashboardView assembleDashboard(
            LocalDate today,
            @Nullable PortfolioOverviewView overview,
            List<HoldingPlanRow> planRows,
            List<CashflowLedgerRow> flowRows,
            List<TradeLogRow> tradeLogs) {
        Map<String, HoldingPlanRow> planByCode = new LinkedHashMap<>();
        for (HoldingPlanRow p : planRows) planByCode.put(p.rawCode(), p);

        Map<String, HoldingView> holdingByCode = new LinkedHashMap<>();
        if (overview != null && overview.holdings() != null) {
            for (HoldingView h : overview.holdings()) holdingByCode.put(h.rawCode(), h);
        }

        // 提取每只标的最近一次买入（BUY_NEW / ADD）日期与参考价
        Map<String, TradeLogRow> latestBuyByCode = new LinkedHashMap<>();
        if (tradeLogs != null) {
            for (TradeLogRow t : tradeLogs) {
                if (t == null || t.rawCode() == null) continue;
                if ("BUY_NEW".equals(t.actionType()) || "ADD".equals(t.actionType())) {
                    latestBuyByCode.putIfAbsent(t.rawCode(), t);
                }
            }
        }

        // 为全部当前持仓 + 已配计划标的组装交易纪律状态与冷静期提示
        Map<String, String> allCodes = new LinkedHashMap<>();
        for (HoldingView h : holdingByCode.values()) allCodes.put(h.rawCode(), h.name());
        for (HoldingPlanRow p : planRows) allCodes.putIfAbsent(p.rawCode(), p.name() != null ? p.name() : p.rawCode());

        List<HoldingDisciplineItem> items = new ArrayList<>(allCodes.size());
        for (Map.Entry<String, String> e : allCodes.entrySet()) {
            String code = e.getKey();
            HoldingView h = holdingByCode.get(code);
            HoldingPlanRow plan = planByCode.get(code);
            TradeLogRow lastBuy = latestBuyByCode.get(code);

            BigDecimal stepPct = plan != null && plan.addStepPct() != null ? plan.addStepPct() : DEFAULT_ADD_STEP_PCT;
            int coolDays = plan != null ? plan.minAddIntervalDays() : DEFAULT_COOL_DAYS;
            BigDecimal maxW = plan != null ? plan.maxWeightPct() : null;

            String lastBuyDate = lastBuy != null && lastBuy.tradeDate() != null ? lastBuy.tradeDate().toString() : null;
            BigDecimal lastBuyPrice = lastBuy != null ? lastBuy.refPrice() : (h != null ? h.avgCost() : null);
            Integer daysSince = (lastBuy != null && lastBuy.tradeDate() != null)
                    ? (int) Math.max(0, ChronoUnit.DAYS.between(lastBuy.tradeDate(), today)) : null;

            BigDecimal livePrice = h != null ? h.livePrice() : null;
            BigDecimal dropPct = null;
            if (livePrice != null && livePrice.signum() > 0 && lastBuyPrice != null && lastBuyPrice.signum() > 0) {
                // 正数表示现价较上次买入回撤的百分比，负数表示已高于上次买入价
                dropPct = lastBuyPrice.subtract(livePrice)
                        .multiply(BigDecimal.valueOf(100))
                        .divide(lastBuyPrice, 2, RoundingMode.HALF_UP);
            }

            boolean coolViolated = daysSince != null && coolDays > 0 && daysSince < coolDays;
            boolean stepTooNarrow = dropPct != null && dropPct.compareTo(stepPct) < 0;
            boolean inCooldown = coolViolated || (lastBuy != null && stepTooNarrow);

            String notice;
            if (coolViolated) {
                notice = String.format("冷静期内：距上次买入仅 %d 天（设定至少间隔 %d 天），谨防密集成交消耗弹药。", daysSince, coolDays);
            } else if (lastBuy != null && dropPct != null && dropPct.signum() > 0 && stepTooNarrow) {
                notice = String.format("跌幅未达台阶：较上次买入回撤 %.1f%%（设定 ≥%.1f%% 才分批补仓）。",
                        dropPct.doubleValue(), stepPct.doubleValue());
            } else if (lastBuy != null && dropPct != null && dropPct.signum() <= 0) {
                notice = String.format("现价高于上次买入价（浮盈 %.1f%%），可按计划耐心持有或核对高位纪律。", Math.abs(dropPct.doubleValue()));
            } else if (dropPct != null && dropPct.compareTo(stepPct) >= 0) {
                notice = String.format("已满足补仓间隔台阶（回撤 %.1f%% ≥ %.1f%%），可结合基本面与现金水位从容评估。",
                        dropPct.doubleValue(), stepPct.doubleValue());
            } else {
                notice = "暂未录入买入流水，可按默认纪律（跌 ≥" + stepPct.stripTrailingZeros().toPlainString() + "% / 隔 " + coolDays + " 天）执行。";
            }

            items.add(new HoldingDisciplineItem(
                    code,
                    e.getValue(),
                    plan != null ? plan.thesis() : null,
                    stepPct,
                    coolDays,
                    maxW,
                    lastBuyDate,
                    lastBuyPrice,
                    daysSince,
                    dropPct,
                    inCooldown,
                    notice,
                    plan != null && plan.updatedAt() != null ? plan.updatedAt().format(DT_FMT) : null));
        }

        LedgerSummary summary = computeLedgerSummary(flowRows, overview != null ? overview.totalPnl() : BigDecimal.ZERO);
        List<CashflowItemView> cashflows = flowRows.stream().map(r -> new CashflowItemView(
                r.id(),
                r.flowDate() == null ? "" : r.flowDate().toString(),
                r.flowType(),
                labelOfFlowType(r.flowType()),
                r.rawCode(),
                r.name(),
                r.amount(),
                r.note(),
                r.createdAt() == null ? "" : r.createdAt().format(DT_FMT))).toList();

        return new DisciplineDashboardView(items, cashflows, summary);
    }

    public static LedgerSummary computeLedgerSummary(List<CashflowLedgerRow> flowRows, @Nullable BigDecimal currentUnrealizedPnl) {
        BigDecimal dep = BigDecimal.ZERO;
        BigDecimal wd = BigDecimal.ZERO;
        BigDecimal div = BigDecimal.ZERO;
        BigDecimal realized = BigDecimal.ZERO;
        if (flowRows != null) {
            for (CashflowLedgerRow r : flowRows) {
                if (r == null || r.amount() == null) continue;
                switch (r.flowType()) {
                    case PortfolioDisciplineRepository.FLOW_DEPOSIT -> dep = dep.add(r.amount().abs());
                    case PortfolioDisciplineRepository.FLOW_WITHDRAW -> wd = wd.add(r.amount().abs());
                    case PortfolioDisciplineRepository.FLOW_DIVIDEND -> div = div.add(r.amount().abs());
                    case PortfolioDisciplineRepository.FLOW_REALIZED_PNL -> realized = realized.add(r.amount());
                    default -> {}
                }
            }
        }
        BigDecimal unrealized = currentUnrealizedPnl == null ? BigDecimal.ZERO : currentUnrealizedPnl;
        BigDecimal trueTotal = unrealized.add(realized).add(div).setScale(2, RoundingMode.HALF_UP);
        return new LedgerSummary(
                dep.setScale(2, RoundingMode.HALF_UP),
                wd.setScale(2, RoundingMode.HALF_UP),
                dep.subtract(wd).setScale(2, RoundingMode.HALF_UP),
                div.setScale(2, RoundingMode.HALF_UP),
                realized.setScale(2, RoundingMode.HALF_UP),
                unrealized.setScale(2, RoundingMode.HALF_UP),
                trueTotal);
    }

    public static String labelOfFlowType(String type) {
        if (type == null) return "其他";
        return switch (type) {
            case PortfolioDisciplineRepository.FLOW_DEPOSIT -> "银证转入";
            case PortfolioDisciplineRepository.FLOW_WITHDRAW -> "银证转出";
            case PortfolioDisciplineRepository.FLOW_DIVIDEND -> "现金分红";
            case PortfolioDisciplineRepository.FLOW_REALIZED_PNL -> "已实现盈亏";
            default -> type;
        };
    }

    private static String trim(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        return s.length() > maxLen ? s.substring(0, maxLen) : s;
    }

    private DisciplineDashboardView buildDemoDashboard(LocalDate today) {
        return new DisciplineDashboardView(
                List.of(
                        new HoldingDisciplineItem("510300", "沪深300ETF", "核心宽基底仓：PE 分位低于 40% 分批积累，跌 8% 补一批",
                                new BigDecimal("8.00"), 5, new BigDecimal("30.00"),
                                today.minusDays(12).toString(), new BigDecimal("3.850"), 12, new BigDecimal("-4.20"),
                                false, "现价高于上次买入价（浮盈 4.2%），可按计划耐心持有或核对高位纪律。", today + " 09:00"),
                        new HoldingDisciplineItem("512890", "红利低波ETF", "防守高股息底仓：长期收取分红，单笔冷静期 7 天",
                                new BigDecimal("6.00"), 7, new BigDecimal("25.00"),
                                today.minusDays(2).toString(), new BigDecimal("1.110"), 2, new BigDecimal("1.80"),
                                true, "冷静期内：距上次买入仅 2 天（设定至少间隔 7 天），谨防密集成交消耗弹药。", today + " 09:00")),
                List.of(
                        new CashflowItemView(1L, today.minusDays(30).toString(), "DEPOSIT", "银证转入", null, "初始资金转入",
                                new BigDecimal("100000.00"), "示例入金记录", today.minusDays(30) + " 09:30"),
                        new CashflowItemView(2L, today.minusDays(10).toString(), "DIVIDEND", "现金分红", "512890", "红利低波ETF",
                                new BigDecimal("620.00"), "季度现金分红到账", today.minusDays(10) + " 16:00"),
                        new CashflowItemView(3L, today.minusDays(4).toString(), "REALIZED_PNL", "已实现盈亏", "518880", "黄金ETF",
                                new BigDecimal("1850.00"), "阶段止盈兑现部分波段", today.minusDays(4) + " 15:05")),
                new LedgerSummary(
                        new BigDecimal("100000.00"), BigDecimal.ZERO.setScale(2), new BigDecimal("100000.00"),
                        new BigDecimal("620.00"), new BigDecimal("1850.00"), new BigDecimal("4250.00"),
                        new BigDecimal("6720.00")));
    }
}
