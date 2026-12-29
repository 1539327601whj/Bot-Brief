package com.ai.daily.service.impl;

import com.ai.daily.dto.*;
import com.ai.daily.entity.*;
import com.ai.daily.mapper.*;
import com.ai.daily.service.ShopAnalyticsService;
import com.ai.daily.service.ShopStoreService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ShopAnalyticsServiceImpl implements ShopAnalyticsService {

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    private final ShopStoreService shopStoreService;
    private final ShopProductMapper productMapper;
    private final ShopSalesDailyMapper salesDailyMapper;
    private final ShopProductSalesDailyMapper productSalesDailyMapper;
    private final ShopCustomerSummaryMapper customerSummaryMapper;
    private final ShopAiReportMapper aiReportMapper;
    private final ObjectMapper objectMapper;

    @Override
    @Transactional
    public void generateDemoData(Long userId, Long storeId, boolean overwrite) {
        ShopStore store = requireStore(userId, storeId);
        Long existingDays = salesDailyMapper.selectCount(new LambdaQueryWrapper<ShopSalesDaily>()
                .eq(ShopSalesDaily::getUserId, userId)
                .eq(ShopSalesDaily::getStoreId, store.getId()));
        if ((existingDays == null ? 0L : existingDays) > 0 && !overwrite) {
            throw new IllegalArgumentException("该店铺已有经营数据，生成演示数据会覆盖近 30 日记录");
        }
        List<ShopProduct> products = ensureDemoProducts(userId, store);
        LocalDate today = LocalDate.now();

        for (int i = 29; i >= 0; i--) {
            LocalDate date = today.minusDays(i);
            BigDecimal totalSales = ZERO;
            int totalOrders = 0;
            int totalBuyers = 0;

            for (int p = 0; p < products.size(); p++) {
                ShopProduct product = products.get(p);
                int sold = demoQuantity(p, i);
                BigDecimal sales = product.getPrice().multiply(BigDecimal.valueOf(sold)).setScale(2, RoundingMode.HALF_UP);
                int orders = Math.max(0, sold - (sold / 5));
                int stock = Math.max(0, product.getStock() - sold + i * (p % 3));

                upsertProductSales(userId, store.getId(), product.getId(), date, sales, orders, sold, stock);
                totalSales = totalSales.add(sales);
                totalOrders += orders;
                totalBuyers += Math.max(0, orders - (orders / 8));
            }

            upsertSalesDaily(userId, store.getId(), date, totalSales, totalOrders, totalBuyers);
            upsertCustomerSummary(userId, store.getId(), date, totalSales, totalOrders, i);
        }
    }

    @Override
    public ShopOverviewDTO getOverview(Long userId, Long storeId, int range) {
        ShopStore store = requireStore(userId, storeId);
        int safeRange = range == 30 ? 30 : 7;
        LocalDate analysisDate = findAnalysisDate(userId, store.getId());
        LocalDate startDate = analysisDate.minusDays(safeRange - 1L);

        List<ShopSalesDaily> sales = salesDailyMapper.selectList(new LambdaQueryWrapper<ShopSalesDaily>()
                .eq(ShopSalesDaily::getUserId, userId)
                .eq(ShopSalesDaily::getStoreId, store.getId())
                .ge(ShopSalesDaily::getStatDate, startDate)
                .le(ShopSalesDaily::getStatDate, analysisDate)
                .orderByAsc(ShopSalesDaily::getStatDate));
        List<ShopProduct> products = productMapper.selectList(new LambdaQueryWrapper<ShopProduct>()
                .eq(ShopProduct::getUserId, userId)
                .eq(ShopProduct::getStoreId, store.getId()));
        List<ShopProductSalesDaily> productSales = productSalesDailyMapper.selectList(new LambdaQueryWrapper<ShopProductSalesDaily>()
                .eq(ShopProductSalesDaily::getUserId, userId)
                .eq(ShopProductSalesDaily::getStoreId, store.getId())
                .ge(ShopProductSalesDaily::getStatDate, startDate)
                .le(ShopProductSalesDaily::getStatDate, analysisDate));
        ShopCustomerSummary customer = customerSummaryMapper.selectOne(new LambdaQueryWrapper<ShopCustomerSummary>()
                .eq(ShopCustomerSummary::getUserId, userId)
                .eq(ShopCustomerSummary::getStoreId, store.getId())
                .eq(ShopCustomerSummary::getStatDate, analysisDate)
                .last("LIMIT 1"));

        int effectiveDays = (int) sales.stream().map(ShopSalesDaily::getStatDate).distinct().count();
        List<ShopProductRankDTO> hotProducts = buildHotProducts(products, productSales);
        List<ShopProductRankDTO> slowProducts = buildSlowProducts(products, productSales, safeRange);
        List<ShopReplenishmentSuggestionDTO> replenishment = buildReplenishment(products, productSales, analysisDate);
        ShopCustomerProfileDTO customerProfile = buildCustomerProfile(customer);

        ShopOverviewDTO dto = new ShopOverviewDTO();
        dto.setAnalysisDate(analysisDate);
        dto.setRequestedRange(safeRange);
        dto.setEffectiveDays(effectiveDays);
        dto.setToday(buildTodayMetrics(sales, customerProfile, analysisDate));
        dto.setHotProducts(hotProducts);
        dto.setSlowProducts(slowProducts);
        dto.setCustomers(customerProfile);
        dto.setSalesTrend(buildSalesTrend(sales, startDate, analysisDate));
        dto.setReplenishmentSuggestions(replenishment);
        dto.setActivitySuggestions(buildActivitySuggestions(dto.getToday(), hotProducts, slowProducts, replenishment, safeRange));
        dto.setAiReport(getLatestAiReport(userId, store.getId()));
        return dto;
    }

    @Override
    public ShopAiReportDTO generateAiReport(Long userId, Long storeId) {
        ShopStore store = requireStore(userId, storeId);
        ShopOverviewDTO overview = getOverview(userId, store.getId(), 7);
        if (overview.getEffectiveDays() == null || overview.getEffectiveDays() <= 0) {
            throw new IllegalArgumentException("没有可分析的销售日，无法生成经营日报");
        }
        LocalDate analysisDate = overview.getAnalysisDate();
        String title = analysisDate + " 店铺经营日报";
        String content = buildReportContent(title, overview);
        String summary = buildReportSummary(overview);

        ShopAiReport existing = aiReportMapper.selectOne(new LambdaQueryWrapper<ShopAiReport>()
                .eq(ShopAiReport::getUserId, userId)
                .eq(ShopAiReport::getStoreId, store.getId())
                .eq(ShopAiReport::getReportDate, analysisDate)
                .last("LIMIT 1"));
        ShopAiReport report = existing == null ? new ShopAiReport() : existing;
        report.setUserId(userId);
        report.setStoreId(store.getId());
        report.setReportDate(analysisDate);
        report.setTitle(title);
        report.setSummary(summary);
        report.setContent(content);
        report.setRiskLevel(hasHighRisk(overview) ? "warning" : "normal");
        report.setGeneratedBy("rule");
        if (report.getId() == null) {
            aiReportMapper.insert(report);
        } else {
            aiReportMapper.updateById(report);
        }
        return toAiReportDTO(report);
    }

    @Override
    public ShopAiReportDTO getLatestAiReport(Long userId, Long storeId) {
        ShopStore store = requireStore(userId, storeId);
        ShopAiReport report = aiReportMapper.selectOne(new LambdaQueryWrapper<ShopAiReport>()
                .eq(ShopAiReport::getUserId, userId)
                .eq(ShopAiReport::getStoreId, store.getId())
                .orderByDesc(ShopAiReport::getReportDate)
                .last("LIMIT 1"));
        return report == null ? null : toAiReportDTO(report);
    }

    @Override
    public Map<String, Object> getAiReportHistory(Long userId, Long storeId, int page, int size) {
        ShopStore store = requireStore(userId, storeId);
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size, 50));
        Page<ShopAiReport> result = aiReportMapper.selectPage(new Page<>(safePage, safeSize),
                new LambdaQueryWrapper<ShopAiReport>()
                        .eq(ShopAiReport::getUserId, userId)
                        .eq(ShopAiReport::getStoreId, store.getId())
                        .orderByDesc(ShopAiReport::getReportDate)
                        .orderByDesc(ShopAiReport::getCreatedAt));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("records", result.getRecords().stream().map(this::toAiReportDTO).toList());
        data.put("total", result.getTotal());
        data.put("pages", result.getPages());
        data.put("current", result.getCurrent());
        data.put("size", result.getSize());
        return data;
    }

    @Override
    public ShopAiReportDTO getAiReport(Long userId, Long storeId, Long reportId) {
        ShopStore store = requireStore(userId, storeId);
        ShopAiReport report = aiReportMapper.selectOne(new LambdaQueryWrapper<ShopAiReport>()
                .eq(ShopAiReport::getUserId, userId)
                .eq(ShopAiReport::getStoreId, store.getId())
                .eq(ShopAiReport::getId, reportId)
                .last("LIMIT 1"));
        if (report == null) throw new IllegalArgumentException("经营日报不存在");
        return toAiReportDTO(report);
    }

    private ShopStore requireStore(Long userId, Long storeId) {
        ShopStore store = storeId == null ? shopStoreService.getOrCreateDefault(userId) : shopStoreService.getForUser(userId, storeId);
        if (store == null) throw new IllegalArgumentException("店铺不存在");
        return store;
    }

    private LocalDate findAnalysisDate(Long userId, Long storeId) {
        ShopSalesDaily latest = salesDailyMapper.selectOne(new LambdaQueryWrapper<ShopSalesDaily>()
                .eq(ShopSalesDaily::getUserId, userId)
                .eq(ShopSalesDaily::getStoreId, storeId)
                .le(ShopSalesDaily::getStatDate, LocalDate.now())
                .orderByDesc(ShopSalesDaily::getStatDate)
                .last("LIMIT 1"));
        return latest == null ? LocalDate.now() : latest.getStatDate();
    }

    private List<ShopProduct> ensureDemoProducts(Long userId, ShopStore store) {
        List<ShopProduct> existing = productMapper.selectList(new LambdaQueryWrapper<ShopProduct>()
                .eq(ShopProduct::getUserId, userId)
                .eq(ShopProduct::getStoreId, store.getId()));
        if (!existing.isEmpty()) return existing;

        String[][] seed = {
                {"夏季防晒冰丝衫", "女装", "89.00", "180"},
                {"高腰阔腿牛仔裤", "女装", "129.00", "120"},
                {"便携榨汁杯", "小家电", "99.00", "95"},
                {"儿童护眼台灯", "家居", "169.00", "80"},
                {"通勤托特包", "箱包", "139.00", "160"},
                {"旧款加绒外套", "女装", "199.00", "260"},
                {"基础款帆布鞋", "鞋靴", "79.00", "220"},
                {"厨房收纳套装", "家居", "59.00", "140"},
                {"美妆蛋礼盒", "美妆", "39.00", "180"},
                {"运动速干短袖", "运动", "69.00", "130"}
        };
        List<ShopProduct> products = new ArrayList<>();
        for (String[] item : seed) {
            ShopProduct product = new ShopProduct();
            product.setUserId(userId);
            product.setStoreId(store.getId());
            product.setPlatform(store.getPlatform());
            product.setProductName(item[0]);
            product.setCategory(item[1]);
            product.setPrice(new BigDecimal(item[2]));
            product.setStock(Integer.parseInt(item[3]));
            product.setStatus("active");
            productMapper.insert(product);
            products.add(product);
        }
        return products;
    }

    private int demoQuantity(int productIndex, int dayOffsetFromToday) {
        int wave = (30 - dayOffsetFromToday) % 7;
        if (productIndex <= 1) return 18 + wave * 2 + productIndex * 3;
        if (productIndex == 2 || productIndex == 3) return 8 + wave + productIndex;
        if (productIndex == 5 || productIndex == 6) return dayOffsetFromToday < 7 ? 1 : 2;
        return 4 + (wave + productIndex) % 6;
    }

    private void upsertSalesDaily(Long userId, Long storeId, LocalDate date, BigDecimal sales, int orders, int buyers) {
        ShopSalesDaily existing = salesDailyMapper.selectOne(new LambdaQueryWrapper<ShopSalesDaily>()
                .eq(ShopSalesDaily::getUserId, userId)
                .eq(ShopSalesDaily::getStoreId, storeId)
                .eq(ShopSalesDaily::getStatDate, date)
                .last("LIMIT 1"));
        ShopSalesDaily row = existing == null ? new ShopSalesDaily() : existing;
        row.setUserId(userId);
        row.setStoreId(storeId);
        row.setStatDate(date);
        row.setSalesAmount(sales);
        row.setOrderCount(orders);
        row.setBuyerCount(buyers);
        row.setRefundAmount(sales.multiply(new BigDecimal("0.03")).setScale(2, RoundingMode.HALF_UP));
        if (row.getId() == null) salesDailyMapper.insert(row); else salesDailyMapper.updateById(row);
    }

    private void upsertProductSales(Long userId, Long storeId, Long productId, LocalDate date, BigDecimal sales, int orders, int sold, int stock) {
        ShopProductSalesDaily existing = productSalesDailyMapper.selectOne(new LambdaQueryWrapper<ShopProductSalesDaily>()
                .eq(ShopProductSalesDaily::getUserId, userId)
                .eq(ShopProductSalesDaily::getStoreId, storeId)
                .eq(ShopProductSalesDaily::getProductId, productId)
                .eq(ShopProductSalesDaily::getStatDate, date)
                .last("LIMIT 1"));
        ShopProductSalesDaily row = existing == null ? new ShopProductSalesDaily() : existing;
        row.setUserId(userId);
        row.setStoreId(storeId);
        row.setProductId(productId);
        row.setStatDate(date);
        row.setSalesAmount(sales);
        row.setOrderCount(orders);
        row.setQuantitySold(sold);
        row.setStock(stock);
        if (row.getId() == null) productSalesDailyMapper.insert(row); else productSalesDailyMapper.updateById(row);
    }

    private void upsertCustomerSummary(Long userId, Long storeId, LocalDate date, BigDecimal sales, int orders, int dayOffset) {
        ShopCustomerSummary existing = customerSummaryMapper.selectOne(new LambdaQueryWrapper<ShopCustomerSummary>()
                .eq(ShopCustomerSummary::getUserId, userId)
                .eq(ShopCustomerSummary::getStoreId, storeId)
                .eq(ShopCustomerSummary::getStatDate, date)
                .last("LIMIT 1"));
        ShopCustomerSummary row = existing == null ? new ShopCustomerSummary() : existing;
        row.setUserId(userId);
        row.setStoreId(storeId);
        row.setStatDate(date);
        row.setNewCustomerCount(Math.max(8, orders / 3));
        row.setRepeatCustomerCount(Math.max(5, orders / 4));
        row.setHighValueCustomerCount(Math.max(3, orders / 12));
        row.setAvgCustomerValue(orders == 0 ? ZERO : sales.divide(BigDecimal.valueOf(orders), 2, RoundingMode.HALF_UP));
        row.setFemaleRatio(new BigDecimal("62.00"));
        row.setMaleRatio(new BigDecimal("38.00"));
        row.setTopRegions("[{\"name\":\"广东\",\"value\":" + (32 + dayOffset % 5) + "},{\"name\":\"浙江\",\"value\":24},{\"name\":\"江苏\",\"value\":18},{\"name\":\"四川\",\"value\":14},{\"name\":\"山东\",\"value\":12}]");
        row.setAgeDistribution("[{\"name\":\"18-24\",\"value\":18},{\"name\":\"25-34\",\"value\":46},{\"name\":\"35-44\",\"value\":24},{\"name\":\"45+\",\"value\":12}]");
        if (row.getId() == null) customerSummaryMapper.insert(row); else customerSummaryMapper.updateById(row);
    }

    private ShopTodayMetricsDTO buildTodayMetrics(List<ShopSalesDaily> sales, ShopCustomerProfileDTO customer, LocalDate analysisDate) {
        Map<LocalDate, ShopSalesDaily> byDate = sales.stream().collect(
                Collectors.toMap(ShopSalesDaily::getStatDate, Function.identity(), (a, b) -> b));
        ShopSalesDaily currentRow = byDate.get(analysisDate);
        ShopSalesDaily previousRow = byDate.get(analysisDate.minusDays(1));

        BigDecimal salesAmount = currentRow == null ? ZERO : nvl(currentRow.getSalesAmount());
        int orderCount = currentRow == null ? 0 : nvl(currentRow.getOrderCount());
        int buyerCount = currentRow == null ? 0 : nvl(currentRow.getBuyerCount());

        BigDecimal prevSales = previousRow == null ? null : nvl(previousRow.getSalesAmount());
        Integer prevOrders = previousRow == null ? null : nvl(previousRow.getOrderCount());

        CompareResult salesCmp = compareDayOverDay(currentRow != null, previousRow != null, salesAmount, prevSales);
        CompareResult orderCmp = compareDayOverDay(
                currentRow != null,
                previousRow != null,
                BigDecimal.valueOf(orderCount),
                prevOrders == null ? null : BigDecimal.valueOf(prevOrders));

        ShopTodayMetricsDTO dto = new ShopTodayMetricsDTO();
        dto.setSalesAmount(salesAmount);
        dto.setOrderCount(orderCount);
        dto.setBuyerCount(buyerCount);
        dto.setAverageOrderValue(orderCount == 0 ? ZERO : salesAmount.divide(BigDecimal.valueOf(orderCount), 2, RoundingMode.HALF_UP));
        dto.setSalesChangeRate(salesCmp.rate());
        dto.setOrderChangeRate(orderCmp.rate());
        dto.setSalesCompareStatus(salesCmp.status());
        dto.setOrderCompareStatus(orderCmp.status());
        dto.setPreviousDayHasData(previousRow != null);
        dto.setPreviousSalesAmount(prevSales);
        dto.setPreviousOrderCount(prevOrders);
        dto.setRepeatCustomerCount(customer.getRepeatCustomerCount());
        return dto;
    }

    private List<ShopSalesTrendDTO> buildSalesTrend(List<ShopSalesDaily> sales, LocalDate startDate, LocalDate analysisDate) {
        Map<LocalDate, ShopSalesDaily> byDate = sales.stream().collect(
                Collectors.toMap(ShopSalesDaily::getStatDate, Function.identity(), (a, b) -> b));
        List<ShopSalesTrendDTO> result = new ArrayList<>();
        for (LocalDate date = startDate; !date.isAfter(analysisDate); date = date.plusDays(1)) {
            ShopSalesDaily row = byDate.get(date);
            ShopSalesTrendDTO dto = new ShopSalesTrendDTO();
            dto.setDate(date);
            if (row == null) {
                dto.setHasData(false);
                dto.setSalesAmount(null);
                dto.setOrderCount(null);
                dto.setBuyerCount(null);
            } else {
                dto.setHasData(true);
                dto.setSalesAmount(nvl(row.getSalesAmount()));
                dto.setOrderCount(nvl(row.getOrderCount()));
                dto.setBuyerCount(nvl(row.getBuyerCount()));
            }
            result.add(dto);
        }
        return result;
    }

    private List<ShopProductRankDTO> buildHotProducts(List<ShopProduct> products, List<ShopProductSalesDaily> productSales) {
        Map<Long, ShopProduct> productMap = products.stream().collect(
                Collectors.toMap(ShopProduct::getId, Function.identity(), (a, b) -> b));
        return productSales.stream()
                .collect(Collectors.groupingBy(ShopProductSalesDaily::getProductId))
                .entrySet().stream()
                .map(e -> toProductRank(productMap.get(e.getKey()), e.getValue(), null))
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing(ShopProductRankDTO::getQuantitySold).reversed())
                .limit(5)
                .toList();
    }

    private List<ShopProductRankDTO> buildSlowProducts(List<ShopProduct> products, List<ShopProductSalesDaily> productSales, int range) {
        Map<Long, ShopProduct> productMap = products.stream().collect(
                Collectors.toMap(ShopProduct::getId, Function.identity(), (a, b) -> b));
        return productSales.stream()
                .collect(Collectors.groupingBy(ShopProductSalesDaily::getProductId))
                .entrySet().stream()
                .map(e -> toProductRank(productMap.get(e.getKey()), e.getValue(), null))
                .filter(Objects::nonNull)
                .filter(dto -> dto.getStock() != null && dto.getStock() > 50 && dto.getAvgDailySales().compareTo(new BigDecimal("2.50")) <= 0)
                .peek(dto -> dto.setReason("近 " + range + " 日有 " + dto.getDataDays() + " 个数据日，日均销量 " + dto.getAvgDailySales() + " 件，当前库存 " + dto.getStock() + " 件"))
                .sorted(Comparator.comparing(ShopProductRankDTO::getAvgDailySales))
                .limit(5)
                .toList();
    }

    private ShopProductRankDTO toProductRank(ShopProduct product, List<ShopProductSalesDaily> rows, String reason) {
        if (product == null) return null;
        int sold = rows.stream().mapToInt(row -> nvl(row.getQuantitySold())).sum();
        int orders = rows.stream().mapToInt(row -> nvl(row.getOrderCount())).sum();
        int dataDays = (int) rows.stream().map(ShopProductSalesDaily::getStatDate).distinct().count();
        BigDecimal sales = rows.stream().map(row -> nvl(row.getSalesAmount())).reduce(ZERO, BigDecimal::add);
        BigDecimal avgDailySales = dataDays == 0 ? ZERO : BigDecimal.valueOf(sold).divide(BigDecimal.valueOf(dataDays), 2, RoundingMode.HALF_UP);
        int stock = rows.stream().max(Comparator.comparing(ShopProductSalesDaily::getStatDate)).map(row -> nvl(row.getStock())).orElse(nvl(product.getStock()));
        BigDecimal trendRate = calculateTrendRate(rows);

        ShopProductRankDTO dto = new ShopProductRankDTO();
        dto.setProductId(product.getId());
        dto.setProductName(product.getProductName());
        dto.setSalesAmount(sales.setScale(2, RoundingMode.HALF_UP));
        dto.setOrderCount(orders);
        dto.setQuantitySold(sold);
        dto.setStock(stock);
        dto.setTrend(trendRate.compareTo(new BigDecimal("20")) > 0 ? "up" : trendRate.compareTo(new BigDecimal("-20")) < 0 ? "down" : "stable");
        dto.setTrendRate(trendRate);
        dto.setDataDays(dataDays);
        dto.setAvgDailySales(avgDailySales);
        dto.setReason(reason);
        return dto;
    }

    private BigDecimal calculateTrendRate(List<ShopProductSalesDaily> rows) {
        Map<LocalDate, Integer> dailySales = rows.stream().collect(Collectors.groupingBy(
                ShopProductSalesDaily::getStatDate,
                Collectors.summingInt(row -> nvl(row.getQuantitySold()))));
        List<Map.Entry<LocalDate, Integer>> sorted = dailySales.entrySet().stream()
                .sorted(Map.Entry.<LocalDate, Integer>comparingByKey().reversed())
                .toList();
        int window = Math.min(3, sorted.size() / 2);
        if (window < 2) return ZERO;
        BigDecimal current = averageQuantity(sorted.subList(0, window));
        BigDecimal previous = averageQuantity(sorted.subList(window, window * 2));
        return changeRate(current, previous);
    }

    private BigDecimal averageQuantity(List<Map.Entry<LocalDate, Integer>> rows) {
        int sum = rows.stream().mapToInt(Map.Entry::getValue).sum();
        return BigDecimal.valueOf(sum).divide(BigDecimal.valueOf(rows.size()), 2, RoundingMode.HALF_UP);
    }

    private ShopCustomerProfileDTO buildCustomerProfile(ShopCustomerSummary customer) {
        ShopCustomerProfileDTO dto = new ShopCustomerProfileDTO();
        dto.setNewCustomerCount(customer == null ? 0 : nvl(customer.getNewCustomerCount()));
        dto.setRepeatCustomerCount(customer == null ? 0 : nvl(customer.getRepeatCustomerCount()));
        dto.setHighValueCustomerCount(customer == null ? 0 : nvl(customer.getHighValueCustomerCount()));
        dto.setAvgCustomerValue(customer == null ? ZERO : nvl(customer.getAvgCustomerValue()));
        dto.setFemaleRatio(customer == null ? ZERO : nvl(customer.getFemaleRatio()));
        dto.setMaleRatio(customer == null ? ZERO : nvl(customer.getMaleRatio()));
        dto.setTopRegions(customer == null ? List.of() : parseNameValues(customer.getTopRegions()));
        dto.setAgeDistribution(customer == null ? List.of() : parseNameValues(customer.getAgeDistribution()));
        return dto;
    }

    private List<NameValueDTO> parseNameValues(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            // 返回空列表会让图表「看起来就是没有数据」，与解析失败无法区分
            log.warn("店铺分析 JSON 字段解析失败，按空列表返回", e);
            return List.of();
        }
    }

    private List<ShopReplenishmentSuggestionDTO> buildReplenishment(List<ShopProduct> products, List<ShopProductSalesDaily> productSales, LocalDate analysisDate) {
        LocalDate startDate = analysisDate.minusDays(6);
        Map<Long, ShopProduct> productMap = products.stream().collect(
                Collectors.toMap(ShopProduct::getId, Function.identity(), (a, b) -> b));
        return productSales.stream()
                .filter(row -> !row.getStatDate().isBefore(startDate) && !row.getStatDate().isAfter(analysisDate))
                .collect(Collectors.groupingBy(ShopProductSalesDaily::getProductId))
                .entrySet().stream()
                .map(e -> toReplenishment(productMap.get(e.getKey()), e.getValue()))
                .filter(Objects::nonNull)
                .filter(dto -> dto.getSuggestedReplenishment() > 0)
                .sorted(Comparator.comparing(ShopReplenishmentSuggestionDTO::getEstimatedDaysLeft))
                .limit(8)
                .toList();
    }

    private ShopReplenishmentSuggestionDTO toReplenishment(ShopProduct product, List<ShopProductSalesDaily> rows) {
        if (product == null) return null;
        int sold = rows.stream().mapToInt(row -> nvl(row.getQuantitySold())).sum();
        int dataDays = (int) rows.stream().map(ShopProductSalesDaily::getStatDate).distinct().count();
        BigDecimal avg = dataDays == 0 ? ZERO : BigDecimal.valueOf(sold).divide(BigDecimal.valueOf(dataDays), 2, RoundingMode.HALF_UP);
        int stock = rows.stream().max(Comparator.comparing(ShopProductSalesDaily::getStatDate)).map(row -> nvl(row.getStock())).orElse(nvl(product.getStock()));
        BigDecimal daysLeft = avg.compareTo(ZERO) == 0 ? new BigDecimal("999.00") : BigDecimal.valueOf(stock).divide(avg, 2, RoundingMode.HALF_UP);
        int suggested = avg.multiply(BigDecimal.valueOf(14)).subtract(BigDecimal.valueOf(stock)).setScale(0, RoundingMode.CEILING).max(BigDecimal.ZERO).intValue();

        ShopReplenishmentSuggestionDTO dto = new ShopReplenishmentSuggestionDTO();
        dto.setProductId(product.getId());
        dto.setProductName(product.getProductName());
        dto.setStock(stock);
        dto.setAvgDailySales(avg);
        dto.setEstimatedDaysLeft(daysLeft);
        dto.setSuggestedReplenishment(suggested);
        dto.setPriority(daysLeft.compareTo(new BigDecimal("3")) <= 0 ? "high" : daysLeft.compareTo(new BigDecimal("7")) <= 0 ? "medium" : "low");
        dto.setReason("近 7 日有 " + dataDays + " 个数据日，日均销量 " + avg + " 件，预计可售 " + daysLeft + " 天");
        return dto;
    }

    private List<ShopActivitySuggestionDTO> buildActivitySuggestions(ShopTodayMetricsDTO today, List<ShopProductRankDTO> hotProducts, List<ShopProductRankDTO> slowProducts, List<ShopReplenishmentSuggestionDTO> replenishment, int range) {
        List<ShopActivitySuggestionDTO> suggestions = new ArrayList<>();
        if (!hotProducts.isEmpty()) {
            ShopProductRankDTO hot = hotProducts.get(0);
            suggestions.add(activity("promotion", "围绕爆款商品做搭配购", "「" + hot.getProductName() + "」近 " + range + " 日表现突出，可搭配低动销商品提升连带率。", "medium"));
        }
        if (replenishment.stream().anyMatch(item -> "high".equals(item.getPriority()))) {
            suggestions.add(activity("stock", "先补货再放量投放", "部分商品预计 3 天内售罄，建议先补货再加大活动曝光。", "high"));
        }
        if (!slowProducts.isEmpty()) {
            suggestions.add(activity("clearance", "设置滞销商品限时折扣", "滞销商品库存偏高，可通过清仓专区、买赠或组合销售降低库存压力。", "medium"));
        }
        if (today.getAverageOrderValue().compareTo(new BigDecimal("100")) < 0 && today.getOrderCount() > 0) {
            suggestions.add(activity("aov", "提高满减门槛和套装占比", "当前客单价偏低，建议用满减、加价购和套装提升单均收入。", "low"));
        }
        if (today.getRepeatCustomerCount() > 20) {
            suggestions.add(activity("customer", "给老客发放专享券", "复购用户活跃，可通过会员券和老客专享活动提高复购频次。", "low"));
        }
        return suggestions;
    }

    private ShopActivitySuggestionDTO activity(String type, String title, String description, String priority) {
        ShopActivitySuggestionDTO dto = new ShopActivitySuggestionDTO();
        dto.setType(type);
        dto.setTitle(title);
        dto.setDescription(description);
        dto.setPriority(priority);
        return dto;
    }

    private String buildReportContent(String title, ShopOverviewDTO overview) {
        ShopTodayMetricsDTO today = overview.getToday();
        String hot = overview.getHotProducts().isEmpty() ? "暂无明显爆款" : overview.getHotProducts().get(0).getProductName();
        String slow = overview.getSlowProducts().isEmpty() ? "暂无明显滞销商品" : overview.getSlowProducts().get(0).getProductName();
        String replenish = overview.getReplenishmentSuggestions().isEmpty() ? "当前暂无紧急补货项。" : "「" + overview.getReplenishmentSuggestions().get(0).getProductName() + "」建议优先补货 " + overview.getReplenishmentSuggestions().get(0).getSuggestedReplenishment() + " 件。";
        String activity = overview.getActivitySuggestions().isEmpty() ? "保持当前经营节奏，继续观察商品转化。" : overview.getActivitySuggestions().get(0).getDescription();

        return "# " + title + "\n\n"
                + "## 经营概览\n"
                + "分析日销售额 ¥" + today.getSalesAmount() + "，订单数 " + today.getOrderCount() + " 单，客单价 ¥" + today.getAverageOrderValue() + "。\n\n"
                + "## 商品表现\n"
                + "爆款商品：" + hot + "。滞销商品：" + slow + "。\n\n"
                + "## 客户表现\n"
                + "复购用户 " + overview.getCustomers().getRepeatCustomerCount() + " 人，高价值客户 " + overview.getCustomers().getHighValueCustomerCount() + " 人。\n\n"
                + "## 补货建议\n"
                + replenish + "\n\n"
                + "## 活动建议\n"
                + activity + "\n";
    }

    private String buildReportSummary(ShopOverviewDTO overview) {
        return overview.getAnalysisDate() + " 销售额 ¥" + overview.getToday().getSalesAmount()
                + "，订单数 " + overview.getToday().getOrderCount()
                + " 单，补货建议 " + overview.getReplenishmentSuggestions().size()
                + " 条。";
    }

    private boolean hasHighRisk(ShopOverviewDTO overview) {
        return overview.getReplenishmentSuggestions().stream().anyMatch(item -> "high".equals(item.getPriority())) || !overview.getSlowProducts().isEmpty();
    }

    private ShopAiReportDTO toAiReportDTO(ShopAiReport report) {
        ShopAiReportDTO dto = new ShopAiReportDTO();
        dto.setId(report.getId());
        dto.setReportDate(report.getReportDate());
        dto.setTitle(report.getTitle());
        dto.setSummary(report.getSummary());
        dto.setContent(report.getContent());
        dto.setRiskLevel(report.getRiskLevel());
        dto.setGeneratedBy(report.getGeneratedBy());
        dto.setCreatedAt(report.getCreatedAt());
        return dto;
    }

    private record CompareResult(BigDecimal rate, String status) {}

    /**
     * 区分「前一日缺数据」「前一日真实零销售」「前一日正常销售」三类环比场景，
     * 杜绝昨日缺数据或零销售时错误渲染虚假 +100.00% 增长。
     */
    static CompareResult compareDayOverDay(
            boolean hasCurrent, boolean hasPrevious, BigDecimal current, BigDecimal previous) {
        if (!hasCurrent) {
            return new CompareResult(null, "MISSING_CURRENT");
        }
        if (!hasPrevious || previous == null) {
            return new CompareResult(null, "MISSING_PREVIOUS");
        }
        BigDecimal cur = current == null ? ZERO : current;
        if (previous.compareTo(BigDecimal.ZERO) == 0) {
            return cur.compareTo(BigDecimal.ZERO) == 0
                    ? new CompareResult(ZERO, "COMPARABLE")
                    : new CompareResult(null, "PREVIOUS_ZERO");
        }
        BigDecimal pct = cur.subtract(previous)
                .multiply(BigDecimal.valueOf(100))
                .divide(previous, 2, RoundingMode.HALF_UP);
        return new CompareResult(pct, "COMPARABLE");
    }

    private BigDecimal changeRate(BigDecimal current, BigDecimal previous) {
        if (previous == null || previous.compareTo(BigDecimal.ZERO) == 0) {
            return current.compareTo(BigDecimal.ZERO) == 0 ? ZERO : new BigDecimal("100.00");
        }
        return current.subtract(previous).multiply(BigDecimal.valueOf(100)).divide(previous, 2, RoundingMode.HALF_UP);
    }

    private BigDecimal nvl(BigDecimal value) {
        return value == null ? ZERO : value.setScale(2, RoundingMode.HALF_UP);
    }

    private int nvl(Integer value) {
        return value == null ? 0 : value;
    }
}
