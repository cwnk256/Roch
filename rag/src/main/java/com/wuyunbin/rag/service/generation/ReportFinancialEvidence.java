package com.wuyunbin.rag.service.generation;

import com.wuyunbin.rag.dto.RetrievedChunk;
import com.wuyunbin.rag.service.generation.ClaimVerifier.Citation;
import com.wuyunbin.rag.service.generation.LlmSectionGenerator.DraftClaim;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** 从有项目标题和明确季度的原始文本取出单值财务记录。 */
final class ReportFinancialEvidence {
    private static final String AMOUNT = "([0-9]{1,15}(?:\\.[0-9]{1,8})?)(亿元|万元|千元|元)(?=[，。；,;]|$)";
    private static final String BUDGET = "(?:季度)?总?预算";
    private static final Pattern PROJECT_TITLE = Pattern.compile("^(?:#{1,6}\\s+)?([\\p{IsHan}A-Za-z0-9· -]{2,60}项目)\\s*[｜|：:]");
    private static final Pattern SOURCE_LINE = Pattern.compile("[^\\r\\n]+");
    private static final Pattern QUARTER = Pattern.compile("([0-9]{4}年)第?([一二三四1-4])季度");
    private static final Pattern RELATIVE_QUARTER = Pattern.compile("本季度|本季|当季");
    private static final Pattern REMAINDER = Pattern.compile("调整后总?预算(?:金额)?\\s*(?:减去?|[-－−])\\s*实际支付");
    private static final Pattern CONVERSION = Pattern.compile("折合(?:多少)?万元|换算(?:为|成)?万元");
    private static final Pattern UNCERTAIN = Pattern.compile("预计|估算|估计|可能|计划|暂定|假设|假如|拟|约为|大约|至少|最多|截至|"
            + "其中|部分|小计|单项|未发生|未有|没有|否认|并非|不属于|不是|不实|有误|错误|更正|示例|不含|扣除|不计入|低于|高于|超过|若|前提|仅在");
    private static final Pattern UNSUPPORTED_SCOPE = Pattern.compile("比较|对比|剔除|排除|仅限|只看|仅使用|修订前后|其他项目|跨季度|明细");

    private enum Field {
        ORIGINAL("原预算", "原(?:核定)?" + BUDGET + "(?:为|是|[:：])" + AMOUNT),
        CHANGE("预算调增额", BUDGET + "调增" + AMOUNT),
        ADJUSTED("调整后总预算", "调整后" + BUDGET + "(?:为|是|[:：])" + AMOUNT),
        PAID("实际支付", "(?<!未计入)(?<!未)(?<!非)实际支付(?:金额)?(?:为|是|人民币|[:：])*" + AMOUNT),
        COMMITTED("已签约未支付", "已签约未支付(?:款|金额)?(?:为|是|[:：])*" + AMOUNT),
        UNFILED("实际支付金额无法确定", "(?:付款|支付)数据(?:尚未|未)归档");

        final String label;
        final Pattern pattern;

        Field(String label, String pattern) {
            this.label = label;
            this.pattern = Pattern.compile(pattern);
        }
    }

    private record Fact(String project, String quarter, Field field, BigDecimal yuan, Citation citation,
                        boolean excludedFromPaid) {
        String scope() { return project + quarter; }
    }

    private ReportFinancialEvidence() {}

    static List<DraftClaim> answers(String question, String purpose, List<RetrievedChunk> selected, ClaimVerifier verifier) {
        if (question == null || purpose == null || !(question.contains("预算") || question.contains("实际支付"))
                || UNSUPPORTED_SCOPE.matcher(purpose).find()) return List.of();
        List<Field> requested = requestedFields(question);
        if (requested.isEmpty()) return List.of();
        List<Fact> recorded = new ArrayList<>();
        for (int index = 0; index < selected.size(); index++) {
            var source = selected.get(index);
            if (Objects.toString(source.fileName(), "").toLowerCase(Locale.ROOT).endsWith(".txt")) {
                collect(source, verifier.reportNativeText(source.documentId()), index + 1, purpose, recorded);
            }
        }
        var projects = recorded.stream().map(Fact::project).distinct().toList();
        if (projects.size() != 1) return List.of();
        var explicit = quarters(question);
        if (explicit.size() > 1 || explicit.isEmpty() && !RELATIVE_QUARTER.matcher(question).find()) return List.of();
        var possible = explicit.isEmpty() ? recorded.stream().filter(fact -> requested.contains(fact.field()))
                .map(Fact::quarter).distinct().toList() : explicit;
        if (possible.size() != 1) return List.of();
        String period = possible.getFirst();
        var scoped = recorded.stream().filter(fact -> fact.quarter().equals(period)).toList();

        if (REMAINDER.matcher(question).find()) {
            var budget = unique(scoped, Field.ADJUSTED, ignored -> true);
            var payment = unique(scoped, Field.PAID, ignored -> true);
            if (budget == null || payment == null || !question.contains("万元")) return List.of();
            String formula = inTenThousands(budget.yuan()) + " − " + inTenThousands(payment.yuan())
                    + " = " + inTenThousands(budget.yuan().subtract(payment.yuan()));
            return List.of(new DraftClaim(budget.scope() + "预算差额（调整后总预算减实际支付）："
                    + formula + "。", List.of(budget.citation(), payment.citation())));
        }

        List<DraftClaim> answers = new ArrayList<>();
        for (Field field : requested) {
            var fact = unique(scoped, field, candidate -> field != Field.COMMITTED
                    || !question.contains("计入实际支付") || candidate.excludedFromPaid());
            if (fact == null) {
                boolean requestsReason = question.contains("说明原因") && question.contains("不能确定");
                if (field == Field.PAID && requestsReason && scoped.stream().noneMatch(entry -> entry.field() == Field.PAID)) {
                    var gap = unique(scoped, Field.UNFILED, ignored -> true);
                    if (gap != null) {
                        answers.add(new DraftClaim(gap.scope() + "实际支付金额无法确定，付款数据尚未归档。", List.of(gap.citation())));
                        continue;
                    }
                }
                return List.of();
            }
            boolean useYuan = field == Field.PAID || field == Field.COMMITTED;
            String value = useYuan ? decimal(fact.yuan()) + "元" : inTenThousands(fact.yuan());
            if (field == Field.PAID && CONVERSION.matcher(question).find()) value += "，折合" + inTenThousands(fact.yuan());
            if (field == Field.COMMITTED && fact.excludedFromPaid()) value += "，该款未计入实际支付";
            answers.add(new DraftClaim(fact.scope() + field.label + "为" + value + "。", List.of(fact.citation())));
        }
        return List.copyOf(answers);
    }

    private static List<Field> requestedFields(String question) {
        if (REMAINDER.matcher(question).find()) return List.of(Field.ADJUSTED, Field.PAID);
        List<Field> result = new ArrayList<>();
        if (question.contains("原预算") || question.contains("原总预算")) result.add(Field.ORIGINAL);
        if (question.contains("调整额") || question.contains("调增额")) result.add(Field.CHANGE);
        if (question.contains("调整后总预算") || question.contains("调整后预算")) result.add(Field.ADJUSTED);
        if (question.contains("实际支付")) result.add(Field.PAID);
        if (question.contains("签约未支付")) result.add(Field.COMMITTED);
        return result;
    }

    private static void collect(RetrievedChunk source, String nativeText, int number, String purpose, List<Fact> facts) {
        if (purpose == null || nativeText == null) return;
        var lines = SOURCE_LINE.matcher(nativeText);
        if (!lines.find()) return;
        var title = PROJECT_TITLE.matcher(lines.group().strip());
        if (!title.find() || !requestedProject(purpose, title.group(1))) return;
        String project = title.group(1);
        int start = lines.start();
        String currentQuarter = "";
        while (lines.find()) {
            String line = lines.group().strip();
            if (lines.end() - start > 900 || !line.endsWith("。")) return;
            String prefix = nativeText.substring(start, lines.end()).strip();
            if (NativeTextSpan.find(source.content(), prefix) == null) return;
            var explicit = quarters(line);
            if (explicit.size() > 1) return;
            if (!explicit.isEmpty()) currentQuarter = explicit.getFirst();
            if (currentQuarter.isEmpty() || explicit.isEmpty() && !RELATIVE_QUARTER.matcher(line).find()) continue;
            var citation = new Citation(number, prefix, null, line);
            for (Field field : Field.values()) {
                var matched = field.pattern.matcher(line);
                while (matched.find()) {
                    if (UNCERTAIN.matcher(line).find()) continue;
                    var amount = field == Field.UNFILED ? null : yuan(matched.group(1), matched.group(2));
                    boolean excluded = field == Field.COMMITTED && line.matches(".*(?:该款|该金额)(?:项)?(?:尚未|未)计入实际支付[。；;].*");
                    facts.add(new Fact(project, currentQuarter, field, amount, citation, excluded));
                }
            }
        }
    }

    private static boolean requestedProject(String purpose, String project) {
        return Pattern.compile("(?:^|[\\s：:，、。；]|回答|核对|关于)" + Pattern.quote(project)
                + "(?=$|[\\s：:，、。；]|的)").matcher(purpose).find();
    }

    private static Fact unique(List<Fact> facts, Field field, Predicate<Fact> required) {
        var matches = facts.stream().filter(candidate -> candidate.field() == field).toList();
        if (matches.isEmpty()) return null;
        var first = matches.getFirst();
        if (matches.stream().anyMatch(candidate -> !Objects.equals(candidate.yuan(), first.yuan()))) return null;
        return matches.stream().filter(required).findFirst().orElse(null);
    }

    private static List<String> quarters(String text) {
        return QUARTER.matcher(text).results().map(match -> match.group(1) + "第"
                + "一二三四".charAt("一二三四1234".indexOf(match.group(2)) % 4) + "季度").distinct().toList();
    }

    private static BigDecimal yuan(String value, String unit) {
        int exponent = switch (unit) {
            case "亿元" -> 8;
            case "万元" -> 4;
            case "千元" -> 3;
            default -> 0;
        };
        return new BigDecimal(value).scaleByPowerOfTen(exponent).stripTrailingZeros();
    }

    private static String inTenThousands(BigDecimal yuan) { return decimal(yuan.movePointLeft(4)) + "万元"; }

    private static String decimal(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }
}
