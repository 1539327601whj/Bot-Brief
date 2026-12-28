package com.ai.daily.backtest;

import com.ai.daily.backtest.BacktestRepository.StrategyRow;
import com.ai.daily.backtest.StrategyBacktestDTO.PaperTradingStateView;
import com.ai.daily.newsradar.NewsRadarRuleEngine;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 策略回测二期（模拟盘信号解析与合规推送文本）纯函数单测（ADR-029）。
 */
class PaperTradingServiceTest {

    @Test
    void buildPaperState_detectsPendingSignalAndFormatsCompliantMarkdown() {
        StrategyRow row = new StrategyRow(
                10L, 1L, "多ETF动量轮动", "测试", "PYTHON_CODE", "", "sha",
                "[\"510300\",\"518880\"]", "510300", "{}", "{}", "PAPER_ACTIVE",
                null, null, true, null, null, LocalDate.of(2026, 12, 11),
                LocalDateTime.of(2026, 12, 1, 10, 0), LocalDateTime.of(2026, 12, 11, 15, 30)
        );

        Map<String, Object> report = Map.of(
                "endDate", "2026-12-12",
                "finalPositions", List.of(Map.of(
                        "code", "518880",
                        "name", "黄金ETF",
                        "weight", 0.985,
                        "shares", 12000,
                        "market_value", 98500.0,
                        "unrealized_pnl_pct", 0.064
                )),
                "pendingSignals", List.of(Map.of(
                        "kind", "ORDER_TARGET_PERCENT",
                        "code", "510300",
                        "name", "沪深300ETF",
                        "value", 0.95,
                        "signalDate", "2026-12-12",
                        "reason", "20日动量反超黄金且站上MA60"
                )),
                "trades", List.of()
        );
        Map<String, Object> metrics = Map.of(
                "totalReturnPct", 12.45,
                "maxDrawdownPct", 4.32
        );

        PaperTradingStateView view = PaperTradingService.buildPaperStateFromReport(
                row, report, metrics, LocalDateTime.of(2026, 12, 12, 15, 25), null);

        assertTrue(view.hasActionSignal(), "存在 pendingSignals 时必须识别为触发调仓信号");
        assertEquals("2026-12-12", view.lastSignalDate());
        assertEquals(1, view.targetPositions().size());
        assertEquals(98.5, view.targetPositions().get(0).weightPct(), 0.01);
        assertEquals(1, view.recentSignals().size());
        assertTrue(view.signalHeadline().contains("510300"));

        String md = PaperTradingService.buildPushMarkdown(view);
        assertTrue(md.contains("多ETF动量轮动"));
        assertTrue(md.contains("510300"));
        assertFalse(NewsRadarRuleEngine.containsBannedAdviceWord(md), "模拟盘推送文案不得含任何违规承诺词");
    }

    @Test
    void buildPaperState_detectsHoldingsDriftFromPreviousSnapshot() {
        StrategyRow row = new StrategyRow(
                11L, 1L, "红利趋势策略", "测试", "PYTHON_CODE", "", "sha",
                "[\"512890\"]", "510300", "{}", "{}", "PAPER_ACTIVE",
                null, null, true, null, null, null,
                LocalDateTime.of(2026, 12, 1, 10, 0), LocalDateTime.of(2026, 12, 11, 15, 30)
        );
        String prevJson = "{\"targetPositions\":[{\"code\":\"512890\",\"weightPct\":95.0}]}";
        Map<String, Object> report = Map.of(
                "endDate", "2026-12-12",
                "finalPositions", List.of(),
                "pendingSignals", List.of(),
                "trades", List.of()
        );
        PaperTradingStateView view = PaperTradingService.buildPaperStateFromReport(
                row, report, Map.of("totalReturnPct", 3.1, "maxDrawdownPct", 2.0),
                LocalDateTime.of(2026, 12, 12, 15, 25), prevJson);

        assertTrue(view.hasActionSignal(), "目标持仓从满仓切为空仓应识别为仓位变动信号");
        assertTrue(view.targetPositions().isEmpty());
    }

    @Test
    void buildPaperState_supportsEngineRealSignalEnumsAndLargePnlPct() {
        StrategyRow row = new StrategyRow(
                12L, 1L, "科技长持策略", "测试", "PYTHON_CODE", "", "sha",
                "[\"512480\",\"513100\"]", "510300", "{}", "{}", "PAPER_ACTIVE",
                null, null, true, null, null, LocalDate.of(2026, 12, 11),
                LocalDateTime.of(2026, 12, 1, 10, 0), LocalDateTime.of(2026, 12, 11, 15, 30)
        );
        Map<String, Object> report = Map.of(
                "endDate", "2026-12-12",
                "finalPositions", List.of(Map.of(
                        "code", "513100",
                        "name", "纳指ETF",
                        "weight", 0.98,
                        "shares", 10000,
                        "market_value", 350000.0,
                        "unrealized_pnl_pct", 2.5
                )),
                "pendingSignals", List.of(
                        Map.of("kind", "TARGET_WEIGHT", "code", "512480", "name", "半导体ETF", "value", 0.6, "signalDate", "2026-12-12", "reason", "动量轮动"),
                        Map.of("kind", "CLOSE", "code", "513100", "name", "纳指ETF", "value", 0.0, "signalDate", "2026-12-12", "reason", "跌破止损线")
                ),
                "trades", List.of()
        );
        PaperTradingStateView view = PaperTradingService.buildPaperStateFromReport(
                row, report, Map.of("totalReturnPct", 250.0, "maxDrawdownPct", 12.0),
                LocalDateTime.of(2026, 12, 12, 15, 48), null);

        assertEquals(250.0, view.targetPositions().get(0).unrealizedPnlPct(), 0.01);
        assertEquals(2, view.recentSignals().size());
        assertEquals("次日目标调仓", view.recentSignals().get(0).action());
        assertEquals("目标仓位 60.0%", view.recentSignals().get(0).targetInfo());
        assertEquals("次日计划清仓", view.recentSignals().get(1).action());
        assertEquals("目标仓位 0%（清仓）", view.recentSignals().get(1).targetInfo());
    }
}
