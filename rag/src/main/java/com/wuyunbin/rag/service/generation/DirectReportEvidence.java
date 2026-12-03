package com.wuyunbin.rag.service.generation;

import com.wuyunbin.rag.dto.RetrievedChunk;
import com.wuyunbin.rag.service.ExcelDocumentParser.NativeRow;
import com.wuyunbin.rag.service.generation.ClaimVerifier.Citation;
import com.wuyunbin.rag.service.generation.LlmSectionGenerator.DraftClaim;

import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 原文足以逐字段回答的短问题。其余问题由正常生成流程处理。 */
final class DirectReportEvidence {
    private static final String ID = "[A-Za-z]{1,8}[-_]?[0-9]{1,8}[A-Za-z0-9-]*";
    private static final String ENTITY = "(?<entity>" + ID + ")";
    private static final String SITE_ENTITY = "(?<site>[\\p{IsHan}]{0,12})" + ENTITY;
    private static final String ACTION = "(?<action>[\\p{IsHan}]{2,12}?)";
    private static final String STRENGTH = "建议|不建议|必须|务必|应当|须|可以|禁止|严禁|无需|不必";
    private static final String DURATION = "[0-9]+(?:分钟|小时|工作日|天|秒钟|秒)";
    private static final Pattern SCOPE_RESTRICTION = Pattern.compile("排除|只看|仅限|优先采用|作废|草稿|版本|最新版|[0-9]{4}年|"
            + "(?:仅|只)(?:采用|使用|读取|依据|根据)(?!所选|选定|提供|给定|原文|资料)");
    private static final Pattern SOURCE_QUALIFIER = Pattern.compile("如果|除非|前提|示例|演练|仅限|另外|另行|否则|但是|并非");
    private static final Pattern SHEET_REQUEST = Pattern.compile("(?:在)?(?<sheet>[^，,。；;？?]{1,31}?)工作表(?:中|内)?[，,]"
            + ENTITY + "(?:的)?(?<metric>[^，,。；;？?]{1,38})");
    private static final Pattern DEADLINE_STRENGTH = Pattern.compile("(?<role>[\\p{IsHan}]{2,12})的(?<topic>[\\p{IsHan}]{2,12}?)"
            + "(?<verb>登记|复核|上报|处理|确认|提交|检查|回复|通报|签收|响应|到场|验收)(?:时限|期限)(?:是)?(?:多久|多少)"
            + "(?:[，,、]|以及|及)(?:要求|义务)强度(?:是)?什么");
    private static final Pattern NATIVE_SENTENCE = Pattern.compile("[^。！？!?\\r\\n]+[。！？!?]");

    private enum TextQuestion {
        RECURRING_OBLIGATION(ENTITY + "(?:设备)?(?<period>每(?:月|周|日|年))" + ACTION + "(?:的)?(?:要求强度|义务强度)是什么",
                "(?:(?:" + STRENGTH + "){period}{action}{entity}(?:设备)?|{entity}(?:设备)?(?:" + STRENGTH + "){period}{action})",
                "(?=.*{period}).*{action}"),
        CALIBRATION("(?<condition>常规环境)下[，,]?" + ENTITY + "(?:设备)?的固定(?<metric>校准|校验|校正)周期(?:是)?(?:多久|多少天)",
                "{condition}下[，,]?{entity}(?:设备)?(?:(?:" + STRENGTH + "))?(?:按)?每[0-9]+(?:天|日|周|月|年)(?:一次)?的?固定周期{metric}",
                "(?=.*固定周期).*{metric}"),
        POWER("(?<activity>检修|维修)" + ENTITY + "(?:设备)?前(?:的)?强制操作是什么",
                "{activity}{entity}(?:设备)?前(?:必须|务必|应当|须)(?:先)?(?:断电|关闭电源|切断电源|断开电源)",
                "(?=.*前).*{activity}"),
        PROCEDURE(SITE_ENTITY + "(?<condition>[\\p{IsHan}]{2,12}(?:时|期间))(?:如何|怎样)" + ACTION,
                "{site}{entity}(?:在)?{condition}(?:由[\\p{IsHan}]{1,10})?(?:" + STRENGTH + ")(?:逐[箱件批台单条项])?{action}",
                "(?=.*{condition}).*{action}"),
        TEMPERATURE(SITE_ENTITY + "(?:的)?(?<condition>常规冷藏|常规冷冻)温度(?:是)?多少",
                "{site}{entity}(?:的|在)?{condition}(?:期间)?(?:的)?(?:固定)?温度(?:为|是)[+-]?[0-9]+(?:\\.[0-9]+)?(?:摄氏度|℃|°C)",
                "(?=.*{condition}).*温度"),
        RESPONSIBILITY_DEADLINE(SITE_ENTITY + "(?<condition>[\\p{IsHan}]{1,12}(?:前|后))由?谁在多久内" + ACTION,
                "{site}{entity}{condition}(?:由)?[\\p{IsHan}]{1,14}在" + DURATION + "内{action}",
                "(?=.*{condition}).*{action}");

        final Pattern request;
        final String source;
        final String indicator;

        TextQuestion(String request, String source, String indicator) {
            this.request = Pattern.compile(request, Pattern.CASE_INSENSITIVE);
            this.source = source;
            this.indicator = indicator;
        }

        private static Pattern sourcePattern(String template, Matcher asked) {
            var fields = Pattern.compile("\\{([a-z]+)\\}").matcher(template);
            String expression = fields.replaceAll(match -> {
                String field = match.group(1);
                String term = asked.group(field);
                // 文题中“验封”指检查或核验封签。
                String pattern = field.equals("action") && term.equals("验封")
                        ? "(?:验封|(?:核验|检查)封签)" : Pattern.quote(term);
                return Matcher.quoteReplacement(pattern);
            });
            return Pattern.compile(expression, Pattern.CASE_INSENSITIVE);
        }
    }

    private DirectReportEvidence() {}

    static DraftClaim answer(String question, String purpose, List<RetrievedChunk> selected, Set<String> allowed,
                             ClaimVerifier verifier) {
        if (question == null || purpose == null || selected.isEmpty()
                || SCOPE_RESTRICTION.matcher(purpose.replace(question, "")).find()) return null;
        String asked = compact(question).replaceFirst("[？?。]$", "");
        if (asked.length() > 80) return null;
        Matcher sheet = SHEET_REQUEST.matcher(asked);
        if (sheet.matches()) return worksheet(sheet, question, selected, allowed, verifier);
        Matcher deadline = DEADLINE_STRENGTH.matcher(asked);
        if (deadline.matches()) return originalDeadline(deadline, selected, verifier);
        for (TextQuestion rule : TextQuestion.values()) {
            Matcher match = rule.request.matcher(asked);
            if (match.matches()) return originalSentence(rule, match, question, selected, verifier);
        }
        return null;
    }

    private static DraftClaim originalDeadline(Matcher asked, List<RetrievedChunk> selected, ClaimVerifier verifier) {
        String role = asked.group("role");
        String topic = asked.group("topic");
        String verb = asked.group("verb");
        var deadline = Pattern.compile(DURATION + "内(?:完成)?(?:" + Pattern.quote(topic) + ")?" + Pattern.quote(verb));
        var obligation = Pattern.compile(Pattern.quote(role) + "(?:" + STRENGTH + ")[^；;。！？!?]{0,72}"
                + deadline.pattern());
        Map<String, Citation> matches = new LinkedHashMap<>();
        for (int index = 0; index < selected.size(); index++) {
            var source = selected.get(index);
            String name = Objects.toString(source.fileName(), "").toLowerCase(Locale.ROOT);
            if (!name.endsWith(".txt") && !name.endsWith(".docx")) continue;
            String original = verifier.reportNativeText(source.documentId());
            if (original == null) continue;
            var sentences = NATIVE_SENTENCE.matcher(original);
            while (sentences.find()) {
                String quote = sentences.group().strip();
                String normalized = compact(quote);
                if (quote.length() > 1000 || !normalized.contains(role) || !normalized.contains(topic)
                        || !deadline.matcher(normalized).find() || NativeTextSpan.find(source.content(), quote) == null) continue;
                matches.putIfAbsent(normalized, new Citation(index + 1, quote, null, quote));
            }
        }
        if (matches.size() != 1) return null;
        var entry = matches.entrySet().iterator().next();
        if (!obligation.matcher(entry.getKey()).find() || SOURCE_QUALIFIER.matcher(entry.getKey()).find()) return null;
        // 时限后以分号补充的义务强度属于同一句，正文与引文均保留这一限定。
        var citation = entry.getValue();
        return new DraftClaim(citation.quote(), List.of(citation));
    }

    private static DraftClaim originalSentence(TextQuestion rule, Matcher question, String query,
                                                  List<RetrievedChunk> selected, ClaimVerifier verifier) {
        var exact = TextQuestion.sourcePattern(rule.source, question);
        var indicator = TextQuestion.sourcePattern(rule.indicator, question);
        var entity = Pattern.compile("(?<![A-Za-z0-9-])" + Pattern.quote(question.group("entity")) + "(?![A-Za-z0-9-])",
                Pattern.CASE_INSENSITIVE);
        Map<String, Citation> relevant = new LinkedHashMap<>();
        for (Citation cite : verifier.evidenceOptions(selected, query, Integer.MAX_VALUE).citations().values()) {
            if (cite.cellLocation() != null || cite.physicalFacts() != null || cite.ocrTable() != null) continue;
            String normalized = compact(cite.quote());
            if (!entity.matcher(normalized).find() || !indicator.matcher(normalized).find()) continue;
            relevant.putIfAbsent(normalized, cite);
        }
        if (relevant.size() != 1) return null;
        var entry = relevant.entrySet().iterator().next();
        String original = entry.getKey().replaceFirst("[。.!！]$", "");
        if (!exact.matcher(original).matches() || SOURCE_QUALIFIER.matcher(original).find()) return null;
        Citation cite = entry.getValue();
        return new DraftClaim(cite.quote(), List.of(cite));
    }

    private static DraftClaim worksheet(Matcher asked, String question, List<RetrievedChunk> selected, Set<String> allowed,
                                         ClaimVerifier verifier) {
        String sheet = asked.group("sheet").replaceFirst("^[《「“]", "").replaceFirst("[》」”]$", "");
        String entity = asked.group("entity");
        // 资料范围内的其他工作簿也可能有同名工作表或同行编号，必须先排除歧义。
        Map<String, NativeRow> matches = new LinkedHashMap<>();
        for (String document : allowed) {
            for (NativeRow row : verifier.reportWorksheetRows(document)) {
                if (!row.sheet().equals(sheet) || row.header().equals(row.text())) continue;
                var values = cells(row.text());
                if (!values.isEmpty() && values.getFirst().equalsIgnoreCase(entity)) {
                    matches.put(document + "\n" + row.range(), row);
                }
            }
        }
        if (matches.size() != 1) return null;
        var match = matches.entrySet().iterator().next();
        var physical = match.getValue();
        String answer = cellAnswer(asked.group("metric"), physical);
        if (answer == null) return null;
        String citationLocation = physical.sheet() + "!" + physical.range();
        for (Citation cite : verifier.evidenceOptions(selected, question, Integer.MAX_VALUE).citations().values()) {
            String document = selected.get(cite.source() - 1).documentId();
            if (match.getKey().equals(document + "\n" + physical.range())
                    && Objects.equals(cite.cellLocation(), citationLocation) && cite.quote().equals(physical.text())) {
                var passage = new StructuredEvidence.Passage(cite.quote(), cite.nativeContext(), cite.nativeContext(), false);
                return StructuredEvidence.insufficiency(answer, List.of(passage)) == null
                        ? new DraftClaim(answer, List.of(cite)) : null;
            }
        }
        return null;
    }

    private static String cellAnswer(String metric, NativeRow row) {
        var header = cells(row.header());
        var values = cells(row.text());
        if (header.size() != values.size() || header.isEmpty()
                || !header.getFirst().matches("对象|主体|名称|设备(?:编号)?|编号|项目(?:编号)?")) return null;
        int column = -1;
        for (int index = 1; index < header.size(); index++) {
            String label = header.get(index);
            boolean requested = switch (label) {
                case "排名" -> metric.matches("(?:排|排名|位列)?第几(?:名|位)?|排名(?:是)?多少");
                default -> label.endsWith("得分") && metric.matches(Pattern.quote(label) + "(?:是)?多少(?:分)?")
                        || label.endsWith("次数") && metric.matches(Pattern.quote(label.replaceFirst("次数$", "")) + "(?:次数(?:是)?)?多少(?:次)?");
            };
            if (!requested) continue;
            if (column >= 0) return null;
            column = index;
        }
        if (column < 0) return null;
        String label = header.get(column);
        String value = values.get(column);
        String entity = values.getFirst();
        if (label.equals("排名") && value.matches("[1-9][0-9]{0,7}")) return entity + " 排名第" + value + "名。";
        if (label.endsWith("得分") && value.matches("-?[0-9]{1,10}(?:\\.[0-9]{1,8})?")) return entity + " 的" + label + "为" + value + "分。";
        if (label.endsWith("次数") && value.matches("[0-9]{1,10}")) return entity + " " + label.replaceFirst("次数$", "") + value + "次。";
        return null;
    }

    private static List<String> cells(String row) {
        String text = row.strip();
        return text.startsWith("|") && text.endsWith("|")
                ? java.util.Arrays.stream(text.substring(1, text.length() - 1).split("\\|", -1)).map(String::strip).toList()
                : List.of();
    }

    private static String compact(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("(?U)\\s+", "");
    }
}
