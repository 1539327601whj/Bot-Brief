package com.ai.daily.screener;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class IndustryMomentumRulesTest {

    private static final List<String> BANNED_WORDS = List.of(
            "买入", "卖出", "加仓", "减仓", "建议持仓", "目标价", "必涨"
    );

    @Test
    void classifiesExpandingAndContractionIndustriesAndComputesShareDelta() {
        List<StockRow> current = new ArrayList<>();
        // 扩张行业：4 只高 ROE 双增长样本
        for (int i = 1; i <= 4; i++) {
            current.add(stock("30000" + i, "光模块" + i, "通信设备",
                    800, 18.0, 22.0, 28.0, 24.0, 12.0, 25.0));
        }
        // 收缩行业：4 只营收净利双降样本
        for (int i = 1; i <= 4; i++) {
            current.add(stock("60010" + i, "传统建材" + i, "水泥建材",
                    200, 3.0, -11.0, -24.0, 14.0, -8.0, -18.0));
        }
        // 小样本行业（仅 2 只，应被门槛过滤）
        current.add(stock("002001", "小众A", "其他轻工", 100, 10, 5, 5, 15, 1, 2));
        current.add(stock("002002", "小众B", "其他轻工", 100, 10, 5, 5, 15, 1, 2));

        List<StockRow> baseline = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            baseline.add(stock("30000" + i, "光模块" + i, "通信设备",
                    500, 15.0, 18.0, 20.0, 20.0, 5.0, 10.0));
            baseline.add(stock("60010" + i, "传统建材" + i, "水泥建材",
                    500, 5.0, -5.0, -10.0, 15.0, -4.0, -10.0));
        }

        IndustryMomentumRules.RadarView view = IndustryMomentumRules.evaluate(
                LocalDate.of(2026, 12, 7), current,
                LocalDate.of(2026, 10, 30), baseline);

        assertThat(view.industryCount()).isEqualTo(2);
        assertThat(view.expandingCount()).isEqualTo(1);
        assertThat(view.contractionCount()).isEqualTo(1);
        assertThat(view.contractionIndustries()).containsExactly("水泥建材");

        IndustryMomentumRules.IndustryRow top = view.industries().get(0);
        assertThat(top.industry()).isEqualTo("通信设备");
        assertThat(top.stage()).isEqualTo(IndustryMomentumRules.STAGE_EXPANDING);
        assertThat(top.marketCapSharePct()).isEqualByComparingTo("80.00");
        assertThat(top.marketCapShareDeltaPct()).isEqualByComparingTo("30.00");

        IndustryMomentumRules.IndustryRow tail = view.industries().get(1);
        assertThat(tail.industry()).isEqualTo("水泥建材");
        assertThat(tail.stage()).isEqualTo(IndustryMomentumRules.STAGE_CONTRACTION);
        assertThat(tail.marketCapShareDeltaPct()).isEqualByComparingTo("-30.00");

        // 禁止词硬扫描断言（章程 §1）
        String allText = view.disclaimer() + " "
                + view.industries().stream()
                .map(r -> r.stageLabel() + " " + r.factNote())
                .reduce("", String::concat);
        for (String banned : BANNED_WORDS) {
            assertThat(allText).doesNotContain(banned);
        }
    }

    private static StockRow stock(
            String code, String name, String industry,
            double capYi, double roe, double revG, double profG,
            double pe, double chg60, double ytd) {
        StockRow r = new StockRow();
        r.setCode(code);
        r.setName(name);
        r.setIndustry(industry);
        r.setEtf(false);
        r.setTotalMarketCap(BigDecimal.valueOf(capYi * 1e8));
        r.setRoe(BigDecimal.valueOf(roe));
        r.setRevenueGrowth(BigDecimal.valueOf(revG));
        r.setProfitGrowth(BigDecimal.valueOf(profG));
        r.setPeTtm(BigDecimal.valueOf(pe));
        r.setChange60d(BigDecimal.valueOf(chg60));
        r.setYtdChange(BigDecimal.valueOf(ytd));
        return r;
    }
}
