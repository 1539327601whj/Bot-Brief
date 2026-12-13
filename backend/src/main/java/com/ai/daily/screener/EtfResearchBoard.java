package com.ai.daily.screener;

import com.ai.daily.screener.EtfObservationStore.*;
import com.ai.daily.screener.EtfPriceSeriesSelector.Point;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.screener.v2.FundProfileClient;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.warehouse.WarehouseRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class EtfResearchBoard {
    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    private final IndexFundPool pool;
    private final WarehouseRepository warehouse;
    private final EtfPriceHistoryService legacy;
    private final EtfObservationStore store;
    private final MarketPulseClient pulse;
    private final FundProfileClient profiles;
    @Value("${etf.observations.enabled:true}") private boolean scheduled;

    public record Product(String code, String name, String category, String index, String indexName,
                          boolean primary, Profile profile, BigDecimal amount20, List<Price> prices, List<Observation> history) {}
    public record Board(LocalDate date, List<Product> funds) {}
    public record Price(LocalDate date, BigDecimal close) {}
    public record Live(String code, LocalDateTime time, BigDecimal premium, BigDecimal iopv, BigDecimal price) {}
    public record Update(List<Live> quotes, List<String> notes) {}
    private record Group(String index, String name, String category, String code, String label, String target) {}
    private record Member(Group group, String code, String label) {}
    private record Catalog(Map<String, Member> members, Map<String,Profile> profiles, Map<String,List<String>> candidates) {}

    static String clean(String value) {
        return value == null ? "" : value.toUpperCase(Locale.ROOT).replaceAll("[\\s　]", "").replaceFirst("指数$", "");
    }

    private List<Group> groups() {
        List<Group> out = new ArrayList<>();
        for (var f : pool.withEtf())
            out.add(new Group(f.indexCode(), f.indexName(), f.category(), f.etfCode(), f.etfName(), f.tracking()));
        out.add(new Group("GOLD:518880","黄金","gold","518880","黄金ETF",null));
        return out;
    }

    // 名称仅用于发现待核验产品。只有指数代码或基金档案披露的完整跟踪标的一致才归组。
    private Catalog catalog() {
        var profilesByCode = store.profiles();
        var listings = store.listings();
        Map<String, Member> members = new LinkedHashMap<>();
        Map<String,List<String>> candidates = new LinkedHashMap<>();
        List<Group> groups = groups();
        for (Group group : groups) members.put(group.code(), new Member(group, group.code(), group.label()));
        for (Group group : groups) {
            String target = clean(group.target());
            Profile ref = profilesByCode.get(group.code());
            String official = ref == null ? "" : clean(ref.target());
            List<String> pending = new ArrayList<>();
            candidates.put(group.code(), pending);
            if (target.isEmpty()) continue;
            for (var listing : listings) {
                String code = listing.code();
                if (members.containsKey(code) || !code.matches("[15][0-9]{5}")) continue;
                String name = clean(listing.name());
                if (name.contains("增强") || name.contains("联接") || name.contains("杠杆") || name.contains("反向")) continue;
                String key = Objects.toString(listing.indexCode(),"").replaceFirst("^INDEX:", "");
                Profile peer = profilesByCode.get(code);
                String peerTarget = peer == null ? "" : clean(peer.target());
                boolean verified = key.isEmpty()
                        ? !peerTarget.isEmpty() && peerTarget.equals(official.isEmpty() ? target : official)
                        : key.equals(group.index());
                if (verified) members.put(code, new Member(group,code,listing.name()));
                else if (key.isEmpty() && peerTarget.isEmpty() && (name.contains(target + "ETF")
                        || name.contains(clean(group.name()) + "ETF"))) pending.add(code);
            }
        }
        return new Catalog(members,profilesByCode,candidates);
    }

    static LocalDate completedDay(LocalDateTime now) {
        return now.getHour() >= 15 && ChinaTradingCalendar.isTradingDay(now.toLocalDate()) ?
                now.toLocalDate() : ChinaTradingCalendar.previousTradingDay(now.toLocalDate());
    }

    private Map<String,List<Point>> series(List<String> codes, LocalDate date, int days, Map<String,Map<LocalDate,BigDecimal>> amounts) {
        Map<String,List<Point>> data = new LinkedHashMap<>();
        LocalDate from = date.minusDays(days);
        for (var b : warehouse.pricesFromBatch(codes.stream().map(c -> "ETF:"+c).toList(), "QFQ", from)) {
            if (b.tradeDate().isAfter(date)) continue;
            String code = b.instrumentCode().substring(4);
            data.computeIfAbsent(code,k -> new ArrayList<>()).add(Point.of(b.tradeDate(),b.closePrice(),"md:"+b.source()));
            if (b.amount()!=null && b.amount().signum()>0)
                amounts.computeIfAbsent(code,k -> new TreeMap<>()).putIfAbsent(b.tradeDate(),b.amount());
        }
        for (var b : legacy.latestBatch(codes, from, "QFQ")) {
            if (b.getTradeDate()==null || b.getTradeDate().isAfter(date)) continue;
            data.computeIfAbsent(b.getFundCode(),k -> new ArrayList<>()).add(
                    Point.of(b.getTradeDate(),b.getClose(),"history:"+b.getSource()));
        }
        data.replaceAll((code,points) -> EtfPriceSeriesSelector.selectPoints(points, days));
        return data;
    }

    public Board board() {
        var catalog = catalog();
        var codes = List.copyOf(catalog.members().keySet());
        var date = completedDay(LocalDateTime.now(CN));
        Map<String,Map<LocalDate,BigDecimal>> amounts = new HashMap<>();
        var bars = series(codes,date,65,amounts);
        var observations = store.observations(codes,date);
        List<Product> result = new ArrayList<>();
        for (var member : catalog.members().values()) {
            var group = member.group();
            String code = member.code();
            var points = bars.getOrDefault(code,List.of());
            Map<LocalDate,BigDecimal> amount = amounts.getOrDefault(code,Map.of());
            List<BigDecimal> last20 = points.stream().skip(Math.max(0,points.size()-20))
                    .map(b -> amount.get(b.date())).filter(Objects::nonNull).toList();
            List<Observation> history = observations.getOrDefault(code,List.of());
            result.add(new Product(code, member.label(), group.category(), group.index(), group.name(),
                    code.equals(group.code()),catalog.profiles().get(code),
                    last20.size()==20 ? IndustryMomentumRules.median(last20,2) : null,
                    points.stream().map(b -> new Price(b.date(),b.close())).toList(),history));
        }
        return new Board(date,result);
    }

    public Map<String,List<Price>> prices(List<String> codes) {
        if (codes.isEmpty() || codes.size() > 8
                || !catalog().members().keySet().containsAll(codes)) throw new IllegalArgumentException("仅支持池内 ETF");
        var data = series(codes,completedDay(LocalDateTime.now(CN)),1850,new HashMap<>());
        Map<String,List<Price>> out = new LinkedHashMap<>();
        data.forEach((k,list) -> out.put(k,list.stream().map(p -> new Price(p.date(),p.close())).toList()));
        return out;
    }

    private Map<String,RawQuote> quotes(Collection<String> codes,List<String> notes) {
        List<String> symbols = codes.stream().map(c -> (c.startsWith("5")?"sh":"sz")+c).toList();
        return pulse.fetchQuotes(symbols,notes);
    }

    private int refreshProfiles(Collection<String> codes, int limit, Catalog catalog, LocalDateTime now) {
        int attempted=0;
        for (String code: codes) {
            Profile known = catalog.profiles().get(code);
            if (known!=null && known.checkedAt().isAfter(now.minusHours(12))) continue;
            if (attempted >= limit) break;
            attempted++;
            var result = profiles.fetch(code);
            if (result.failed()) return -1;
            store.saveProfile(code,result,now);
        }
        return attempted;
    }

    public Update refresh(String primary) {
        var c = catalog();
        var member = c.members().get(primary);
        if (member==null || !primary.equals(member.group().code())) throw new IllegalArgumentException("请选择代表 ETF");
        LocalDateTime now = LocalDateTime.now(CN);
        var candidates = new LinkedHashSet<String>();
        candidates.add(primary);
        c.members().values().stream().filter(m -> m.group().equals(member.group())).map(Member::code).forEach(candidates::add);
        candidates.addAll(c.candidates().get(primary));
        List<String> notes = new ArrayList<>();
        if (refreshProfiles(candidates,4,c,now)<0) notes.add("基金档案源暂不可用，已保留本地数据");
        var peers = catalog().members().values().stream().filter(m -> m.group().equals(member.group())).map(Member::code).toList();
        var live = quotes(peers,notes).values();
        store.saveClosingQuotes(live,now.toLocalDate());
        return new Update(live.stream().map(q -> new Live(q.code(),q.quoteTime(),
                EtfObservationStore.premium(q),q.iopv(),q.price())).toList(),notes);
    }

    @Scheduled(cron = "${etf.observations.cron:0 35 15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void archive() {
        LocalDateTime now = LocalDateTime.now(CN);
        if (!scheduled || !ChinaTradingCalendar.isTradingDay(now.toLocalDate())) return;
        try {
            var c = catalog();
            List<String> notes = new ArrayList<>();
            var live = quotes(c.members().keySet(),notes);
            store.saveClosingQuotes(live.values(),now.toLocalDate());
            if (!notes.isEmpty()) log.warn("ETF 收盘行情降级 {}",notes);
            List<String> rotation = new ArrayList<>(c.members().keySet());
            rotation.addAll(c.candidates().values().stream().flatMap(Collection::stream).distinct().toList());
            // 同优先级轮换，优先补没有档案或上次核验最早的产品。
            if (!rotation.isEmpty()) Collections.rotate(rotation, -(int)(now.toLocalDate().toEpochDay() % rotation.size()));
            rotation.sort(Comparator.comparing(code -> {
                Profile known = c.profiles().get(code);
                return known == null ? LocalDateTime.MIN : known.checkedAt();
            }));
            refreshProfiles(rotation,4,c,now);
        } catch (RuntimeException e) {
            log.warn("ETF 收盘归档未完成",e);
        }
    }
}
