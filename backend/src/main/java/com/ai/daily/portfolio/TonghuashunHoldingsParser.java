package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioDTO.ImportPreviewResponse;
import com.ai.daily.portfolio.PortfolioDTO.ImportPreviewRow;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.InstrumentResolver;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 同花顺 / 银河证券持仓多格式解析器（零外部费用、纯确定性规则）。
 *
 * <p>兼容以下真实导出形态：
 * <ol>
 *   <li>同花顺 PC 端「资金股份 → 导出」生成的 GBK/UTF-8 {@code .csv}、{@code .tsv}、{@code .txt} 或制表符 {@code .xls}；</li>
 *   <li>同花顺 / 券商导出的 HTML 表格伪 {@code .xls}；</li>
 *   <li>Excel / WPS 保存的标准 {@code .xlsx}（纯 JDK ZIP + XML 解析，零额外依赖）；</li>
 *   <li>直接复制粘贴的表格文本，或手机同花顺持仓截图提取出的纯文字（即便不含 6 位代码，也可借助本地 5000+ 标的字典按简称反查代码）。</li>
 * </ol>
 */
public final class TonghuashunHoldingsParser {

    private static final Charset GB18030 = Charset.forName("GB18030");
    /** 仅匹配独立 6 位证券代码，排除带小数点/千分位/正负号/百分号的金额与盈亏数字（如 156000.00）。 */
    private static final Pattern SIX_DIGIT_CODE = Pattern.compile("(?<![\\d.,+-])(?:SH|SZ|BJ)?([0135689]\\d{5})(?![\\d.,%])", Pattern.CASE_INSENSITIVE);
    private static final Pattern CASH_PATTERN = Pattern.compile(
            "(?:可用金额|可用资金|资金余额|现金余额|可用余额)\\s*[:：=]?\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)");
    /** 手机同花顺顶部摘要常见简写「可用 逆回购 542.87」（仅用于表头/持仓列表之前的顶部摘要区，避免误命中表格「持仓/可用」）。 */
    private static final Pattern MOBILE_SHORT_CASH_PATTERN = Pattern.compile(
            "(?<![/／持仓])可用(?:\\s*逆回购[▸▶>]?)?\\s*[:：=]?\\s*([0-9][0-9,]*\\.[0-9]+)");
    private static final Pattern HTML_TR = Pattern.compile("(?is)<tr[^>]*>(.*?)</tr>");
    private static final Pattern HTML_CELL = Pattern.compile("(?is)<t[dh][^>]*>(.*?)</t[dh]>");
    private static final Pattern HTML_TAG = Pattern.compile("(?is)<[^>]+>");
    private static final Pattern NUMBER_TOKEN = Pattern.compile("^[+-]?\\d[\\d,]*(?:\\.\\d+)?%?$");

    private static final List<String> CODE_HEADERS = List.of(
            "证券代码", "股票代码", "基金代码", "标的代码", "代码", "code", "symbol");
    private static final List<String> NAME_HEADERS = List.of(
            "证券名称", "股票名称", "基金名称", "证券简称", "标的简称", "名称", "简称", "name");
    private static final List<String> SHARES_HEADERS = List.of(
            "股票余额", "证券数量", "当前持仓", "持仓数量", "实际数量", "持股数量", "持有份额",
            "当前拥股", "总持仓", "余额", "持仓", "数量", "份额", "shares", "quantity");
    private static final List<String> AVAIL_HEADERS = List.of(
            "可用余额", "可用数量", "可卖数量", "可用股份", "可用份额", "可用", "available");
    private static final List<String> COST_HEADERS = List.of(
            "成本价", "参考成本价", "摊薄成本价", "持仓成本价", "买入均价", "持仓均价", "保本价", "均价", "cost");
    private static final List<String> TOTAL_COST_HEADERS = List.of(
            "总成本", "买入成本", "持仓成本", "投入成本", "total_cost");
    private static final List<String> VALUE_HEADERS = List.of(
            "市值", "最新市值", "参考市值", "持仓市值", "资产市值", "当前市值", "market_value");
    private static final List<String> PRICE_HEADERS = List.of(
            "市价", "最新价", "当前价", "参考市价", "现价", "price");

    public record DictEntry(String rawCode, String name, String assetType, String market) {}

    public interface NameLookup {
        Optional<DictEntry> findByCode(String rawCode);
        Optional<DictEntry> findByName(String rawName);
        default List<DictEntry> findCandidatesByName(String rawName) {
            return findByName(rawName).map(List::of).orElse(List.of());
        }
    }

    public static final NameLookup EMPTY_LOOKUP = new NameLookup() {
        @Override
        public Optional<DictEntry> findByCode(String rawCode) {
            return Optional.empty();
        }

        @Override
        public Optional<DictEntry> findByName(String rawName) {
            return Optional.empty();
        }
    };

    private TonghuashunHoldingsParser() {}

    /** 提供可直接下载参考的同花顺标准导入示例 CSV（带 UTF-8 BOM，Excel 双击不乱码）。 */
    public static String sampleCsv() {
        return "\uFEFF证券代码,证券名称,股票余额,可用余额,成本价,参考市值\n"
                + "510300,沪深300ETF,10000,10000,3.850,41200.00\n"
                + "510880,红利ETF,8000,8000,3.020,25600.00\n"
                + "600519,贵州茅台,100,100,1480.000,156000.00\n";
    }

    public static ImportPreviewResponse parseFile(
            byte[] bytes, String filename, InstrumentResolver resolver, NameLookup lookup) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("上传文件为空");
        }
        String lowerName = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        if (isZip(bytes) || lowerName.endsWith(".xlsx")) {
            List<List<String>> grid = parseXlsxGrid(bytes);
            return buildFromGrid(grid, "THS_CSV", "Excel (.xlsx)", null, resolver, lookup);
        }
        String text = decodeText(bytes);
        if (looksLikeHtmlTable(text)) {
            List<List<String>> grid = parseHtmlTableGrid(text);
            BigDecimal cash = extractCashBalance(HTML_TAG.matcher(text).replaceAll(" "));
            return buildFromGrid(grid, "THS_CSV", "同花顺表格 (.xls/HTML)", cash, resolver, lookup);
        }
        String fmt = lowerName.endsWith(".xls") ? "同花顺导出 (.xls 文本)"
                : lowerName.endsWith(".tsv") ? "制表符表格 (.tsv)"
                : lowerName.endsWith(".txt") ? "同花顺文本 (.txt)" : "CSV 表格";
        return parseText(text, "THS_CSV", fmt, resolver, lookup);
    }

    public static ImportPreviewResponse parseText(
            String rawText, String source, String formatHint, InstrumentResolver resolver, NameLookup lookup) {
        if (rawText == null || rawText.isBlank()) {
            throw new IllegalArgumentException("导入内容为空，请上传同花顺导出文件或粘贴持仓内容");
        }
        String cleaned = rawText.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n');
        BigDecimal cash = extractCashBalance(cleaned);

        // 先尝试按结构化表格（CSV / TSV / 空格对齐表）解析
        List<List<String>> grid = parseDelimitedGrid(cleaned);
        HeaderMapping mapping = locateHeader(grid);
        if (mapping != null) {
            String fmt = formatHint != null ? formatHint : "表格文本";
            return buildFromGrid(grid, source, fmt, cash, resolver, lookup);
        }

        // 无表头时，回退到「无表头行 / 手机同花顺 OCR 文本块」智能解析
        return parseUnstructuredBlocks(cleaned, source, formatHint != null ? formatHint : "自由文本/截图文字",
                cash, resolver, lookup);
    }

    // ------------------------------------------------------------------
    // 结构化表格解析
    // ------------------------------------------------------------------

    private record HeaderMapping(
            int headerRowIndex,
            int codeCol,
            int nameCol,
            int sharesCol,
            int availCol,
            int costCol,
            int totalCostCol,
            int valueCol,
            int priceCol
    ) {}

    private static ImportPreviewResponse buildFromGrid(
            List<List<String>> grid,
            String source,
            String formatLabel,
            BigDecimal detectedCash,
            InstrumentResolver resolver,
            NameLookup lookup) {
        BigDecimal cash = detectedCash;
        if (cash == null) {
            StringBuilder headText = new StringBuilder();
            for (int i = 0; i < Math.min(grid.size(), 10); i++) {
                headText.append(String.join(" ", grid.get(i))).append('\n');
            }
            cash = extractCashBalance(headText.toString());
        }

        HeaderMapping header = locateHeader(grid);
        if (header == null) {
            // 可能是无表头的纯数据表格
            StringBuilder joined = new StringBuilder();
            for (List<String> row : grid) {
                joined.append(String.join("\t", row)).append('\n');
            }
            return parseUnstructuredBlocks(joined.toString(), source, formatLabel, cash, resolver, lookup);
        }

        List<ImportPreviewRow> rows = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        int skippedZero = 0;

        for (int i = header.headerRowIndex() + 1; i < grid.size(); i++) {
            List<String> cells = grid.get(i);
            if (isBlankRow(cells) || isSummaryRow(cells)) {
                continue;
            }
            String rawCodeCell = cell(cells, header.codeCol());
            String rawNameCell = cell(cells, header.nameCol());
            String sharesCell = cell(cells, header.sharesCol());
            String availCell = cell(cells, header.availCol());
            String costCell = cell(cells, header.costCol());
            String totalCostCell = cell(cells, header.totalCostCol());
            String valueCell = cell(cells, header.valueCol());
            String priceCell = cell(cells, header.priceCol());

            if (rawCodeCell.isEmpty() && rawNameCell.isEmpty()) {
                continue;
            }

            Long shares = parseLongSafe(sharesCell);
            if (shares != null && shares == 0L) {
                skippedZero++;
                continue;
            }

            ImportPreviewRow built = buildPreviewRow(
                    i + 1,
                    rawCodeCell,
                    rawNameCell,
                    shares,
                    parseLongSafe(availCell),
                    parseDecimalSafe(costCell),
                    parseDecimalSafe(totalCostCell),
                    parseDecimalSafe(valueCell),
                    parseDecimalSafe(priceCell),
                    resolver,
                    lookup);
            if (built != null) {
                rows.add(built);
            }
        }

        if (skippedZero > 0) {
            notices.add("已自动跳过 " + skippedZero + " 条持仓数量为 0 的清仓记录。");
        }
        if (cash != null) {
            notices.add("已从文件摘要区自动识别到可用资金 " + cash.setScale(2, RoundingMode.HALF_UP) + " 元，可在确认前选择是否同步更新。");
        }
        return summarize(source, formatLabel, cash, skippedZero, notices, rows);
    }

    private static HeaderMapping locateHeader(List<List<String>> grid) {
        int scanLimit = Math.min(grid.size(), 15);
        for (int r = 0; r < scanLimit; r++) {
            List<String> row = grid.get(r);
            int codeCol = findCol(row, CODE_HEADERS);
            int nameCol = findCol(row, NAME_HEADERS);
            int sharesCol = findCol(row, SHARES_HEADERS);
            int availCol = findCol(row, AVAIL_HEADERS);
            int costCol = findCol(row, COST_HEADERS);
            int totalCostCol = findCol(row, TOTAL_COST_HEADERS);
            int valueCol = findCol(row, VALUE_HEADERS);
            int priceCol = findCol(row, PRICE_HEADERS);

            int matched = (codeCol >= 0 ? 1 : 0) + (nameCol >= 0 ? 1 : 0)
                    + (sharesCol >= 0 ? 1 : 0) + (costCol >= 0 ? 1 : 0) + (valueCol >= 0 ? 1 : 0);
            if (matched >= 2 && (codeCol >= 0 || nameCol >= 0) && (sharesCol >= 0 || valueCol >= 0)) {
                return new HeaderMapping(r, codeCol, nameCol, sharesCol, availCol, costCol, totalCostCol, valueCol, priceCol);
            }
        }
        return null;
    }

    private static int findCol(List<String> headerRow, List<String> candidates) {
        for (String candidate : candidates) {
            String target = normalizeHeader(candidate);
            for (int c = 0; c < headerRow.size(); c++) {
                String cell = normalizeHeader(headerRow.get(c));
                if (cell.equals(target)) {
                    return c;
                }
            }
        }
        for (String candidate : candidates) {
            String target = normalizeHeader(candidate);
            if (target.length() < 2) continue;
            for (int c = 0; c < headerRow.size(); c++) {
                String cell = normalizeHeader(headerRow.get(c));
                if (cell.contains(target)) {
                    return c;
                }
            }
        }
        return -1;
    }

    private static String normalizeHeader(String raw) {
        if (raw == null) return "";
        return cleanCell(raw).toLowerCase(Locale.ROOT)
                .replace("（", "(").replace("）", ")")
                .replaceAll("\\s+", "");
    }

    // ------------------------------------------------------------------
    // 非结构化文本 / 手机同花顺截图 OCR 文字智能解析
    // ------------------------------------------------------------------

    private static ImportPreviewResponse parseUnstructuredBlocks(
            String text,
            String source,
            String formatLabel,
            BigDecimal cash,
            InstrumentResolver resolver,
            NameLookup lookup) {
        List<String> lines = new ArrayList<>();
        for (String rawLine : text.split("\n")) {
            String trimmed = rawLine.trim();
            if (!trimmed.isEmpty()) {
                lines.add(trimmed);
            }
        }

        List<ImportPreviewRow> rows = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        int skippedZero = 0;

        // 模式 1：逐行含 6 位证券代码且同行带其他列（排除手机多行 OCR 中孤立一行的 100000 股数或同行整万股数）
        int linesWithCode = 0;
        for (String line : lines) {
            if (!isSummaryText(line) && splitFreeTokens(line).size() >= 2
                    && findValidCodeMatcher(line, lookup) != null) {
                linesWithCode++;
            }
        }

        if (linesWithCode > 0) {
            int rowNo = 0;
            for (String line : lines) {
                if (isSummaryText(line) || splitFreeTokens(line).size() < 2) continue;
                Matcher m = findValidCodeMatcher(line, lookup);
                if (m == null) continue;
                rowNo++;
                String rawCode = m.group(1);
                String remainder = (line.substring(0, m.start()) + " " + line.substring(m.end())).trim();
                List<String> tokens = splitFreeTokens(remainder);
                String nameCandidate = extractNameToken(tokens);
                ParsedNumbers nums = inferNumbersFromTokens(tokens, true);
                if (nums.shares() != null && nums.shares() == 0L) {
                    skippedZero++;
                    continue;
                }
                ImportPreviewRow built = buildPreviewRow(
                        rowNo, rawCode, nameCandidate, nums.shares(), nums.availableShares(),
                        nums.avgCost(), null, nums.marketValue(), nums.currentPrice(), resolver, lookup);
                if (built != null) rows.add(built);
            }
        }

        // 模式 2：手机同花顺截图 OCR 纯文字（页面只展示证券名称，不展示 6 位代码）
        if (rows.isEmpty()) {
            NameLookup safeLookup = lookup != null ? lookup : EMPTY_LOOKUP;
            List<MatchedAnchor> anchors = new ArrayList<>();
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (isSummaryText(line)) continue;
                Optional<DictEntry> direct = tryMatchLineAsInstrumentName(line, safeLookup);
                if (direct.isPresent()) {
                    anchors.add(new MatchedAnchor(i, direct.get(), line));
                }
            }

            int rowNo = 0;
            for (int a = 0; a < anchors.size(); a++) {
                MatchedAnchor current = anchors.get(a);
                int nextLineIdx = (a + 1 < anchors.size()) ? anchors.get(a + 1).lineIndex() : Math.min(lines.size(), current.lineIndex() + 8);
                List<String> blockTokens = new ArrayList<>();
                // 同行剩余部分
                String sameLineRest = current.rawLine().replace(current.entry().name(), " ").trim();
                blockTokens.addAll(splitFreeTokens(sameLineRest));
                for (int j = current.lineIndex() + 1; j < Math.min(nextLineIdx, current.lineIndex() + 8); j++) {
                    String ln = lines.get(j);
                    if (isSummaryText(ln)) break;
                    blockTokens.addAll(splitFreeTokens(ln));
                }
                ParsedNumbers nums = inferNumbersFromTokens(blockTokens, false);
                if (nums.shares() != null && nums.shares() == 0L) {
                    skippedZero++;
                    continue;
                }
                rowNo++;
                ImportPreviewRow built = buildPreviewRow(
                        rowNo,
                        current.entry().rawCode(),
                        current.rawName(),
                        nums.shares(),
                        nums.availableShares(),
                        nums.avgCost(),
                        null,
                        nums.marketValue(),
                        nums.currentPrice(),
                        resolver,
                        safeLookup);
                if (built != null) {
                    rows.add(new ImportPreviewRow(
                            built.rowNo(), built.rawCode(), built.instrumentCode(), built.assetType(),
                            built.market(), built.name(), built.assetGroup(), built.shares(),
                            built.availableShares(), built.avgCost(), built.totalCost(),
                            built.brokerMarketValue(),
                            "READY".equals(built.status()) ? "WARNING" : built.status(),
                            "READY".equals(built.status())
                                    ? "已按证券名称自动反查代码并估算份额/成本，请核对无误后确认"
                                    : built.message(),
                            true,
                            built.screenshotPrice(),
                            built.matchedLivePrice(),
                            built.priceDiffPct(),
                            built.candidates()));
                }
            }
            if (!rows.isEmpty()) {
                notices.add("未检测到 6 位代码列，已按证券名称从本地标的库自动反查代码，请逐行核对代码、份额与成本价。");
            }
        }

        if (rows.isEmpty()) {
            notices.add("未识别出有效持仓记录。建议使用同花顺 PC 端「资金股份 → 导出」保存 CSV/XLS 上传，或粘贴含「证券名称/代码、数量、成本价」的表格文本。");
        }
        return summarize(source, formatLabel, cash, skippedZero, notices, rows);
    }

    private record MatchedAnchor(int lineIndex, DictEntry entry, String rawLine) {
        String rawName() {
            List<String> parts = splitFreeTokens(rawLine);
            if (!parts.isEmpty() && !NUMBER_TOKEN.matcher(parts.get(0)).matches()) {
                return parts.get(0);
            }
            return entry.name();
        }
    }

    private static Optional<DictEntry> tryMatchLineAsInstrumentName(String line, NameLookup lookup) {
        if (line == null || line.isBlank()) return Optional.empty();
        // 先试整行
        Optional<DictEntry> whole = lookup.findByName(line);
        if (whole.isPresent()) return whole;
        // 再试首段（空格/制表符/逗号分隔的第 1 列，典型如 "沪深300ETF 45200.00 +3210 10000 4.199"）
        List<String> parts = splitFreeTokens(line);
        if (!parts.isEmpty() && !NUMBER_TOKEN.matcher(parts.get(0)).matches()) {
            Optional<DictEntry> first = lookup.findByName(parts.get(0));
            if (first.isPresent()) return first;
        }
        return Optional.empty();
    }

    private record ParsedNumbers(Long shares, Long availableShares, BigDecimal avgCost,
                                 BigDecimal marketValue, BigDecimal currentPrice) {}

    /**
     * 从自由文本行/手机同花顺四列布局（市值 / 盈亏% / 持仓&可用 / 成本&现价）推断份额与成本价。
     */
    private static ParsedNumbers inferNumbersFromTokens(List<String> tokens, boolean simpleOrderPreferred) {
        List<BigDecimal> unsignedValues = new ArrayList<>();
        List<Long> integerCandidates = new ArrayList<>();
        List<BigDecimal> decimalCandidates = new ArrayList<>();

        for (String raw : tokens) {
            String t = cleanCell(raw);
            if (t.isEmpty() || !NUMBER_TOKEN.matcher(t).matches()) continue;
            if (t.endsWith("%")) continue; // 跳过涨跌幅/盈亏率
            boolean hasExplicitSign = t.startsWith("+") || t.startsWith("-");
            BigDecimal val = parseDecimalSafe(t);
            if (val == null || val.signum() < 0) continue; // 负数通常是浮亏或摊薄负成本，不作份额
            if (hasExplicitSign) continue; // 显式带 + 号在同花顺里几乎总是当日盈亏/浮动盈亏

            unsignedValues.add(val);
            if (!t.contains(".")) {
                long lv = val.longValue();
                if (lv >= 0 && lv <= 100_000_000L) {
                    integerCandidates.add(lv);
                }
            } else {
                decimalCandidates.add(val);
            }
        }

        // 简单行：`代码 名称 10000 3.85` 或 `代码 10000 10000 3.85 4.12`
        if (simpleOrderPreferred && unsignedValues.size() <= 4 && !integerCandidates.isEmpty()) {
            Long shares = integerCandidates.get(0);
            Long avail = integerCandidates.size() >= 2 && integerCandidates.get(1) <= shares
                    ? integerCandidates.get(1) : null;
            BigDecimal cost = !decimalCandidates.isEmpty() ? decimalCandidates.get(0) : null;
            BigDecimal mv = decimalCandidates.size() >= 2
                    ? decimalCandidates.get(decimalCandidates.size() - 1) : null;
            if (cost == null && unsignedValues.size() >= 2) {
                // 成本可能是整数，如茅台 1500
                BigDecimal last = unsignedValues.get(unsignedValues.size() - 1);
                if (last.longValue() != shares || unsignedValues.size() == 2) {
                    cost = last;
                }
            }
            return new ParsedNumbers(shares, avail, cost, mv, null);
        }

        // 复杂多列（典型手机同花顺：市值、持仓、可用、成本价、现价）
        Long shares = null;
        Long avail = null;
        for (Long iv : integerCandidates) {
            if (iv > 0 && iv % 100 == 0) {
                if (shares == null) {
                    shares = iv;
                } else if (avail == null && iv <= shares) {
                    avail = iv;
                }
            }
        }
        if (shares == null && !integerCandidates.isEmpty()) {
            shares = integerCandidates.get(0);
            if (integerCandidates.size() >= 2 && integerCandidates.get(1) <= shares) {
                avail = integerCandidates.get(1);
            }
        }

        BigDecimal marketValue = null;
        BigDecimal avgCost = null;
        BigDecimal currentPrice = null;

        if (shares != null && shares > 0 && !decimalCandidates.isEmpty()) {
            // 找最像「市值」的大额数（约等于 shares * 某个合理单价）
            BigDecimal maxDec = decimalCandidates.stream().max(BigDecimal::compareTo).orElse(null);
            List<BigDecimal> priceLike = new ArrayList<>();
            for (BigDecimal d : decimalCandidates) {
                if (d.compareTo(BigDecimal.ZERO) > 0 && d.compareTo(new BigDecimal("5000")) <= 0) {
                    // 如果 d 远大于单价（如 d == maxDec 且存在其他更小值使得 shares * small ≈ d），把 maxDec 当市值
                    priceLike.add(d);
                }
            }
            if (maxDec != null && decimalCandidates.size() >= 2) {
                for (BigDecimal p : decimalCandidates) {
                    if (p == maxDec || p.signum() <= 0) continue;
                    BigDecimal estMv = p.multiply(BigDecimal.valueOf(shares));
                    if (estMv.signum() > 0) {
                        BigDecimal ratio = maxDec.divide(estMv, 4, RoundingMode.HALF_UP);
                        if (ratio.compareTo(new BigDecimal("0.65")) >= 0 && ratio.compareTo(new BigDecimal("1.45")) <= 0) {
                            marketValue = maxDec;
                            break;
                        }
                    }
                }
            }
            List<BigDecimal> nonMvDecimals = new ArrayList<>();
            for (BigDecimal d : decimalCandidates) {
                if (marketValue != null && d.compareTo(marketValue) == 0) continue;
                nonMvDecimals.add(d);
            }
            if (marketValue != null && nonMvDecimals.size() >= 2) {
                // 手机同花顺正盈亏常不带 '+' 号（如「养殖ETF 3990.00 / 45.30 / 1.148% / 7500 / 0.526 / 0.532」），
                // 先用 市值/份额 反算隐含单价，剔除量级明显偏离单价的盈亏金额，精准识别成本价与现价。
                BigDecimal impliedPrice = marketValue.divide(BigDecimal.valueOf(shares), 4, RoundingMode.HALF_UP);
                BigDecimal bestPrice = null;
                BigDecimal bestPriceDiff = null;
                int bestPriceIdx = -1;
                for (int i = 0; i < nonMvDecimals.size(); i++) {
                    BigDecimal d = nonMvDecimals.get(i);
                    BigDecimal relDiff = d.subtract(impliedPrice).abs()
                            .divide(impliedPrice, 4, RoundingMode.HALF_UP);
                    if (relDiff.compareTo(new BigDecimal("0.08")) <= 0
                            && (bestPriceDiff == null || relDiff.compareTo(bestPriceDiff) < 0)) {
                        bestPriceDiff = relDiff;
                        bestPrice = d;
                        bestPriceIdx = i;
                    }
                }
                List<BigDecimal> unitCostCandidates = new ArrayList<>();
                for (int i = 0; i < nonMvDecimals.size(); i++) {
                    if (i == bestPriceIdx) continue;
                    BigDecimal d = nonMvDecimals.get(i);
                    BigDecimal ratio = d.divide(impliedPrice, 4, RoundingMode.HALF_UP);
                    if (ratio.compareTo(new BigDecimal("0.15")) >= 0
                            && ratio.compareTo(new BigDecimal("6.00")) <= 0) {
                        unitCostCandidates.add(d);
                    }
                }
                if (bestPrice != null && !unitCostCandidates.isEmpty()) {
                    currentPrice = bestPrice;
                    // 同花顺手机布局成本价紧贴现价之前，取最后一个合理单价候选更准确
                    avgCost = unitCostCandidates.get(unitCostCandidates.size() - 1);
                } else {
                    avgCost = nonMvDecimals.get(0);
                    currentPrice = nonMvDecimals.get(1);
                }
            } else if (!nonMvDecimals.isEmpty()) {
                avgCost = nonMvDecimals.get(0);
                if (nonMvDecimals.size() >= 2) {
                    currentPrice = nonMvDecimals.get(1);
                }
            } else if (marketValue != null) {
                avgCost = marketValue.divide(BigDecimal.valueOf(shares), 4, RoundingMode.HALF_UP);
            }
        } else if (!decimalCandidates.isEmpty()) {
            avgCost = decimalCandidates.get(0);
        }

        return new ParsedNumbers(shares, avail, avgCost, marketValue, currentPrice);
    }

    // ------------------------------------------------------------------
    // 行规范化与校验
    // ------------------------------------------------------------------

    private static ImportPreviewRow buildPreviewRow(
            int rowNo,
            String rawCodeInput,
            String rawNameInput,
            Long shares,
            Long availableShares,
            BigDecimal avgCost,
            BigDecimal totalCost,
            BigDecimal brokerMarketValue,
            BigDecimal currentPrice,
            InstrumentResolver resolver,
            NameLookup lookup) {
        NameLookup safeLookup = lookup != null ? lookup : EMPTY_LOOKUP;
        String rawCode = extractSixDigitCode(rawCodeInput);
        String name = cleanCell(rawNameInput);
        boolean resolvedByDict = false;

        if (rawCode == null && !name.isEmpty()) {
            Optional<DictEntry> hit = safeLookup.findByName(name);
            if (hit.isPresent()) {
                rawCode = hit.get().rawCode();
                if (name.isEmpty()) name = hit.get().name();
                resolvedByDict = true;
            }
        }
        if (rawCode != null && name.isEmpty()) {
            Optional<DictEntry> hit = safeLookup.findByCode(rawCode);
            if (hit.isPresent()) {
                name = hit.get().name();
            }
        }

        String instrumentCode = null;
        String assetType = null;
        String market = null;
        if (rawCode != null) {
            InstrumentCode resolved = resolver != null
                    ? resolver.resolve(rawCode)
                    : fallbackResolve(rawCode);
            if (resolved.isIndex()) {
                // 持仓不可能是裸指数；若代码恰与指数撞车（如 000001），强制按个股处理
                resolved = InstrumentCode.stock(rawCode, InstrumentCode.guessMarket(rawCode));
            }
            instrumentCode = resolved.key();
            assetType = resolved.assetType();
            market = resolved.market();
        }

        BigDecimal effectiveCost = avgCost;
        BigDecimal effectiveTotalCost = totalCost;
        List<String> warnings = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        if (rawCode == null) {
            errors.add("未识别到 6 位证券代码（请手动补全）");
        }
        if (shares == null || shares <= 0) {
            errors.add("持仓数量无效（须为正整数）");
        }
        if (effectiveCost == null && effectiveTotalCost != null && shares != null && shares > 0) {
            effectiveCost = effectiveTotalCost.divide(BigDecimal.valueOf(shares), 4, RoundingMode.HALF_UP);
        }
        if (effectiveCost == null && currentPrice != null && currentPrice.signum() > 0) {
            effectiveCost = currentPrice;
            warnings.add("文件缺少成本价，已暂用现价占位，请核对修改");
        } else if (effectiveCost == null && brokerMarketValue != null && shares != null && shares > 0) {
            effectiveCost = brokerMarketValue.divide(BigDecimal.valueOf(shares), 4, RoundingMode.HALF_UP);
            warnings.add("文件缺少成本价，已暂按市值/数量反算占位，请核对修改");
        }
        if (effectiveCost == null || effectiveCost.signum() <= 0) {
            if (effectiveCost != null && effectiveCost.signum() <= 0) {
                warnings.add("检测到摊薄负成本或 0 成本，请核对确认或按需修改为正数成本");
                effectiveCost = new BigDecimal("0.0001");
            } else {
                errors.add("缺少有效成本价");
            }
        }
        if (effectiveTotalCost == null && shares != null && shares > 0 && effectiveCost != null) {
            effectiveTotalCost = effectiveCost.multiply(BigDecimal.valueOf(shares)).setScale(2, RoundingMode.HALF_UP);
        }

        if (name.isEmpty()) {
            name = rawCode != null ? rawCode : "未命名标的";
        }
        String assetGroup = inferAssetGroup(assetType, rawCode, name);

        String status;
        String msg;
        if (!errors.isEmpty()) {
            status = "ERROR";
            msg = String.join("；", errors);
        } else if (!warnings.isEmpty()) {
            status = "WARNING";
            msg = String.join("；", warnings);
        } else {
            status = "READY";
            msg = resolvedByDict ? "已按名称自动匹配代码" : "可导入";
        }

        BigDecimal screenshotPrice = null;
        if (currentPrice != null && currentPrice.signum() > 0) {
            screenshotPrice = currentPrice.setScale(4, RoundingMode.HALF_UP);
        } else if (brokerMarketValue != null && brokerMarketValue.signum() > 0 && shares != null && shares > 0) {
            screenshotPrice = brokerMarketValue.divide(BigDecimal.valueOf(shares), 4, RoundingMode.HALF_UP);
        }

        return new ImportPreviewRow(
                rowNo,
                rawCode,
                instrumentCode,
                assetType,
                market,
                name,
                assetGroup,
                shares,
                availableShares,
                effectiveCost == null ? null : effectiveCost.setScale(4, RoundingMode.HALF_UP),
                effectiveTotalCost,
                brokerMarketValue,
                status,
                msg,
                resolvedByDict,
                screenshotPrice,
                null,
                null,
                List.of());
    }

    public static String inferAssetGroup(String assetType, String rawCode, String name) {
        String text = ((name == null ? "" : name) + " " + (rawCode == null ? "" : rawCode))
                .toUpperCase(Locale.ROOT);
        if (containsAny(text, "国债", "城投债", "信用债", "短融", "货币", "银华日利", "华宝添益", "债ETF", "债券", "可转债")) {
            return "bond";
        }
        if (containsAny(text, "黄金", "上海金", "豆粕", "商品")
                && !containsAny(text, "黄金股", "黄金产业", "金矿")) {
            if (InstrumentCode.ETF.equals(assetType) || text.contains("ETF") || text.contains("LOF")) {
                return "gold";
            }
        }
        if (containsAny(text, "纳指", "纳斯达克", "标普", "恒生", "恒指", "恒科", "中概", "港股", "德国", "日经",
                "印度", "沙特", "东南亚", "QDII", "香港", "道琼斯", "美股")) {
            return "overseas";
        }
        if (containsAny(text, "红利", "低波", "高股息", "自由现金流")) {
            return "dividend";
        }
        if (InstrumentCode.ETF.equals(assetType)) {
            if (containsAny(text, "消费", "白酒", "食品", "饮料", "养殖", "农业", "畜牧", "医药", "医疗",
                    "创新药", "中药", "生物", "旅游", "家电", "酿酒", "农牧")) {
                return "consumer";
            }
            if (containsAny(text, "卫星", "军工", "航空", "航天", "国防", "新能源", "光伏", "电池", "锂电",
                    "汽车", "电动车", "智能车", "机械", "电网", "储能", "工业母机", "低空", "高端装备")) {
                return "manufacturing";
            }
            if (containsAny(text, "地产", "房地产", "煤炭", "有色", "钢铁", "化工", "石油", "油气", "稀土",
                    "建材", "基建", "券商", "证券", "银行", "保险", "金融", "黄金股", "资源", "电力", "公用")) {
                return "cycle";
            }
            if (containsAny(text, "半导体", "芯片", "半导", "人工智能", "AI", "机器人", "通信", "算力",
                    "软件", "计算机", "电子", "传媒", "游戏", "大数据", "云计算", "信创", "5G", "科技", "信息", "互联网")) {
                return "technology";
            }
            if (containsAny(text, "创业板", "创业", "科创", "双创")) {
                return "chinext";
            }
            if (containsAny(text, "沪深300", "中证500", "中证1000", "中证2000", "A500", "A50", "上证50", "宽基")) {
                return "csi300";
            }
            return "csi300";
        }
        return "stock_core";
    }

    private static boolean containsAny(String text, String... keywords) {
        for (String kw : keywords) {
            if (text.contains(kw)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 底层格式解码与读取（CSV / TSV / HTML-XLS / XLSX）
    // ------------------------------------------------------------------

    static String decodeText(byte[] bytes) {
        try {
            String utf8 = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            return utf8.startsWith("\uFEFF") ? utf8.substring(1) : utf8;
        } catch (CharacterCodingException ignored) {
            return new String(bytes, GB18030);
        }
    }

    private static boolean isZip(byte[] bytes) {
        return bytes.length >= 4 && bytes[0] == 0x50 && bytes[1] == 0x4B && bytes[2] == 0x03 && bytes[3] == 0x04;
    }

    private static boolean looksLikeHtmlTable(String text) {
        String head = text.length() > 4000 ? text.substring(0, 4000).toLowerCase(Locale.ROOT) : text.toLowerCase(Locale.ROOT);
        return (head.contains("<table") && head.contains("<tr")) || (head.contains("<html") && head.contains("<td"));
    }

    private static List<List<String>> parseHtmlTableGrid(String html) {
        List<List<String>> rows = new ArrayList<>();
        Matcher trMatcher = HTML_TR.matcher(html);
        while (trMatcher.find()) {
            String trBody = trMatcher.group(1);
            List<String> cells = new ArrayList<>();
            Matcher cellMatcher = HTML_CELL.matcher(trBody);
            while (cellMatcher.find()) {
                String raw = HTML_TAG.matcher(cellMatcher.group(1)).replaceAll(" ");
                raw = raw.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">");
                cells.add(cleanCell(raw));
            }
            if (!cells.isEmpty()) {
                rows.add(cells);
            }
        }
        return rows;
    }

    private static List<List<String>> parseXlsxGrid(byte[] bytes) {
        byte[] sharedStringsBytes = null;
        byte[] firstSheetBytes = null;
        int bestSheetOrder = Integer.MAX_VALUE;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                String lower = name.toLowerCase(Locale.ROOT);
                if ("xl/sharedstrings.xml".equals(lower)) {
                    sharedStringsBytes = zis.readAllBytes();
                } else if (lower.matches("xl/worksheets/sheet\\d+\\.xml")) {
                    int sheetNum = Integer.parseInt(lower.replaceAll("\\D+", ""));
                    if (sheetNum < bestSheetOrder) {
                        bestSheetOrder = sheetNum;
                        firstSheetBytes = zis.readAllBytes();
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("无法读取 .xlsx 文件，请确认未加密损坏：" + e.getMessage());
        }
        if (firstSheetBytes == null) {
            throw new IllegalArgumentException("Excel (.xlsx) 文件中未找到有效工作表");
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();

            List<String> sharedStrings = new ArrayList<>();
            if (sharedStringsBytes != null) {
                Document ssDoc = builder.parse(new ByteArrayInputStream(sharedStringsBytes));
                NodeList siNodes = ssDoc.getElementsByTagName("si");
                for (int i = 0; i < siNodes.getLength(); i++) {
                    sharedStrings.add(cleanCell(extractXlsxTextWithoutPhonetic(siNodes.item(i))));
                }
            }

            Document sheetDoc = builder.parse(new ByteArrayInputStream(firstSheetBytes));
            NodeList rowNodes = sheetDoc.getElementsByTagName("row");
            List<List<String>> grid = new ArrayList<>();
            for (int r = 0; r < rowNodes.getLength(); r++) {
                Element rowEl = (Element) rowNodes.item(r);
                NodeList cellNodes = rowEl.getElementsByTagName("c");
                Map<Integer, String> byCol = new LinkedHashMap<>();
                int maxCol = -1;
                for (int c = 0; c < cellNodes.getLength(); c++) {
                    Element cEl = (Element) cellNodes.item(c);
                    String ref = cEl.getAttribute("r");
                    int colIdx = ref.isEmpty() ? c : excelColIndex(ref);
                    if (colIdx > maxCol) maxCol = colIdx;
                    String type = cEl.getAttribute("t");
                    String value = "";
                    if ("inlineStr".equals(type)) {
                        value = cleanCell(extractXlsxTextWithoutPhonetic(cEl));
                    } else {
                        NodeList vNodes = cEl.getElementsByTagName("v");
                        if (vNodes.getLength() > 0) {
                            String rawV = vNodes.item(0).getTextContent();
                            if ("s".equals(type)) {
                                int idx = Integer.parseInt(rawV.trim());
                                value = idx >= 0 && idx < sharedStrings.size() ? sharedStrings.get(idx) : "";
                            } else {
                                value = cleanCell(rawV);
                            }
                        }
                    }
                    byCol.put(colIdx, value);
                }
                if (maxCol >= 0) {
                    List<String> row = new ArrayList<>(maxCol + 1);
                    for (int col = 0; col <= maxCol; col++) {
                        row.add(byCol.getOrDefault(col, ""));
                    }
                    grid.add(row);
                }
            }
            return grid;
        } catch (Exception e) {
            throw new IllegalArgumentException("解析 Excel (.xlsx) 失败：" + e.getMessage());
        }
    }

    private static int excelColIndex(String cellRef) {
        int col = 0;
        for (int i = 0; i < cellRef.length(); i++) {
            char ch = cellRef.charAt(i);
            if (ch >= 'A' && ch <= 'Z') {
                col = col * 26 + (ch - 'A' + 1);
            } else if (ch >= 'a' && ch <= 'z') {
                col = col * 26 + (ch - 'a' + 1);
            } else {
                break;
            }
        }
        return Math.max(0, col - 1);
    }

    private static List<List<String>> parseDelimitedGrid(String text) {
        String[] lines = text.split("\n");
        int tabLines = 0;
        int commaLines = 0;
        for (int i = 0; i < Math.min(lines.length, 20); i++) {
            if (lines[i].contains("\t")) tabLines++;
            if (lines[i].contains(",")) commaLines++;
        }

        if (tabLines > 0 && tabLines >= commaLines) {
            List<List<String>> grid = new ArrayList<>();
            for (String line : lines) {
                if (line.isBlank()) continue;
                String[] parts = line.split("\t", -1);
                List<String> row = new ArrayList<>(parts.length);
                for (String p : parts) row.add(cleanCell(p));
                grid.add(row);
            }
            return grid;
        }

        if (commaLines > 0) {
            List<List<String>> grid = new ArrayList<>();
            try (CSVParser parser = CSVFormat.DEFAULT.builder()
                    .setIgnoreEmptyLines(true)
                    .setTrim(true)
                    .setAllowMissingColumnNames(true)
                    .build()
                    .parse(new StringReader(text))) {
                for (CSVRecord rec : parser) {
                    List<String> row = new ArrayList<>(rec.size());
                    for (int i = 0; i < rec.size(); i++) {
                        row.add(cleanCell(rec.get(i)));
                    }
                    grid.add(row);
                }
                return grid;
            } catch (IOException ignored) {
                // 回退到按空白切分
            }
        }

        List<List<String>> grid = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            String[] parts = trimmed.split("\\s+");
            List<String> row = new ArrayList<>(parts.length);
            for (String p : parts) row.add(cleanCell(p));
            grid.add(row);
        }
        return grid;
    }

    private static BigDecimal extractCashBalance(String text) {
        if (text == null || text.isBlank()) return null;
        Matcher m = CASH_PATTERN.matcher(text);
        if (m.find()) {
            return parseDecimalSafe(m.group(1));
        }
        // 兜底匹配手机同花顺顶部摘要区的「可用 542.87」（只扫描前 12 行，避免命中下方持仓明细）
        String[] lines = text.split("\n");
        StringBuilder top = new StringBuilder();
        for (int i = 0; i < Math.min(lines.length, 12); i++) {
            top.append(lines[i]).append(' ');
        }
        Matcher shortM = MOBILE_SHORT_CASH_PATTERN.matcher(top.toString());
        if (shortM.find()) {
            return parseDecimalSafe(shortM.group(1));
        }
        return null;
    }

    private static ImportPreviewResponse summarize(
            String source, String formatLabel, BigDecimal cash, int skippedZero,
            List<String> notices, List<ImportPreviewRow> rows) {
        int ready = 0;
        int warn = 0;
        int err = 0;
        for (ImportPreviewRow r : rows) {
            if ("READY".equals(r.status())) ready++;
            else if ("WARNING".equals(r.status())) warn++;
            else err++;
        }
        return new ImportPreviewResponse(source, formatLabel, cash, ready, warn, err, skippedZero, notices, rows);
    }

    private static boolean isBlankRow(List<String> cells) {
        for (String c : cells) {
            if (c != null && !c.isBlank()) return false;
        }
        return true;
    }

    private static boolean isSummaryRow(List<String> cells) {
        String joined = String.join(" ", cells);
        return isSummaryText(joined);
    }

    private static boolean isSummaryText(String text) {
        if (text == null) return false;
        String t = text.trim();
        return t.startsWith("合计") || t.startsWith("总计") || t.startsWith("小计")
                || t.contains("总资产") || t.contains("可用金额") || t.contains("资金余额");
    }

    private static String cell(List<String> cells, int col) {
        if (col < 0 || col >= cells.size()) return "";
        return cleanCell(cells.get(col));
    }

    static String cleanCell(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("=\"") && s.endsWith("\"") && s.length() >= 3) {
            s = s.substring(2, s.length() - 1);
        } else if (s.startsWith("=") && s.length() > 1) {
            s = s.substring(1);
        }
        if ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'"))) {
            if (s.length() >= 2) s = s.substring(1, s.length() - 1);
        } else if (s.startsWith("'")) {
            s = s.substring(1);
        }
        return s.trim();
    }

    private static String extractSixDigitCode(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String cleaned = cleanCell(raw);
        Matcher m = SIX_DIGIT_CODE.matcher(cleaned);
        return m.find() ? m.group(1) : null;
    }

    private static Long parseLongSafe(String raw) {
        BigDecimal d = parseDecimalSafe(raw);
        if (d == null) return null;
        return d.setScale(0, RoundingMode.HALF_UP).longValue();
    }

    private static BigDecimal parseDecimalSafe(String raw) {
        if (raw == null) return null;
        String s = cleanCell(raw).replace(",", "").replace("元", "").replace("股", "").replace("份", "").trim();
        if (s.isEmpty() || "--".equals(s) || "-".equals(s) || "N/A".equalsIgnoreCase(s)) return null;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 仅提取非 &lt;rPh&gt;（拼音注音）子树内的 &lt;t&gt; 文本节点，防止 Excel 中文/日文注音污染单元格值。 */
    private static String extractXlsxTextWithoutPhonetic(org.w3c.dom.Node node) {
        if (node == null) return "";
        StringBuilder sb = new StringBuilder();
        collectXlsxText(node, false, sb);
        return sb.toString();
    }

    private static void collectXlsxText(org.w3c.dom.Node node, boolean inPhonetic, StringBuilder out) {
        if (node == null) return;
        String local = node.getNodeName();
        if (local != null) {
            int colon = local.indexOf(':');
            if (colon >= 0) local = local.substring(colon + 1);
            if ("rPh".equalsIgnoreCase(local) || "phoneticPr".equalsIgnoreCase(local)) {
                return;
            }
            if ("t".equalsIgnoreCase(local) && !inPhonetic) {
                out.append(node.getTextContent());
                return;
            }
        }
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            collectXlsxText(children.item(i), inPhonetic, out);
        }
    }

    /** 扫描同行中的 6 位证券代码，跳过大概率为 6 位整万股数（如 100000 / 300000 / 500000）的伪代码。 */
    private static Matcher findValidCodeMatcher(String line, NameLookup lookup) {
        Matcher m = SIX_DIGIT_CODE.matcher(line);
        while (m.find()) {
            String cand = m.group(1);
            if (isLikelyRoundLotShares(cand, lookup)) {
                continue;
            }
            return m;
        }
        return null;
    }

    private static boolean isLikelyRoundLotShares(String sixDigit, NameLookup lookup) {
        if (sixDigit == null || !sixDigit.endsWith("0000")) return false;
        // 若显式命中本地真实标的字典（如 600000 浦发银行），保留为证券代码
        if (lookup != null && lookup.findByCode(sixDigit).isPresent()) {
            return false;
        }
        // 100000 / 300000 / 500000 / 800000 / 900000 / 000000 及任意 x00000 整十万均非真实证券代码，极大概率为持仓股数
        return sixDigit.endsWith("00000") || sixDigit.matches("^[13589]\\d0000$");
    }

    private static final Pattern THOUSANDS_COMMA_DECIMAL = Pattern.compile("(?<=\\d),(?=\\d{3}(?:,\\d{3})*\\.\\d)");
    private static final Pattern THOUSANDS_COMMA_INTEGER = Pattern.compile("(?<![\\d,])(\\d{1,3}(?:,\\d{3})+)(?![\\d.,])");

    private static List<String> splitFreeTokens(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        // 1) 保留带小数的千分位金额（如 3,990.00 / 1,234,567.89）
        String normalized = THOUSANDS_COMMA_DECIMAL.matcher(text).replaceAll("");
        // 2) 当文本包含空白/制表符/竖线分隔（非纯逗号 CSV）时，同时归一化整数千分位（如 10,000 份）
        if (normalized.indexOf(' ') >= 0 || normalized.indexOf('\t') >= 0 || normalized.indexOf('|') >= 0) {
            Matcher im = THOUSANDS_COMMA_INTEGER.matcher(normalized);
            StringBuffer sb = new StringBuffer();
            while (im.find()) {
                im.appendReplacement(sb, im.group(1).replace(",", ""));
            }
            im.appendTail(sb);
            normalized = sb.toString();
        }
        for (String t : normalized.split("[\\t,，|\\s]+")) {
            String cleaned = cleanCell(t);
            if (!cleaned.isEmpty()) out.add(cleaned);
        }
        return out;
    }

    private static String extractNameToken(List<String> tokens) {
        for (String t : tokens) {
            if (!NUMBER_TOKEN.matcher(t).matches() && t.length() >= 2 && !t.matches("(?i)^(SH|SZ|BJ)$")) {
                return t;
            }
        }
        return "";
    }

    private static InstrumentCode fallbackResolve(String rawCode) {
        if (rawCode.startsWith("5") || rawCode.startsWith("1")) {
            return InstrumentCode.etf(rawCode, rawCode.startsWith("5") ? "SH" : "SZ");
        }
        return InstrumentCode.stock(rawCode, InstrumentCode.guessMarket(rawCode));
    }
}
