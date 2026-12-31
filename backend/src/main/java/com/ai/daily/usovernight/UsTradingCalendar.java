package com.ai.daily.usovernight;

import com.ai.daily.screener.ChinaTradingCalendar;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 纽交所/纳斯达克（NYSE/NASDAQ）美股常规盘交易日历与中美夏冬令时换算工具（2025–2027，ADR-043）。
 *
 * <p>严格基于 {@code America/New_York} 与 {@code Asia/Shanghai} 真实时区规则（自动处理夏令时/冬令时切换），
 * 并覆盖美股全天休市日与 13:00 ET 提前收盘日，用于：
 * <ul>
 *   <li>准确判断美东某日是否开市、是否提前收盘；</li>
 *   <li>将每一晚美东常规盘映射到「下一次 A 股开盘交易日」，正确处理周五接周一、单边休市与国内长假多晚汇总；</li>
 *   <li>严格界定盘后延展交易时段（冬令时北京 08:15 对应美东 19:15 仍在盘后，夏令时 20:15 盘后已结束）。</li>
 * </ul>
 */
public final class UsTradingCalendar {

    public static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    public static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private static final Map<LocalDate, String> US_HOLIDAYS = new LinkedHashMap<>();
    private static final Map<LocalDate, String> US_EARLY_CLOSES = new LinkedHashMap<>();

    static {
        // —— 2025 NYSE/NASDAQ 休市日 ——
        addHoliday("2025-01-01", "元旦（New Year's Day）");
        addHoliday("2025-01-09", "卡特总统全国哀悼日");
        addHoliday("2025-01-20", "马丁路德金纪念日");
        addHoliday("2025-02-17", "总统日");
        addHoliday("2025-04-18", "耶稣受难日（Good Friday）");
        addHoliday("2025-05-26", "阵亡将士纪念日");
        addHoliday("2025-06-19", "六月节（Juneteenth）");
        addHoliday("2025-07-04", "独立日");
        addHoliday("2025-09-01", "劳工节");
        addHoliday("2025-11-27", "感恩节");
        addHoliday("2025-12-25", "圣诞节");
        addEarlyClose("2025-07-03", "独立日前一日（13:00 ET 提前收盘）");
        addEarlyClose("2025-11-28", "感恩节次日（13:00 ET 提前收盘）");
        addEarlyClose("2025-12-24", "平安夜（13:00 ET 提前收盘）");

        // —— 2026 NYSE/NASDAQ 休市日 ——
        addHoliday("2026-01-01", "元旦（New Year's Day）");
        addHoliday("2026-01-19", "马丁路德金纪念日");
        addHoliday("2026-02-16", "总统日");
        addHoliday("2026-04-03", "耶稣受难日（Good Friday）");
        addHoliday("2026-05-25", "阵亡将士纪念日");
        addHoliday("2026-06-19", "六月节（Juneteenth）");
        addHoliday("2026-07-03", "独立日补休（Observed）");
        addHoliday("2026-09-07", "劳工节");
        addHoliday("2026-11-26", "感恩节");
        addHoliday("2026-12-25", "圣诞节");
        addEarlyClose("2026-11-27", "感恩节次日（13:00 ET 提前收盘）");
        addEarlyClose("2026-12-24", "平安夜（13:00 ET 提前收盘）");

        // —— 2027 NYSE/NASDAQ 休市日 ——
        addHoliday("2027-01-01", "元旦（New Year's Day）");
        addHoliday("2027-01-18", "马丁路德金纪念日");
        addHoliday("2027-02-15", "总统日");
        addHoliday("2027-03-26", "耶稣受难日（Good Friday）");
        addHoliday("2027-05-31", "阵亡将士纪念日");
        addHoliday("2027-06-18", "六月节补休（Observed）");
        addHoliday("2027-07-05", "独立日补休（Observed）");
        addHoliday("2027-09-06", "劳工节");
        addHoliday("2027-11-25", "感恩节");
        addHoliday("2027-12-24", "圣诞节补休（Observed）");
        addEarlyClose("2027-11-26", "感恩节次日（13:00 ET 提前收盘）");
    }

    private UsTradingCalendar() {
    }

    private static void addHoliday(String iso, String reason) {
        US_HOLIDAYS.put(LocalDate.parse(iso), reason);
    }

    private static void addEarlyClose(String iso, String reason) {
        US_EARLY_CLOSES.put(LocalDate.parse(iso), reason);
    }

    /** 美东日期是否为美股常规盘交易日。 */
    public static boolean isUsTradingDay(LocalDate usDate) {
        if (usDate == null) return false;
        DayOfWeek dow = usDate.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) return false;
        return !US_HOLIDAYS.containsKey(usDate);
    }

    /** 若为美股休市日返回中文原因；交易日返回 null。 */
    public static String usHolidayReason(LocalDate usDate) {
        if (usDate == null) return "日期未知";
        String reason = US_HOLIDAYS.get(usDate);
        if (reason != null) return reason + "休市";
        DayOfWeek dow = usDate.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) return "周末休市";
        return null;
    }

    /** 是否为美股 13:00 ET 提前收盘日。 */
    public static boolean isEarlyCloseDay(LocalDate usDate) {
        return usDate != null && US_EARLY_CLOSES.containsKey(usDate);
    }

    public static String earlyCloseNote(LocalDate usDate) {
        return usDate == null ? null : US_EARLY_CLOSES.get(usDate);
    }

    /** 美东某交易日常规盘收盘时刻（正常 16:00 ET，提前收盘日 13:00 ET）。 */
    public static ZonedDateTime regularCloseEt(LocalDate usTradeDate) {
        LocalTime closeTime = isEarlyCloseDay(usTradeDate) ? LocalTime.of(13, 0) : LocalTime.of(16, 0);
        return ZonedDateTime.of(usTradeDate, closeTime, NEW_YORK);
    }

    /** 美东某交易日常规盘收盘对应的北京时间（自动处理夏令时 04:00 / 冬令时 05:00 / 提前收盘 01:00 或 02:00）。 */
    public static LocalDateTime regularCloseBeijing(LocalDate usTradeDate) {
        return regularCloseEt(usTradeDate).withZoneSameInstant(SHANGHAI).toLocalDateTime();
    }

    /** 美东某交易日盘后延展交易结束时刻（常规盘 20:00 ET；提前收盘日 17:00 ET）。 */
    public static ZonedDateTime afterHoursEndEt(LocalDate usTradeDate) {
        LocalTime end = isEarlyCloseDay(usTradeDate) ? LocalTime.of(17, 0) : LocalTime.of(20, 0);
        return ZonedDateTime.of(usTradeDate, end, NEW_YORK);
    }

    /**
     * 判断给定北京时间此刻是否仍处于最近一晚美东交易日的盘后延展交易中。
     * 冬令时北京 08:15 对应美东 19:15（仍在盘后）；夏令时对应 20:15（盘后已结束）。
     */
    public static String describeAfterHoursPhase(LocalDate usTradeDate, LocalDateTime beijingNow) {
        if (usTradeDate == null || beijingNow == null) return "盘后延展时段";
        ZonedDateTime nowEt = beijingNow.atZone(SHANGHAI).withZoneSameInstant(NEW_YORK);
        ZonedDateTime regClose = regularCloseEt(usTradeDate);
        ZonedDateTime ahEnd = afterHoursEndEt(usTradeDate);
        if (nowEt.isBefore(regClose)) {
            return "常规盘未收盘";
        }
        if (!nowEt.isAfter(ahEnd)) {
            return "盘后交易进行中（非最终价）";
        }
        return "盘后延展已收盘";
    }

    /** 给定某个北京时间早间时刻（如 06:15），返回刚刚收盘的美东交易日（若昨晚美股休市则返回 null）。 */
    public static LocalDate justClosedUsSessionForBeijingMorning(LocalDate beijingDate) {
        if (beijingDate == null) return null;
        LocalDate usDate = beijingDate.minusDays(1);
        return isUsTradingDay(usDate) ? usDate : null;
    }

    /** 返回严格早于 {@code usDate} 的最近一个美股交易日。 */
    public static LocalDate previousUsTradingDay(LocalDate usDate) {
        LocalDate d = usDate.minusDays(1);
        for (int i = 0; i < 15; i++) {
            if (isUsTradingDay(d)) return d;
            d = d.minusDays(1);
        }
        return d;
    }

    /**
     * 计算某晚美东常规盘收盘后，它影响的「下一次 A 股开盘交易日」。
     *
     * <p>美东周一~周五收盘对应北京时间周二~周六凌晨 01:00–05:00：
     * <ul>
     *   <li>美东周二（北京周三 05:00 收）→ 北京周三 A 股开盘（若周三开市）；</li>
     *   <li>美东周五（北京周六 05:00 收）→ 下周一 A 股开盘（周五接周一）；</li>
     *   <li>国内国庆/春节休市期间的多晚美股 → 统一归入节后首个 A 股开盘日。</li>
     * </ul>
     */
    public static LocalDate targetATradeDateForUsSession(LocalDate usTradeDate) {
        LocalDateTime bjClose = regularCloseBeijing(usTradeDate);
        LocalDate candidate = bjClose.toLocalDate();
        // 极端情况下若提前收盘折算在北京当日 23:59 前，仍属于次日 A 股开盘
        if (!bjClose.toLocalTime().isBefore(LocalTime.of(9, 25))) {
            candidate = candidate.plusDays(1);
        }
        return ChinaTradingCalendar.nextOrSameTradingDay(candidate);
    }

    /**
     * 计算目标 A 股交易日 {@code targetATradeDate} 开盘前，自上一 A 股交易日开盘后累计新增的全部美东常规盘交易日（按时间升序）。
     *
     * <ul>
     *   <li>普通周二~周五：通常返回 1 个美东交易日（如北京周四对应美东周三）；</li>
     *   <li>普通周一：返回上周五 1 个美东交易日；</li>
     *   <li>美国单边休市（如美东周一马丁路德金日）：北京周二返回空列表 {@code []}，绝不复用上周五旧行情；</li>
     *   <li>国内长假后首个交易日：返回长假期间全部 3~6 个美东常规盘日期升序列表。</li>
     * </ul>
     */
    public static List<LocalDate> usSessionsForATradeDate(LocalDate targetATradeDate) {
        if (targetATradeDate == null || !ChinaTradingCalendar.isTradingDay(targetATradeDate)) {
            return List.of();
        }
        LocalDate prevATrade = ChinaTradingCalendar.previousTradingDay(targetATradeDate);
        // 上一 A 股交易日开盘前已消费到 prevATrade - 1（美东）；本次应覆盖 (prevATrade - 1, targetATradeDate - 1]
        LocalDate startExclusive = prevATrade.minusDays(1);
        LocalDate endInclusive = targetATradeDate.minusDays(1);
        List<LocalDate> out = new ArrayList<>();
        LocalDate cur = startExclusive.plusDays(1);
        while (!cur.isAfter(endInclusive)) {
            if (isUsTradingDay(cur) && targetATradeDate.equals(targetATradeDateForUsSession(cur))) {
                out.add(cur);
            }
            cur = cur.plusDays(1);
        }
        return List.copyOf(out);
    }

    /**
     * 若某目标 A 股交易日无新增美股常规盘（美国单边休市），返回具体休市原因说明。
     */
    public static String closedReasonForATradeDate(LocalDate targetATradeDate) {
        if (targetATradeDate == null) return "无新增美股常规盘";
        LocalDate expectedUsDate = targetATradeDate.minusDays(1);
        String reason = usHolidayReason(expectedUsDate);
        if (reason != null) {
            return "美东 " + expectedUsDate + " 美股因" + reason + "，本次 A 股开盘前无新增美股常规盘行情。";
        }
        return "本次 A 股开盘前无新增美股常规盘行情。";
    }

    /** 美东日期对应的夏令时/冬令时中文标识。 */
    public static String dstLabel(LocalDate usDate) {
        if (usDate == null) return "美东";
        boolean dst = NEW_YORK.getRules().isDaylightSavings(
                ZonedDateTime.of(usDate, LocalTime.of(12, 0), NEW_YORK).toInstant());
        return dst ? "美东夏令时 EDT" : "美东冬令时 EST";
    }

    /** 辅助：从预期美东交易日集合中找出缺失快照的日期列表。 */
    public static List<LocalDate> findMissingUsDates(List<LocalDate> expectedDates, Set<LocalDate> presentDates) {
        if (expectedDates == null || expectedDates.isEmpty()) return List.of();
        List<LocalDate> missing = new ArrayList<>();
        for (LocalDate d : expectedDates) {
            if (presentDates == null || !presentDates.contains(d)) {
                missing.add(d);
            }
        }
        return List.copyOf(missing);
    }
}
