package com.ai.daily.dto;

import lombok.Data;

import java.math.BigDecimal;

@Data
public class ShopTodayMetricsDTO {
    private BigDecimal salesAmount;
    private Integer orderCount;
    private Integer buyerCount;
    private BigDecimal averageOrderValue;
    /** 较前一日销售额变化率（%）；前一日缺数据或前一日为 0 且当日有销售时为 null，避免失真 +100%。 */
    private BigDecimal salesChangeRate;
    /** 较前一日订单数变化率（%）；前一日缺数据或前一日为 0 且当日有订单时为 null。 */
    private BigDecimal orderChangeRate;
    /** 销售额环比状态：COMPARABLE / MISSING_PREVIOUS / PREVIOUS_ZERO / MISSING_CURRENT */
    private String salesCompareStatus;
    /** 订单数环比状态：COMPARABLE / MISSING_PREVIOUS / PREVIOUS_ZERO / MISSING_CURRENT */
    private String orderCompareStatus;
    /** 前一日是否存在真实导入/落库记录（区分「缺数据」与「真实零销售」）。 */
    private Boolean previousDayHasData;
    private BigDecimal previousSalesAmount;
    private Integer previousOrderCount;
    private Integer repeatCustomerCount;
}
