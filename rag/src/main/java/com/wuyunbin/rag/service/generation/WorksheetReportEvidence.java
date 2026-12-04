package com.wuyunbin.rag.service.generation;

import com.wuyunbin.rag.dto.RetrievedChunk;
import com.wuyunbin.rag.service.ExcelDocumentParser.NativeRow;
import com.wuyunbin.rag.service.generation.LlmSectionGenerator.DraftClaim;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 以工作簿的实际工作表、行和列核对可直接回答的取值与减法。 */
final class WorksheetReportEvidence {
    private static final String QUOTED = "《[^》]+》|「[^」]+」|“[^”]+”|\"[^\"]+\"";
    private static final String NAME = "(?<sheet>" + QUOTED + "|[^《》「」“”\",。；;？?:]{1,31}?)";
    private static final String LOOKUP_ACTION = "(?:\\s*(?:(?:分别|逐项|依次)\\s*)?(?:核对|核查|复核|确认|查询|查看|查找|查阅|读取|列出|回答))?";
    private static final String PLACE = "(?:(?<place>中|内|里)" + LOOKUP_ACTION + ")?";
    private static final Pattern SUBJECT = Pattern.compile("\\s*(?:[,:]|的)\\s*(?:(?<qualifier>[\\p{IsHan}]{1,18})\\s*[:：]?\\s*)?"
            + "(?<entity>[A-Za-z]{1,8}[-_]?[0-9]{1,8}[A-Za-z0-9-]*|[0-9]{1,20})\\s*(?:记录|这一?行)?\\s*[, :]?\\s*(?:的)?\\s*(?<detail>.+)");
    private static final String INTRO = "(?:请\\s*)?(?:在|于|按|从)?\\s*";
    private static final String SHEET_END = "(?=\\s*(?:[,:]|的))";
    private static final Pattern NAME_FIRST = Pattern.compile(INTRO + NAME + "\\s*工作表\\s*" + PLACE + SHEET_END);
    private static final Pattern SHEET_FIRST = Pattern.compile(INTRO + "工作表\\s*" + NAME + "\\s*" + PLACE + SHEET_END);
    private static final Pattern QUOTED_REFERENCES = Pattern.compile("工作表\\s*(?<after>" + QUOTED + ")|(?<before>" + QUOTED + ")\\s*工作表");
    private static final Pattern OUTPUT_SUFFIX = Pattern.compile("[?。.;,]*(?:(?:请|并)?(?:写出|列出|给出|列)(?:计算)?算式[?。.]*)?$");
    private static final Pattern DIFFERENCE = Pattern.compile("(?:用)?(?<left>[^,;?。]+?)(?:减去?|扣除|[−-])"
            + "(?<right>[^,;?。]+?)(?:后)?(?:的)?(?:差额|差值)?(?:是|为|等于)?多少(?<unit>[^,;?。]*)");
    private static final Pattern CALCULATION = Pattern.compile("(?:(?:用|计算|求出)|(?=.*[,;](?:算出|计算|求出)))"
            + "(?<left>[^,;?。]+?)(?:减去?|扣除|[−-])(?<right>[^,;?。]+?)(?:[,;](?:算出|计算|求出)[^,;?。]+)?(?<unit>)");
    private static final Pattern VALUE_REQUEST = Pattern.compile("(?<column>[^,;?。]+?)(?:的原值|的值)?(?:是|为)?"
            + "(?:多少(?<unit>[^,;?。]*)|什么|哪(?:一种|种|一类))");
    private static final Pattern RANK_REQUEST = Pattern.compile("(?:排|排名|位列)?第几(?:名|位)?|排名(?:是)?多少");
    private static final Pattern HEADER_UNIT = Pattern.compile("(.+?)\\(([^()]+)\\)");
    private static final Pattern NUMBER = Pattern.compile("([+−-]?(?:[0-9]{1,3}(?:,[0-9]{3}){1,4}|[0-9]{1,15})(?:\\.[0-9]{1,8})?)\\s*(.*)");
    private static final String KEY_SUFFIX = "(?:编号|标识|编码|代码|号|(?i:ID))";
    private static final String KEY_NOUN = "(?:批次|批号|样本号|工单号|单据号|序列号|序号)";
    private static final Pattern IDENTIFIER_HEADER = Pattern.compile("对象|主体|名称|设备|项目|[\\p{IsHan}]{0,12}(?:"
            + KEY_SUFFIX + "|" + KEY_NOUN + KEY_SUFFIX + "?)");
    private static final Pattern COUNT_LABEL = Pattern.compile(".*([^总整小系因比倍指参分复代约负正常偶奇质实虚素\\P{IsHan}])数");

    private enum Unit {
        POINTS("分", "score", "1"), COUNT("次", "occurrence", "1"), PIECES("件", "piece", "1"),
        DEVICES("台", "device", "1"), SETS("套", "set", "1"), ITEMS("个", "item", "1"), BOOKS("本", "book", "1"),
        YUAN("元", "CNY", "1"), THOUSAND_YUAN("千元", "CNY", "1000"), TEN_THOUSAND_YUAN("万元", "CNY", "10000"),
        HUNDRED_MILLION_YUAN("亿元", "CNY", "100000000"),
        MILLIGRAM("毫克", "mass", "0.001", "mg"), GRAM("克", "mass", "1", "g"),
        KILOGRAM("千克", "mass", "1000", "kg", "公斤"), TONNE("吨", "mass", "1000000", "t"),
        MILLILITRE("毫升", "volume", "0.001", "mL", "ml"), LITRE("升", "volume", "1", "L", "l"),
        WH("瓦时", "energy", "1", "Wh"), KWH("千瓦时", "energy", "1000", "kWh"),
        WATT("瓦", "power", "1", "W"), KILOWATT("千瓦", "power", "1000", "kW"),
        SECOND("秒", "duration", "1", "秒钟", "s"), MINUTE("分钟", "duration", "60", "min"),
        HOUR("小时", "duration", "3600", "h"), DAY("天", "duration", "86400", "d"),
        CELSIUS("摄氏度", "temperature", "1", "°C");

        final String label;
        final String dimension;
        final BigDecimal scale;
        final List<String> aliases;

        Unit(String label, String dimension, String scale, String... aliases) {
            this.label = label;
            this.dimension = dimension;
            this.scale = new BigDecimal(scale);
            this.aliases = List.of(aliases);
        }

        static Unit find(String label) {
            return Arrays.stream(values()).filter(unit -> unit.label.equals(label) || unit.aliases.contains(label))
                    .findFirst().orElse(null);
        }
    }

    record Request(Set<String> sheets, String qualifier, String entity, String detail) {
        boolean explicitDifference() { return subtraction(detail) != null; }
        boolean explicitLookup() { return RANK_REQUEST.matcher(detail).matches() || VALUE_REQUEST.matcher(detail).matches(); }
    }

    private record SheetPrefix(int end, Set<String> sheets) {}
    private record Table(String documentId, String sheet) {}
    private record RowKey(NativeRow row, int column) {}
    private record Difference(String left, String right, String unit) {}
    private record Column(String label, String symbol, Unit unit, BigDecimal value) {
        String display() { return decimal(value) + symbol; }
        BigDecimal baseValue() { return value.multiply(unit.scale); }
    }

    private WorksheetReportEvidence() {}

    static Request parse(String question) {
        if (question == null) return null;
        String normalized = normalize(question).strip();
        if (quotedSheets(normalized).size() > 1) return null;
        var prefix = sheetPrefix(normalized);
        if (prefix == null) return null;
        var subject = SUBJECT.matcher(normalized.substring(prefix.end()));
        if (!subject.matches()) return null;
        String detail = OUTPUT_SUFFIX.matcher(compact(subject.group("detail"))).replaceFirst("");
        return new Request(prefix.sheets(), java.util.Objects.toString(subject.group("qualifier"), ""), subject.group("entity"), detail);
    }

    private static SheetPrefix sheetPrefix(String normalized) {
        var matcher = NAME_FIRST.matcher(normalized);
        boolean nameFirst = matcher.lookingAt();
        if (!nameFirst) {
            matcher = SHEET_FIRST.matcher(normalized);
            if (!matcher.lookingAt()) return null;
        }
        String raw = matcher.group("sheet").strip();
        String name = unquote(raw);
        String place = matcher.group("place");
        Set<String> sheets = !nameFirst && raw.equals(name) && place != null ? Set.of(name, name + place) : Set.of(name);
        return new SheetPrefix(matcher.end(), sheets);
    }

    private static Set<String> quotedSheets(String text) {
        return QUOTED_REFERENCES.matcher(text).results().map(match -> unquote(
                match.group("after") == null ? match.group("before") : match.group("after")))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    static Set<String> requestedSheets(String purpose, List<RetrievedChunk> candidates) {
        if (purpose == null) return Set.of();
        String prompt = normalize(purpose);
        Set<String> named = quotedSheets(prompt);
        for (var candidate : candidates) {
            if (candidate.section() == null || candidate.section().isBlank()) continue;
            String sheet = normalize(candidate.section());
            if (!belongsToSheet(candidate, Set.of(sheet))) continue;
            String label = Pattern.quote(sheet);
            var mention = Pattern.compile("(?:(?<![\\p{L}\\p{N}_-])|(?<=[在于按从和与及]))" + label + "\\s*工作表"
                    + "|工作表\\s*" + label + "(?=$|\\s*(?:中|内|里|[,:。]|的))");
            if (mention.matcher(prompt).find()) named.add(sheet);
        }
        return named;
    }

    private static String unquote(String name) { return name.replaceFirst("^[《「“\"]", "").replaceFirst("[》」”\"]$", ""); }

    static boolean belongsToSheet(RetrievedChunk source, Set<String> sheets) {
        String file = java.util.Objects.toString(source.fileName(), "").toLowerCase(Locale.ROOT);
        return (file.endsWith(".xlsx") || file.endsWith(".xls")) && source.section() != null
                && sheets.contains(normalize(source.section()));
    }

    static DraftClaim answer(Request asked, String question, List<RetrievedChunk> selected, Set<String> allowed, ClaimVerifier verifier) {
        if (selected.isEmpty()) return null;
        var tables = new LinkedHashMap<Table, List<NativeRow>>();
        for (String document : allowed) {
            verifier.reportWorksheetRows(document).stream().filter(row -> asked.sheets().contains(normalize(row.sheet())))
                    .collect(Collectors.groupingBy(NativeRow::sheet))
                    .forEach((sheet, rows) -> tables.put(new Table(document, sheet), rows));
        }
        if (tables.size() != 1) return null;
        var table = tables.entrySet().iterator().next();
        var matches = table.getValue().stream().filter(row -> !row.header().equals(row.text()))
                .flatMap(row -> matchingKeys(asked, row).stream()).toList();
        if (matches.size() != 1) return null;
        var key = matches.getFirst();
        var row = key.row();
        String text = statement(asked, row, key.column());
        if (text == null) return null;
        String location = row.sheet() + "!" + row.range();
        return verifier.evidenceOptions(selected, question, Integer.MAX_VALUE).citations().values().stream()
                .filter(cite -> table.getKey().documentId().equals(selected.get(cite.source() - 1).documentId())
                        && location.equals(cite.cellLocation()) && row.text().equals(cite.quote()))
                .findFirst().map(cite -> new DraftClaim(text, List.of(cite))).orElse(null);
    }

    private static List<RowKey> matchingKeys(Request asked, NativeRow row) {
        var header = cells(row.header());
        var values = cells(row.text());
        if (header.isEmpty() || header.size() != values.size()) return List.of();
        var matches = new java.util.ArrayList<RowKey>();
        for (int index = 0; index < header.size(); index++) {
            if (matchesKeyHeader(asked.qualifier(), compact(header.get(index)))
                    && normalize(values.get(index)).equalsIgnoreCase(asked.entity())) matches.add(new RowKey(row, index));
        }
        return matches;
    }

    private static boolean matchesKeyHeader(String qualifier, String header) {
        boolean key = IDENTIFIER_HEADER.matcher(header).matches();
        if (qualifier.isEmpty()) return key;
        if (qualifier.equals("编号")) return key;
        String stem = header.replaceFirst(KEY_SUFFIX + "$", "");
        // 正式列名可以在键名词前加业务限定，普通列名仍须完整匹配。
        return qualifier.equals(header) || qualifier.equals(stem)
                || key && qualifier.matches(KEY_NOUN) && (header.endsWith(qualifier) || stem.endsWith(qualifier));
    }

    private static String statement(Request asked, NativeRow row, int keyColumn) {
        var header = cells(row.header());
        var values = cells(row.text());
        String entity = values.get(keyColumn);
        if (RANK_REQUEST.matcher(asked.detail()).matches()) {
            int index = columnIndex("排名", header, keyColumn);
            return index >= 0 && values.get(index).matches("[1-9][0-9]{0,7}") ? entity + " 排名第" + values.get(index) + "名。" : null;
        }
        var difference = subtraction(asked.detail());
        if (difference != null) {
            int left = columnIndex(difference.left(), header, keyColumn);
            int right = columnIndex(difference.right(), header, keyColumn);
            if (left < 0 || right < 0 || left == right) return null;
            var first = readColumn(header.get(left), values.get(left));
            var second = readColumn(header.get(right), values.get(right));
            if (first == null || second == null) return null;
            String differenceValue = differenceValue(first, second, difference.unit());
            return differenceValue == null ? null : entity + " 的" + first.label() + "减去" + second.label() + "："
                    + first.display() + " − " + second.display() + " = " + differenceValue + "。";
        }
        var single = VALUE_REQUEST.matcher(asked.detail());
        if (!single.matches()) return null;
        int index = columnIndex(single.group("column"), header, keyColumn);
        if (index < 0) return null;
        String label = header.get(index);
        String display = originalValue(label, values.get(index), java.util.Objects.toString(single.group("unit"), ""));
        if (display == null) return null;
        if (label.endsWith("次数") && display.endsWith("次")) return entity + " 的" + label.replaceFirst("次数$", "") + display + "。";
        return entity + " 的" + label + "为" + display + "。";
    }

    private static Difference subtraction(String detail) {
        var match = DIFFERENCE.matcher(detail);
        if (!match.matches()) {
            match = CALCULATION.matcher(detail);
            if (!match.matches()) return null;
        }
        return new Difference(match.group("left"), match.group("right"), match.group("unit"));
    }

    private static int columnIndex(String requested, List<String> header, int keyColumn) {
        int selected = -1;
        String name = unquote(requested);
        for (int index = 0; index < header.size(); index++) {
            if (index == keyColumn) continue;
            String label = compact(header.get(index));
            var annotation = HEADER_UNIT.matcher(label);
            String base = annotation.matches() ? annotation.group(1) : label;
            if (!name.equals(label) && !name.equals(base) && !name.equals(base.replaceFirst("次数$", ""))) continue;
            if (selected >= 0) return -1;
            selected = index;
        }
        return selected;
    }

    private static String headerUnit(String label) {
        var annotation = HEADER_UNIT.matcher(compact(label));
        if (annotation.matches()) return annotation.group(2);
        if (label.endsWith("得分")) return "分";
        var count = COUNT_LABEL.matcher(label);
        return count.matches() ? count.group(1) : "";
    }

    private static String originalValue(String label, String raw, String requested) {
        if (raw.isBlank()) return null;
        var number = NUMBER.matcher(normalize(raw));
        if (!number.matches()) return requested.isEmpty() ? raw : null;
        String cellSymbol = number.group(2).strip();
        String statedUnit = headerUnit(label);
        String originalUnit = cellSymbol.isEmpty() ? statedUnit : cellSymbol;
        if (!cellSymbol.isEmpty() && !statedUnit.isEmpty() && !sameUnit(label, statedUnit, cellSymbol)) {
            return requested.isEmpty() ? raw : null;
        }
        if (!requested.isEmpty() && (originalUnit.isEmpty() || !sameUnit(label, originalUnit, requested))) return null;
        return cellSymbol.isEmpty() ? raw + statedUnit : raw;
    }

    private static boolean sameUnit(String label, String first, String second) {
        Unit unit = cellUnit(first, label);
        return first.equals(second) || unit != null && unit == cellUnit(second, label);
    }

    private static Column readColumn(String label, String raw) {
        String headerSymbol = headerUnit(label);
        var number = NUMBER.matcher(normalize(raw));
        if (!number.matches()) return null;
        String unitText = number.group(2).strip();
        String symbol = unitText.isEmpty() ? headerSymbol : unitText;
        if (symbol.isEmpty() || !symbol.matches("[\\p{L}%°]{1,8}") || label.equals("排名")
                || !headerSymbol.isEmpty() && !sameUnit(label, headerSymbol, symbol)) return null;
        Unit unit = cellUnit(symbol, label);
        if (unit == null && (symbol.equals("分") || symbol.equals("%") || symbol.equals("百分点"))) return null;
        var amount = new BigDecimal(number.group(1).replace(",", "").replace('−', '-'));
        return new Column(label, unit == null ? symbol : unit.label, unit, amount);
    }

    private static String differenceValue(Column first, Column second, String requested) {
        if (first.unit() == null || second.unit() == null) {
            // 未收录换算关系的单位只允许同名的原单位减法。
            return first.unit() == second.unit() && first.symbol().equals(second.symbol())
                    && (requested.isEmpty() || requested.equals(first.symbol()))
                    ? decimal(first.value().subtract(second.value())) + first.symbol() : null;
        }
        if (!first.unit().dimension.equals(second.unit().dimension)) return null;
        return format(first.baseValue().subtract(second.baseValue()), first.unit(), requested);
    }

    private static Unit cellUnit(String unit, String label) {
        if (!unit.equals("分")) return Unit.find(unit);
        // “分”既可指分数也可指分钟，需由明确的列名消歧。
        boolean score = label.matches(".*(?:分数|得分|评分|积分).*");
        boolean duration = label.matches(".*(?:用时|时长|时限|耗时|时间|周期|间隔).*");
        return score == duration ? null : score ? Unit.POINTS : Unit.MINUTE;
    }

    private static String format(BigDecimal base, Unit original, String requested) {
        Unit unit = requested.isEmpty() ? original : Unit.find(requested);
        if (unit == null || !unit.dimension.equals(original.dimension)) return null;
        try {
            return decimal(base.divide(unit.scale)) + unit.label;
        } catch (ArithmeticException nonTerminating) {
            return null;
        }
    }

    private static List<String> cells(String row) {
        String text = row.strip();
        return text.startsWith("|") && text.endsWith("|")
                ? Arrays.stream(text.substring(1, text.length() - 1).split("\\|", -1)).map(String::strip).toList() : List.of();
    }

    private static String decimal(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }
    private static String compact(String text) { return normalize(text).replaceAll("(?U)\\s+", ""); }
    private static String normalize(String text) { return Normalizer.normalize(text, Normalizer.Form.NFKC); }
}
