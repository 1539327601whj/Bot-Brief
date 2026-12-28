package com.ai.daily.portfolio;

import com.ai.daily.config.PortfolioDisciplineSchemaRepair;
import com.ai.daily.portfolio.PortfolioAnalyticsRepository.TradeLogRow;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDisciplineRepository.CashflowLedgerRow;
import com.ai.daily.portfolio.PortfolioDisciplineRepository.HoldingPlanRow;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PortfolioDisciplineServiceTest {

    @Test
    void detectsCooldownViolationAndCalculatesTrueTotalReturnWithRealizedAndDividends() {
        LocalDate today = LocalDate.of(2026, 12, 28);
        LocalDateTime now = today.atTime(15, 0);

        HoldingView h1 = new HoldingView(1L, "ETF:510300", "510300", "ETF", "SH", "沪深300ETF", "csi300", "宽基",
                1000L, 1000L, new BigDecimal("4.000"), new BigDecimal("4000"), new BigDecimal("3.920"),
                new BigDecimal("3.950"), new BigDecimal("-0.76"), null, null,
                new BigDecimal("3920"), new BigDecimal("-80"), new BigDecimal("-2.00"), new BigDecimal("-30"),
                new BigDecimal("50"), "MANUAL", null, null, null);
        PortfolioOverviewView ov = new PortfolioOverviewView(false, false, null, new BigDecimal("10000"),
                new BigDecimal("3920"), new BigDecimal("4000"), new BigDecimal("6080"), new BigDecimal("39.2"),
                new BigDecimal("-80"), new BigDecimal("-2.00"), new BigDecimal("-30"), new BigDecimal("-0.30"),
                1, 1, "腾讯", "2026-12-28 15:00", null, List.of(), List.of(), List.of(h1), List.of(), List.of(), null, null);

        HoldingPlanRow plan = new HoldingPlanRow(1L, 1L, "510300", "沪深300ETF", "核心宽基底仓",
                new BigDecimal("8.00"), 5, new BigDecimal("30.00"), now);
        TradeLogRow recentAdd = new TradeLogRow(1L, 1L, today.minusDays(2), "ETF:510300", "510300", "ETF", "沪深300ETF",
                "ADD", 500L, 500L, 1000L, new BigDecimal("4.000"), new BigDecimal("2000"),
                new BigDecimal("4.000"), new BigDecimal("4.000"), "MANUAL", "加仓", now.minusDays(2));

        List<CashflowLedgerRow> flows = List.of(
                new CashflowLedgerRow(1L, 1L, today.minusDays(30), "DEPOSIT", null, "转入", new BigDecimal("50000"), null, now),
                new CashflowLedgerRow(2L, 1L, today.minusDays(10), "DIVIDEND", "512890", "红利低波ETF", new BigDecimal("500"), "分红", now),
                new CashflowLedgerRow(3L, 1L, today.minusDays(5), "REALIZED_PNL", "518880", "黄金ETF", new BigDecimal("1200"), "止盈", now)
        );

        var dash = PortfolioDisciplineService.assembleDashboard(today, ov, List.of(plan), flows, List.of(recentAdd));
        assertThat(dash.plans()).hasSize(1);
        assertThat(dash.plans().get(0).inCooldown()).isTrue();
        assertThat(dash.plans().get(0).cooldownNotice()).contains("冷静期内");
        // 真实综合收益 = 当前浮亏(-80) + 已实现(+1200) + 分红(+500) = +1620.00
        assertThat(dash.summary().trueTotalReturnYuan()).isEqualByComparingTo("1620.00");
        assertThat(dash.summary().netCashIn()).isEqualByComparingTo("50000.00");

        assertThat(PortfolioDisciplineSchemaRepair.requiredTables())
                .containsExactly("user_portfolio_holding_plan", "user_portfolio_cashflow_ledger");
        assertThat(PortfolioDisciplineSchemaRepair.missingTables(List.of("user_portfolio_holding_plan")))
                .containsExactly("user_portfolio_cashflow_ledger");
    }
}
