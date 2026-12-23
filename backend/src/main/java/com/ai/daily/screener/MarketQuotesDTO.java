package com.ai.daily.screener;

import java.math.BigDecimal;
import java.util.List;

/**
 * 「市场行情（/market-quotes）」与全站通用 K 线终端前后端数据契约（ADR-040）。
 */
public final class MarketQuotesDTO {

    private MarketQuotesDTO() {}

    public record QuoteListItem(
            String code,
            String name,
            String assetType,          // INDEX / ETF / STOCK / GLOBAL
            String groupTag,
            String market,
            BigDecimal price,
            BigDecimal pctChange,
            BigDecimal amountYi,
            BigDecimal marketCapYi,
            BigDecimal premiumRatePct,
            String quoteTime,
            int priceScale
    ) {}

    public record MarketQuotesBoardView(
            String updatedAt,
            List<QuoteListItem> indices,
            List<QuoteListItem> etfs,
            List<QuoteListItem> stocks,
            List<QuoteListItem> global
    ) {}

    public record QuoteSearchHit(
            String code,
            String name,
            String assetType,          // INDEX / ETF / STOCK / GLOBAL
            String tag,
            String market
    ) {}
}
