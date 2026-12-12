package com.ai.daily.screener;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 中国 A 股沪深交易所交易日历门禁（含 2025–2027 法定节假日休市表，ADR-027）。
 *
 * <p>零外部网络依赖，供盘前/午间/盘后持仓研判、盘中异动哨兵、盘后自动归档等定时任务统一判断，
 * 避免春节、清明、五一、端午、中秋、国庆等法定节假日（周一至周五休市）发出空研报或误报警。
 */
public final class ChinaTradingCalendar {

    private static final Map<LocalDate, String> HOLIDAYS = new LinkedHashMap<>();

    static {
        // —— 2025 年法定节假日（沪深休市日，工作日部分） ——
        addHoliday("2025-01-01", "元旦");
        addRange("2025-01-28", "2025-02-04", "春节");
        addHoliday("2025-04-04", "清明节");
        addRange("2025-05-01", "2025-05-05", "劳动节");
        addHoliday("2025-06-02", "端午节");
        addRange("2025-10-01", "2025-10-08", "国庆节/中秋节");

        // —— 2026 年法定节假日（国务院办公厅及沪深交易所休市安排） ——
        addRange("2026-01-01", "2026-01-02", "元旦");
        addRange("2026-02-16", "2026-02-23", "春节");
        addHoliday("2026-04-06", "清明节");
        addRange("2026-05-01", "2026-05-05", "劳动节");
        addHoliday("2026-06-19", "端午节");
        addHoliday("2026-09-25", "中秋节");
        addRange("2026-10-01", "2026-10-07", "国庆节");

        // —— 2027 年法定节假日（沪深休市预置） ——
        addHoliday("2027-01-01", "元旦");
        addRange("2027-02-05", "2027-02-12", "春节");
        addHoliday("2027-04-05", "清明节");
        addRange("2027-05-03", "2027-05-05", "劳动节");
        addHoliday("2027-06-09", "端午节");
        addHoliday("2027-09-15", "中秋节");
        addRange("2027-10-01", "2027-10-07", "国庆节");
    }

    private ChinaTradingCalendar() {}

    private static void addHoliday(String isoDate, String name) {
        HOLIDAYS.put(LocalDate.parse(isoDate), name);
    }

    private static void addRange(String startIso, String endIso, String name) {
        LocalDate cur = LocalDate.parse(startIso);
        LocalDate end = LocalDate.parse(endIso);
        while (!cur.isAfter(end)) {
            HOLIDAYS.put(cur, name);
            cur = cur.plusDays(1);
        }
    }

    /** 判断指定日期是否为中国 A 股正常开市交易日（非周末且非法定节假日）。 */
    public static boolean isTradingDay(LocalDate date) {
        if (date == null) return false;
        DayOfWeek dow = date.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) {
            return false;
        }
        return !HOLIDAYS.containsKey(date);
    }

    /** 若为休市日，返回简明中文原因（如「春节休市」「周末休市」）；交易日返回 null。 */
    public static String nonTradingReason(LocalDate date) {
        if (date == null) return "日期未知";
        String holiday = HOLIDAYS.get(date);
        if (holiday != null) return holiday + "休市";
        DayOfWeek dow = date.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) return "周末休市";
        return null;
    }

    /** 返回严格早于 date 的最近一个 A 股交易日。 */
    public static LocalDate previousTradingDay(LocalDate date) {
        LocalDate d = date.minusDays(1);
        for (int i = 0; i < 20; i++) {
            if (isTradingDay(d)) return d;
            d = d.minusDays(1);
        }
        return d;
    }

    /** 返回不早于 date 的最近一个 A 股交易日。 */
    public static LocalDate nextOrSameTradingDay(LocalDate date) {
        LocalDate d = date;
        for (int i = 0; i < 20; i++) {
            if (isTradingDay(d)) return d;
            d = d.plusDays(1);
        }
        return d;
    }
}
