package com.ai.daily.screener;

import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.screener.ScreenerAiCompareService.CompareCandidate;
import com.ai.daily.screener.ScreenerAiCompareService.CompareRequest;
import com.ai.daily.screener.ScreenerAiCompareService.CompareResponse;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「低估精选」一键前 8 只横向排雷对比服务单测（ADR-029）。
 */
class ScreenerAiCompareServiceTest {

    @Test
    void ruleFallback_capsAt8_flagsFinancialRisks_andZeroBannedWords() {
        ScreenerAiCompareService svc = new ScreenerAiCompareService(null, null, 15_000);
        List<CompareCandidate> input = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            boolean risky = (i == 2);
            input.add(new CompareCandidate(
                    String.format("60000%d", i),
                    "示例公司" + i,
                    i % 2 == 0 ? "电力设备" : "医药生物",
                    i <= 5 ? "STEADY" : "GROWTH",
                    18.5 + i,
                    12.0 + i,
                    1.8,
                    22.0,
                    19.0,
                    15.5,
                    11.2,
                    14.8,
                    risky ? 68.5 : 35.0,
                    3.2,
                    78.0,
                    "质优低估",
                    9.5,
                    risky ? -4.2 : 11.3,
                    risky ? 0.45 : 1.15,
                    risky ? 22.0 : 2.1,
                    12.0,
                    List.of("ROE连续三年高于15%"),
                    risky ? List.of("商誉占净资产偏高") : List.of()
            ));
        }

        CompareResponse resp = svc.compareTopCandidates(new CompareRequest("测试前8只", input), true);
        assertEquals(8, resp.candidateCount(), "单次横向排雷上限必须截断为 8 只");
        assertFalse(resp.aiGenerated());
        assertEquals(8, resp.briefs().size());

        // 第 2 只触发现金流/商誉/负债率/3年净利CAGR多条风险红旗
        var riskyBrief = resp.briefs().get(1);
        assertFalse(riskyBrief.redFlags().isEmpty());
        assertTrue(riskyBrief.redFlags().stream().anyMatch(f -> f.contains("现金流偏弱")));
        assertTrue(riskyBrief.redFlags().stream().anyMatch(f -> f.contains("商誉")));

        // 第 1 只应健康无红旗
        assertTrue(resp.briefs().get(0).redFlags().isEmpty());

        assertFalse(NewsRadarRuleEngine.containsBannedAdviceWord(resp.markdown()),
                "横向排雷报告不得出现违规投资承诺词");
        assertTrue(resp.disclaimer().contains("免责声明"));
    }
}
