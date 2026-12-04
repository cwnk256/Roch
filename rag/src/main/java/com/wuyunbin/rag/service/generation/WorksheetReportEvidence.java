package com.wuyunbin.rag.service.generation;

import com.wuyunbin.rag.dto.RetrievedChunk;
import com.wuyunbin.rag.service.ExcelDocumentParser.NativeRow;
import com.wuyunbin.rag.service.generation.LlmSectionGenerator.DraftClaim;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 以工作簿的实际工作表、行和列核对可直接回答的取值与减法。 */
final class WorksheetReportEvidence {
    private static final String NAME = "(?<sheet>《[^》]+》|「[^」]+」|“[^”]+”|\"[^\"]+\"|[^《》「」“”\",。；;？?:]{1,31}?)";
    private static final String PLACE = "(?<place>中|内|里)?";
    private static final String SUBJECT = "\\s*(?:[,:]|的)\\s*(?:(?:设备)?编号\\s*[:：]?\\s*)?"
            + "(?<entity>[A-Za-z]{1,8}[-_]?[0-9]{1,8}[A-Za-z0-9-]*)\\s*(?:记录|这一?行)?\\s*[, :]?\\s*(?:的)?\\s*(?<detail>.+)";
    private static final String INTRO = "(?:在|于|按|从)?\\s*";
    private static final Pattern NAME_FIRST = Pattern.compile(INTRO + NAME + "\\s*工作表\\s*" + PLACE + SUBJECT);
    private static final Pattern SHEET_FIRST = Pattern.compile(INTRO + "工作表\\s*" + NAME + "\\s*" + PLACE + SUBJECT);
    private static final Pattern OUTPUT_SUFFIX = Pattern.compile("[?。.;,]*(?:(?:请|并)?(?:写出|列出|给出|列)(?:计算)?算式[?。.]*)?$");
    private static final Pattern DIFFERENCE = Pattern.compile("(?:用)?(?<left>[^,;?。]+?)(?:减去?|扣除|[−-])"
            + "(?<right>[^,;?。]+?)(?:后)?(?:的)?(?:差额|差值)?(?:是|为|等于)?多少(?<unit>[^,;?。]*)");
    private static final Pattern CALCULATION = Pattern.compile("(?:(?:用|计算|求出)|(?=.*[,;](?:算出|计算|求出)))"
            + "(?<left>[^,;?。]+?)(?:减去?|扣除|[−-])(?<right>[^,;?。]+?)(?:[,;](?:算出|计算|求出)[^,;?。]+)?(?<unit>)");
    private static final Pattern VALUE_REQUEST = Pattern.compile("(?<column>[^,;?。]+?)(?:是|为)?多少(?<unit>[^,;?。]*)");
    private static final Pattern RANK_REQUEST = Pattern.compile("(?:排|排名|位列)?第几(?:名|位)?|排名(?:是)?多少");
    private static final Pattern HEADER_UNIT = Pattern.compile("(.+?)\\(([^()]+)\\)");
    private static final Pattern NUMBER = Pattern.compile("([+−-]?(?:[0-9]{1,3}(?:,[0-9]{3}){1,4}|[0-9]{1,15})(?:\\.[0-9]{1,8})?)\\s*(.*)");
    private static final Pattern IDENTIFIER_HEADER = Pattern.compile("对象|主体|名称|设备|项目|[\\p{IsHan}]{0,12}编号|样本号|工单号|单据号");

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

    record Request(Set<String> sheets, String entity, String detail) {
        boolean explicitDifference() { return subtraction(detail) != null; }
    }

    private record Table(String documentId, String sheet) {}
    private record Difference(String left, String right, String unit) {}
    private record Column(String label, Unit unit, BigDecimal value) {
        String display() { return decimal(value) + unit.label; }
        BigDecimal baseValue() { return value.multiply(unit.scale); }
    }

    private WorksheetReportEvidence() {}

    static Request parse(String question) {
        if (question == null) return null;
        String normalized = normalize(question).strip();
        var matcher = NAME_FIRST.matcher(normalized);
        boolean nameFirst = matcher.matches();
        if (!nameFirst) {
            matcher = SHEET_FIRST.matcher(normalized);
            if (!matcher.matches()) return null;
        }
        String raw = matcher.group("sheet").strip();
        String name = raw.replaceFirst("^[《「“\"]", "").replaceFirst("[》」”\"]$", "");
        String place = matcher.group("place");
        Set<String> sheets = !nameFirst && raw.equals(name) && place != null ? Set.of(name, name + place) : Set.of(name);
        String detail = OUTPUT_SUFFIX.matcher(compact(matcher.group("detail"))).replaceFirst("");
        return new Request(sheets, matcher.group("entity"), detail);
    }

    static Set<String> requestedSheets(String purpose) {
        return purpose == null ? Set.of() : purpose.lines().map(WorksheetReportEvidence::parse)
                .filter(java.util.Objects::nonNull).flatMap(request -> request.sheets().stream()).collect(Collectors.toUnmodifiableSet());
    }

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
                .filter(row -> !cells(row.text()).isEmpty() && cells(row.text()).getFirst().equalsIgnoreCase(asked.entity())).toList();
        if (matches.size() != 1) return null;
        var row = matches.getFirst();
        String text = statement(asked, row);
        if (text == null) return null;
        String location = row.sheet() + "!" + row.range();
        return verifier.evidenceOptions(selected, question, Integer.MAX_VALUE).citations().values().stream()
                .filter(cite -> table.getKey().documentId().equals(selected.get(cite.source() - 1).documentId())
                        && location.equals(cite.cellLocation()) && row.text().equals(cite.quote()))
                .findFirst().map(cite -> new DraftClaim(text, List.of(cite))).orElse(null);
    }

    private static String statement(Request asked, NativeRow row) {
        var header = cells(row.header());
        var values = cells(row.text());
        if (header.isEmpty() || header.size() != values.size() || !IDENTIFIER_HEADER.matcher(header.getFirst()).matches()) return null;
        String entity = values.getFirst();
        if (RANK_REQUEST.matcher(asked.detail()).matches()) {
            int index = columnIndex("排名", header);
            return index >= 0 && values.get(index).matches("[1-9][0-9]{0,7}") ? entity + " 排名第" + values.get(index) + "名。" : null;
        }
        var difference = subtraction(asked.detail());
        if (difference != null) {
            int left = columnIndex(difference.left(), header);
            int right = columnIndex(difference.right(), header);
            if (left < 0 || right < 0 || left == right) return null;
            var first = readColumn(header.get(left), values.get(left));
            var second = readColumn(header.get(right), values.get(right));
            if (first == null || second == null || !first.unit().dimension.equals(second.unit().dimension)) return null;
            String differenceValue = format(first.baseValue().subtract(second.baseValue()), first.unit(), difference.unit());
            return differenceValue == null ? null : entity + " 的" + first.label() + "减去" + second.label() + "："
                    + first.display() + " − " + second.display() + " = " + differenceValue + "。";
        }
        var single = VALUE_REQUEST.matcher(asked.detail());
        if (!single.matches()) return null;
        int index = columnIndex(single.group("column"), header);
        if (index < 0) return null;
        var value = readColumn(header.get(index), values.get(index));
        if (value == null) return null;
        String display = format(value.baseValue(), value.unit(), single.group("unit"));
        if (display == null) return null;
        return entity + " 的" + value.label().replaceFirst("次数$", "") + (value.unit() == Unit.COUNT ? "" : "为") + display + "。";
    }

    private static Difference subtraction(String detail) {
        var match = DIFFERENCE.matcher(detail);
        if (!match.matches()) {
            match = CALCULATION.matcher(detail);
            if (!match.matches()) return null;
        }
        return new Difference(match.group("left"), match.group("right"), match.group("unit"));
    }

    private static int columnIndex(String requested, List<String> header) {
        int selected = -1;
        for (int index = 1; index < header.size(); index++) {
            String label = compact(header.get(index));
            var annotation = HEADER_UNIT.matcher(label);
            String base = annotation.matches() ? annotation.group(1) : label;
            if (!requested.equals(label) && !requested.equals(base) && !requested.equals(base.replaceFirst("次数$", ""))) continue;
            if (selected >= 0) return -1;
            selected = index;
        }
        return selected;
    }

    private static Column readColumn(String label, String raw) {
        var annotation = HEADER_UNIT.matcher(compact(label));
        Unit headerUnit = null;
        if (annotation.matches()) {
            headerUnit = cellUnit(annotation.group(2), annotation.group(1));
            if (headerUnit == null) return null;
        } else if (label.endsWith("得分")) {
            headerUnit = Unit.POINTS;
        } else if (label.endsWith("次数")) {
            headerUnit = Unit.COUNT;
        } else if (label.matches(".*[件台套个本]数")) {
            headerUnit = Unit.find(label.substring(label.length() - 2, label.length() - 1));
        }
        var number = NUMBER.matcher(normalize(raw));
        if (!number.matches()) return null;
        String unitText = number.group(2).strip();
        Unit unit = unitText.isEmpty() ? headerUnit : cellUnit(unitText, label);
        if (unit == null || headerUnit != null && headerUnit != unit || label.equals("排名")) return null;
        var amount = new BigDecimal(number.group(1).replace(",", "").replace('−', '-'));
        return new Column(label, unit, amount);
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
