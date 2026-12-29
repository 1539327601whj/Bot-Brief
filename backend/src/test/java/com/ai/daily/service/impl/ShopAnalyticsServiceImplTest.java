package com.ai.daily.service.impl;

import com.ai.daily.dto.ShopOverviewDTO;
import com.ai.daily.entity.ShopSalesDaily;
import com.ai.daily.entity.ShopStore;
import com.ai.daily.mapper.ShopAiReportMapper;
import com.ai.daily.mapper.ShopCustomerSummaryMapper;
import com.ai.daily.mapper.ShopProductMapper;
import com.ai.daily.mapper.ShopProductSalesDailyMapper;
import com.ai.daily.mapper.ShopSalesDailyMapper;
import com.ai.daily.service.ShopStoreService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ShopAnalyticsServiceImplTest {

    private ShopStoreService stores;
    private ShopSalesDailyMapper sales;
    private ShopProductMapper products;
    private ShopProductSalesDailyMapper productSales;
    private ShopAiReportMapper reports;
    private ShopAnalyticsServiceImpl service;

    @BeforeEach
    void setUp() {
        stores = mock(ShopStoreService.class);
        sales = mock(ShopSalesDailyMapper.class);
        products = mock(ShopProductMapper.class);
        productSales = mock(ShopProductSalesDailyMapper.class);
        reports = mock(ShopAiReportMapper.class);
        service = new ShopAnalyticsServiceImpl(
                stores,
                products,
                sales,
                productSales,
                mock(ShopCustomerSummaryMapper.class),
                reports,
                new ObjectMapper());
        ShopStore store = new ShopStore();
        store.setId(3L);
        store.setUserId(7L);
        when(stores.getForUser(7L, 3L)).thenReturn(store);
        when(products.selectList(any())).thenReturn(List.of());
        when(productSales.selectList(any())).thenReturn(List.of());
    }

    @Test
    void overviewUsesLatestSalesDayInsteadOfPretendingItIsToday() {
        LocalDate latestDay = LocalDate.now().minusDays(2);
        ShopSalesDaily row = new ShopSalesDaily();
        row.setStatDate(latestDay);
        row.setSalesAmount(new BigDecimal("10748.00"));
        row.setOrderCount(86);
        row.setBuyerCount(80);
        when(sales.selectOne(any())).thenReturn(row);
        when(sales.selectList(any())).thenReturn(List.of(row));

        ShopOverviewDTO overview = service.getOverview(7L, 3L, 7);

        assertThat(overview.getAnalysisDate()).isEqualTo(latestDay);
        assertThat(overview.getAnalysisDate()).isNotEqualTo(LocalDate.now());
        assertThat(overview.getToday().getSalesAmount()).isEqualByComparingTo("10748.00");
        assertThat(overview.getRequestedRange()).isEqualTo(7);
    }

    @Test
    void overviewWithoutSalesDoesNotInventABusyDay() {
        when(sales.selectOne(any())).thenReturn(null);
        when(sales.selectList(any())).thenReturn(List.of());

        ShopOverviewDTO overview = service.getOverview(7L, 3L, 7);

        assertThat(overview.getEffectiveDays()).isZero();
        assertThat(overview.getToday().getOrderCount()).isZero();
        assertThat(overview.getToday().getSalesAmount()).isEqualByComparingTo("0");
    }

    @Test
    void generateDemoDataRefusesToOverwriteExistingSales() {
        when(sales.selectCount(any())).thenReturn(4L);

        assertThatThrownBy(() -> service.generateDemoData(7L, 3L, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("已有经营数据");
        verify(products, never()).insert(any());
        verify(sales, never()).insert(any());
    }

    @Test
    void generateAiReportWithoutSalesDoesNotWriteAFakeDaily() {
        when(sales.selectOne(any())).thenReturn(null);
        when(sales.selectList(any())).thenReturn(List.of());

        assertThatThrownBy(() -> service.generateAiReport(7L, 3L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("没有可分析的销售日");
        verify(reports, never()).insert(any());
        verify(reports, never()).updateById(any());
    }

    @Test
    void missingPreviousDayMarksIncomparableAndPreservesTrendGapsInsteadOfFake100Pct() {
        LocalDate latestDay = LocalDate.of(2026, 12, 29);
        ShopSalesDaily todayRow = salesRow(latestDay, "5000.00", 40, 35);
        ShopSalesDaily threeDaysAgo = salesRow(latestDay.minusDays(3), "4200.00", 30, 28);
        when(sales.selectOne(any())).thenReturn(todayRow);
        when(sales.selectList(any())).thenReturn(List.of(threeDaysAgo, todayRow));

        ShopOverviewDTO overview = service.getOverview(7L, 3L, 7);

        // 昨日（12-28）缺数据：不得伪造 +100% 增长
        assertThat(overview.getToday().getPreviousDayHasData()).isFalse();
        assertThat(overview.getToday().getSalesCompareStatus()).isEqualTo("MISSING_PREVIOUS");
        assertThat(overview.getToday().getOrderCompareStatus()).isEqualTo("MISSING_PREVIOUS");
        assertThat(overview.getToday().getSalesChangeRate()).isNull();
        assertThat(overview.getToday().getOrderChangeRate()).isNull();
        assertThat(overview.getToday().getPreviousSalesAmount()).isNull();
        assertThat(overview.getToday().getPreviousOrderCount()).isNull();

        // 趋势图保留缺失日缺口（hasData=false, salesAmount=null），不补 0 伪装零销售
        assertThat(overview.getSalesTrend()).hasSize(7);
        long presentDays = overview.getSalesTrend().stream().filter(d -> Boolean.TRUE.equals(d.getHasData())).count();
        long missingDays = overview.getSalesTrend().stream().filter(d -> Boolean.FALSE.equals(d.getHasData())).count();
        assertThat(presentDays).isEqualTo(2);
        assertThat(missingDays).isEqualTo(5);
        assertThat(overview.getSalesTrend().stream()
                .filter(d -> Boolean.FALSE.equals(d.getHasData()))
                .allMatch(d -> d.getSalesAmount() == null && d.getOrderCount() == null)).isTrue();
    }

    @Test
    void genuineZeroPreviousDayDistinguishesZeroToPositiveVsZeroToZero() {
        LocalDate latestDay = LocalDate.of(2026, 12, 29);
        ShopSalesDaily yesterdayZero = salesRow(latestDay.minusDays(1), "0.00", 0, 0);
        ShopSalesDaily todayPositive = salesRow(latestDay, "1200.00", 12, 10);
        when(sales.selectOne(any())).thenReturn(todayPositive);
        when(sales.selectList(any())).thenReturn(List.of(yesterdayZero, todayPositive));

        ShopOverviewDTO overview = service.getOverview(7L, 3L, 7);

        assertThat(overview.getToday().getPreviousDayHasData()).isTrue();
        assertThat(overview.getToday().getPreviousSalesAmount()).isEqualByComparingTo("0.00");
        assertThat(overview.getToday().getPreviousOrderCount()).isEqualTo(0);
        assertThat(overview.getToday().getSalesCompareStatus()).isEqualTo("PREVIOUS_ZERO");
        assertThat(overview.getToday().getOrderCompareStatus()).isEqualTo("PREVIOUS_ZERO");
        assertThat(overview.getToday().getSalesChangeRate()).isNull();
        assertThat(overview.getToday().getOrderChangeRate()).isNull();

        // 昨日真实 0 销售在趋势图中保留 hasData=true 与 0.00
        var yesterdayPoint = overview.getSalesTrend().stream()
                .filter(d -> d.getDate().equals(latestDay.minusDays(1)))
                .findFirst().orElseThrow();
        assertThat(yesterdayPoint.getHasData()).isTrue();
        assertThat(yesterdayPoint.getSalesAmount()).isEqualByComparingTo("0.00");

        // 昨日 0 -> 今日 0 为可比 0.00%
        ShopSalesDaily todayZero = salesRow(latestDay, "0.00", 0, 0);
        when(sales.selectOne(any())).thenReturn(todayZero);
        when(sales.selectList(any())).thenReturn(List.of(yesterdayZero, todayZero));
        ShopOverviewDTO flatOverview = service.getOverview(7L, 3L, 7);
        assertThat(flatOverview.getToday().getSalesCompareStatus()).isEqualTo("COMPARABLE");
        assertThat(flatOverview.getToday().getSalesChangeRate()).isEqualByComparingTo("0.00");
    }

    @Test
    void normalPreviousDayComputesExactPercentageChange() {
        LocalDate latestDay = LocalDate.of(2026, 12, 29);
        ShopSalesDaily yesterday = salesRow(latestDay.minusDays(1), "2000.00", 20, 18);
        ShopSalesDaily today = salesRow(latestDay, "2500.00", 15, 14);
        when(sales.selectOne(any())).thenReturn(today);
        when(sales.selectList(any())).thenReturn(List.of(yesterday, today));

        ShopOverviewDTO overview = service.getOverview(7L, 3L, 7);

        assertThat(overview.getToday().getPreviousDayHasData()).isTrue();
        assertThat(overview.getToday().getSalesCompareStatus()).isEqualTo("COMPARABLE");
        assertThat(overview.getToday().getSalesChangeRate()).isEqualByComparingTo("25.00");
        assertThat(overview.getToday().getOrderCompareStatus()).isEqualTo("COMPARABLE");
        assertThat(overview.getToday().getOrderChangeRate()).isEqualByComparingTo("-25.00");
    }

    private static ShopSalesDaily salesRow(LocalDate date, String amount, int orders, int buyers) {
        ShopSalesDaily row = new ShopSalesDaily();
        row.setStatDate(date);
        row.setSalesAmount(new BigDecimal(amount));
        row.setOrderCount(orders);
        row.setBuyerCount(buyers);
        return row;
    }
}
