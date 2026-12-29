package com.ai.daily.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

@Data
public class ShopSalesTrendDTO {
    private LocalDate date;
    /** 当日是否有真实数据记录；false 表示数据缺口，不按零销售伪造。 */
    private Boolean hasData;
    private BigDecimal salesAmount;
    private Integer orderCount;
    private Integer buyerCount;
}
