package com.wuyunbin.rag.service.generation;

import com.wuyunbin.rag.dto.RetrievedChunk;
import com.wuyunbin.rag.service.generation.ClaimVerifier.Citation;
import com.wuyunbin.rag.service.generation.LlmSectionGenerator.DraftClaim;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** 从同一项目、同一季度的原始文本取出可核对的财务记录。 */
final class ReportFinancialEvidence {
    private static final String AMOUNT = "((?:[0-9]{1,3}(?:,[0-9]{3}){1,4}|[0-9]{1,15})(?:\\.[0-9]{1,8})?)[ \\t]*(亿元|万元|千元|元)";
    private static final String MONEY_END = "(?=[，。；,;]|$)";
    private static final String BUDGET = "(?:季度)?总?预算";
    private static final String PAYMENT = "(?:实际支付|实际付款|实付)";
    private static final String UNPAID = "(?:但)?(?:尚)?(?:未付款|未支付)";
    private static final String ACCEPTED_UNPAID = "已?验收" + UNPAID;
    private static final String SIGNED_UNPAID = "已?签约" + UNPAID;
    private static final String PROJECT_END = "(?=$|[0-9\\s：:，,、。；;|｜（）()]|的|原|本|同|该|当|预算|调整后|已签约|已验收|支付|付款|结算|"
            + PAYMENT + ")";
    private static final Pattern PROJECT = Pattern.compile("(?:^|(?<=[\\s：:，,、。；;|｜（）()]))"
            + "([\\p{IsHan}A-Za-z0-9·_-]{1,36}?项目)" + PROJECT_END);
    private static final String PROJECT_LEAD = "(?:回答|核对|核算|关于|围绕|针对|说明|介绍|分析|查询|列出)";
    private static final String NAME_CHARACTER = "[\\p{L}\\p{N}_·-]";
    private static final Pattern PROJECT_SEPARATOR = Pattern.compile("(?<=项目)(?:以及|和|与|及|、)");
    private static final Pattern PROJECT_INTRO = Pattern.compile("^(?:相邻的|邻近的|另一个|关于|针对|至于|核对|回答|以及|另有)");
    private static final Pattern PROJECT_REFERENCE = Pattern.compile("本项目|该项目|同一项目");
    private static final Pattern SOURCE_LINE = Pattern.compile("[^\\r\\n]+");
    private static final Pattern NEXT_BLOCK = Pattern.compile("\\R\\h*\\R");
    private static final Pattern QUARTER = Pattern.compile("(?<![0-9])([0-9]{4})\\h*年\\h*第?\\h*([一二三四1-4])\\h*季度");
    private static final String CURRENT = "(?:本季度|本季|当季度|当季|同一季度|同季度|同季|该季度|该季)";
    private static final Pattern RELATIVE_QUARTER = Pattern.compile(CURRENT);
    private static final Pattern REMAINDER = Pattern.compile("调整后总?预算(?:金额)?\\s*(?:减去?|扣除|[-－−])\\s*"
            + CURRENT + "?" + PAYMENT);
    private static final Pattern CONVERSION = Pattern.compile("折合(?:多少)?万元|换算(?:为|成)?万元");
    private static final Pattern PAYMENT_QUESTION = Pattern.compile(PAYMENT
            + "(?:金额|款项|总额)?\\s*(?:为|是)?\\s*(?:多少|几|能否确定|是否(?:能|可)?确定|可否确定)");
    private static final Pattern UNKNOWN_QUESTION = Pattern.compile("不能确定|无法确定|能否确定|是否(?:能|可)?确定|可否确定");
    private static final Pattern UNPAID_EXCLUSION = Pattern.compile("(?:尚未|未)计入" + CURRENT + "?" + PAYMENT);
    private static final Pattern EXCLUSION_QUESTION = Pattern.compile("(?:计入|算入)" + CURRENT + "?" + PAYMENT);
    private static final Pattern ACCEPTED_QUESTION = Pattern.compile(ACCEPTED_UNPAID);
    private static final Pattern SIGNED_QUESTION = Pattern.compile(SIGNED_UNPAID);
    private static final Pattern UNPAID_RECORD = Pattern.compile(ACCEPTED_UNPAID + "|" + SIGNED_UNPAID);
    private static final Pattern POST_AMOUNT_UNPAID = Pattern.compile(AMOUNT + "(?:为|是)" + ACCEPTED_UNPAID + "(?:的)?(?:款项?|金额)" + MONEY_END);
    private static final Pattern CHANGE_REFERENCE = Pattern.compile("[，,；;](?:随后|继而|之后|后续)(调增|增加|调减|减少)" + AMOUNT + MONEY_END);
    private static final Pattern SCOPE_DECLARATION = Pattern.compile("覆盖|适用期间|核算期间|结算期间|账期");
    private static final Pattern UNCERTAIN = Pattern.compile("预计|估算|估计|可能|计划|暂定|假设|假如|拟|约为|大约|至少|最多|截至|"
            + "其中|部分|小计|单项|未发生|未有|没有|否认|并非|不属于|不是|不实|有误|错误|更正|示例|不含|扣除|不计入|低于|高于|超过|若|前提|仅在");
    private static final Pattern UNSUPPORTED_SCOPE = Pattern.compile("比较|对比|剔除|排除|仅限|只看|仅使用|修订前后|其他项目|跨季度|明细");

    private enum Field {
        ORIGINAL("原预算", "原(?:核定)?" + BUDGET + "(?:为|是|[:：])" + AMOUNT + MONEY_END),
        CHANGE("预算调整额", BUDGET + "(?:金额)?(调增|增加|调减|减少)" + AMOUNT + MONEY_END),
        ADJUSTED("调整后总预算", "调整后" + BUDGET + "(?:为|是|[:：])" + AMOUNT + MONEY_END),
        PAID("实际支付", "(?<!未计入)(?<!未)(?<!非)(?<!不)" + PAYMENT + "(?:金额)?(?:为|是|人民币|[:：])*" + AMOUNT + MONEY_END),
        COMMITTED("已签约未支付", SIGNED_UNPAID + "(?:款|金额)?(?:为|是|[:：])*" + AMOUNT + MONEY_END),
        ACCEPTED("已验收未付款", ACCEPTED_UNPAID + "(?:款|金额)?(?:为|是|[:：])*" + AMOUNT + MONEY_END),
        UNFILED("实际支付金额无法确定", "(?:付款|支付)数据(?:尚未|未)归档");

        final String label;
        final Pattern pattern;

        Field(String label, String pattern) {
            this.label = label;
            this.pattern = Pattern.compile(pattern);
        }
    }

    private enum Direction {
        INCREASE("调增"), DECREASE("调减");

        final String label;

        Direction(String label) { this.label = label; }

        static Direction from(String word) {
            return word.endsWith("增") || word.endsWith("加") ? INCREASE : DECREASE;
        }
    }

    private record Amount(BigDecimal yuan, String display, String unit) {
        String in(String targetUnit) {
            if (targetUnit.equals(unit)) return display + unit;
            return targetUnit.equals("元") ? decimal(yuan) + "元" : inTenThousands(yuan);
        }
    }

    private record Scope(String project, String quarter, int projectStart, int quarterStart) {
        String label() { return project + quarter; }
    }

    private record Fact(Scope scope, Field field, Amount amount, Direction direction, Citation citation, boolean excludedFromPaid) {
        BigDecimal yuan() { return amount == null ? null : amount.yuan(); }
    }

    private ReportFinancialEvidence() {}

    static List<DraftClaim> answers(String question, String purpose, List<String> sectionQuestions,
                                    List<RetrievedChunk> selected, ClaimVerifier verifier) {
        if (question == null || purpose == null || UNSUPPORTED_SCOPE.matcher(purpose).find()) return List.of();
        List<Field> requested = requestedFields(question);
        if (requested.isEmpty()) return List.of();
        List<Fact> recorded = new ArrayList<>();
        Set<String> observedProjects = new LinkedHashSet<>();
        for (int index = 0; index < selected.size(); index++) {
            var source = selected.get(index);
            if (Objects.toString(source.fileName(), "").toLowerCase(Locale.ROOT).endsWith(".txt")) {
                collect(source, verifier.reportNativeText(source.documentId()), index + 1, recorded, observedProjects);
            }
        }
        String project = requestedProject(question, purpose, sectionQuestions, observedProjects);
        if (project == null) return List.of();
        var explicit = quarters(question);
        if (explicit.size() > 1 || explicit.isEmpty() && !RELATIVE_QUARTER.matcher(question).find()) return List.of();
        var scoped = recorded.stream().filter(fact -> project.equals(fact.scope().project()))
                .filter(fact -> explicit.isEmpty() || explicit.contains(fact.scope().quarter()))
                .filter(fact -> requested.contains(fact.field()) || fact.field() == Field.UNFILED && !explicit.isEmpty()
                        && requested.contains(Field.PAID) && UNKNOWN_QUESTION.matcher(question).find()).toList();
        if (scoped.stream().map(Fact::scope).map(Scope::label).distinct().count() != 1) return List.of();

        if (REMAINDER.matcher(question).find()) {
            var budget = unique(scoped, Field.ADJUSTED);
            var payment = unique(scoped, Field.PAID);
            if (budget == null || payment == null || !question.contains("万元")) return List.of();
            String formula = budget.amount().in("万元") + " − " + payment.amount().in("万元")
                    + " = " + inTenThousands(budget.yuan().subtract(payment.yuan()));
            return List.of(new DraftClaim(budget.scope().label() + "预算差额（调整后总预算减实际支付）："
                    + formula + "。", List.of(budget.citation(), payment.citation())));
        }

        List<DraftClaim> answers = new ArrayList<>();
        for (Field field : requested) {
            var fact = unique(scoped, field);
            if (fact == null) {
                if (field == Field.PAID && UNKNOWN_QUESTION.matcher(question).find()
                        && scoped.stream().noneMatch(entry -> entry.field() == Field.PAID)) {
                    var gap = unique(scoped, Field.UNFILED);
                    if (gap != null) {
                        answers.add(new DraftClaim(gap.scope().label() + "实际支付金额无法确定，付款数据尚未归档。", List.of(gap.citation())));
                        continue;
                    }
                }
                return List.of();
            }
            boolean unpaid = field == Field.COMMITTED || field == Field.ACCEPTED;
            if (unpaid && EXCLUSION_QUESTION.matcher(question).find() && !fact.excludedFromPaid()) return List.of();
            if (field == Field.CHANGE && !requestedDirection(question, fact.direction())) return List.of();
            String unit = field == Field.PAID || unpaid ? "元" : "万元";
            String value = fact.amount().in(unit);
            if (field == Field.PAID && CONVERSION.matcher(question).find()) value += "，折合" + fact.amount().in("万元");
            if (unpaid && fact.excludedFromPaid()) value += "，未计入实际支付";
            String label = field == Field.CHANGE ? "预算" + fact.direction().label + "额" : field.label;
            answers.add(new DraftClaim(fact.scope().label() + label + "为" + value + "。", List.of(fact.citation())));
        }
        return List.copyOf(answers);
    }

    private static List<Field> requestedFields(String question) {
        if (REMAINDER.matcher(question).find()) return List.of(Field.ADJUSTED, Field.PAID);
        List<Field> result = new ArrayList<>();
        if (Pattern.compile("原(?:核定)?总?预算").matcher(question).find()) result.add(Field.ORIGINAL);
        if (Pattern.compile("(?:调整|调增|增加|调减|减少)(?:额|金额|了多少)").matcher(question).find()) result.add(Field.CHANGE);
        if (question.contains("调整后总预算") || question.contains("调整后预算")) result.add(Field.ADJUSTED);
        if (PAYMENT_QUESTION.matcher(question).find()) result.add(Field.PAID);
        if (SIGNED_QUESTION.matcher(question).find()) result.add(Field.COMMITTED);
        if (ACCEPTED_QUESTION.matcher(question).find()) result.add(Field.ACCEPTED);
        return result;
    }

    private static boolean requestedDirection(String question, Direction actual) {
        boolean increase = Pattern.compile("调增|增加").matcher(question).find();
        boolean decrease = Pattern.compile("调减|减少").matcher(question).find();
        return !increase && !decrease || increase != decrease && (increase ? Direction.INCREASE : Direction.DECREASE) == actual;
    }

    private static void collect(RetrievedChunk source, String nativeText, int number, List<Fact> facts, Set<String> observedProjects) {
        if (nativeText == null) return;
        var lines = SOURCE_LINE.matcher(nativeText);
        Scope scope = null;
        int previousEnd = 0;
        while (lines.find()) {
            String line = lines.group().strip();
            if (NEXT_BLOCK.matcher(nativeText.substring(previousEnd, lines.start())).find()) scope = null;
            previousEnd = lines.end();
            boolean financial = isFinancialRecord(line);
            scope = readScope(line, lines.start(), scope, financial);
            if (scope != null && (financial || line.contains("项目"))) {
                observedProjects.add(scope.project());
            }
            if (scope == null || scope.quarter().isEmpty() || !financial || !line.endsWith("。")) continue;
            int start = Math.min(scope.projectStart(), scope.quarterStart());
            if (lines.end() - start > 900) continue;
            String quote = nativeText.substring(start, lines.end()).strip();
            if (NativeTextSpan.find(source.content(), quote) == null) continue;
            var citation = new Citation(number, quote, null, line);
            boolean excluded = UNPAID_EXCLUSION.matcher(line).find() && UNPAID_RECORD.matcher(line).results().count() == 1;
            for (Field field : Field.values()) {
                var matched = field.pattern.matcher(line);
                while (matched.find()) {
                    int amountGroup = field == Field.CHANGE ? 2 : 1;
                    var amount = field == Field.UNFILED ? null : amount(matched.group(amountGroup), matched.group(amountGroup + 1));
                    var direction = field == Field.CHANGE ? Direction.from(matched.group(1)) : null;
                    facts.add(new Fact(scope, field, amount, direction, citation,
                            excluded && (field == Field.ACCEPTED || field == Field.COMMITTED)));
                }
            }
            var acceptance = POST_AMOUNT_UNPAID.matcher(line);
            while (acceptance.find()) {
                facts.add(new Fact(scope, Field.ACCEPTED, amount(acceptance.group(1), acceptance.group(2)), null, citation, excluded));
            }
            var originalBudget = Field.ORIGINAL.pattern.matcher(line);
            while (originalBudget.find()) {
                var change = CHANGE_REFERENCE.matcher(line).region(originalBudget.end(), line.length());
                if (change.lookingAt()) {
                    facts.add(new Fact(scope, Field.CHANGE, amount(change.group(2), change.group(3)),
                            Direction.from(change.group(1)), citation, false));
                }
            }
        }
    }

    private static Scope readScope(String line, int start, Scope previous, boolean financial) {
        var named = projects(line);
        var periods = quarters(line);
        if (named.size() > 1 || periods.size() > 1 || UNCERTAIN.matcher(line).find()) return null;
        boolean heading = !named.isEmpty() && line.matches("(?:#{1,6}\\s+)?" + Pattern.quote(named.getFirst()) + "(?:[｜|：:].*)?");
        if (!financial && !heading && (periods.isEmpty() || !SCOPE_DECLARATION.matcher(line).find())) return null;
        String project = named.isEmpty() ? previous == null ? "" : previous.project() : named.getFirst();
        if (project.isEmpty()) return null;
        boolean sameProject = previous != null && previous.project().equals(project);
        int projectStart = named.isEmpty() ? previous.projectStart() : start;
        if (!periods.isEmpty()) return new Scope(project, periods.getFirst(), projectStart, start);
        // 只有同一段落内明确写了“当季”等相对期间的续行才能沿用季度。
        if (sameProject && RELATIVE_QUARTER.matcher(line).find()) {
            return new Scope(project, previous.quarter(), Math.min(projectStart, previous.projectStart()), previous.quarterStart());
        }
        return new Scope(project, "", projectStart, start);
    }

    private static boolean isFinancialRecord(String line) {
        if (UNCERTAIN.matcher(line).find()) return false;
        for (Field field : Field.values()) {
            if (field.pattern.matcher(line).find()) return true;
        }
        return POST_AMOUNT_UNPAID.matcher(line).find();
    }

    private static List<String> projects(String text) {
        String separated = QUARTER.matcher(text).replaceAll("：");
        separated = PROJECT_REFERENCE.matcher(separated).replaceAll("：");
        separated = PROJECT_SEPARATOR.matcher(separated).replaceAll("：");
        return PROJECT.matcher(separated).results().map(match -> PROJECT_INTRO.matcher(match.group(1)).replaceFirst(""))
                .filter(name -> !name.equals("项目") && !name.equals("所选项目"))
                .distinct().toList();
    }

    private static String requestedProject(String question, String purpose, List<String> sectionQuestions, Set<String> observed) {
        if (observed.isEmpty()) return null;
        var local = mentions(question, observed);
        if (local.unresolved() || local.projects().size() > 1) return null;
        var common = mentions(purpose.replace(question, ""), observed);
        if (common.unresolved()) return null;
        if (!local.projects().isEmpty()) {
            String project = local.projects().iterator().next();
            return common.projects().isEmpty() || common.projects().contains(project) ? project : null;
        }
        var section = mentions(String.join("\n", sectionQuestions), observed);
        var relevant = new LinkedHashSet<>(common.projects());
        relevant.addAll(section.projects());
        if (section.unresolved() || relevant.size() > 1) return null;
        if (relevant.size() == 1) return relevant.iterator().next();
        return observed.size() == 1 ? observed.iterator().next() : null;
    }

    private record ProjectMention(int start, String project) {}
    private record ProjectMentions(Set<String> projects, boolean unresolved) {}

    private static ProjectMentions mentions(String text, Set<String> observed) {
        String separated = PROJECT_SEPARATOR.matcher(text).replaceAll("：");
        var byEnd = new LinkedHashMap<Integer, ProjectMention>();
        for (String project : observed) {
            // 只匹配原件中确认的完整名称；连接词是名称边界，不能算进项目名。
            var matches = Pattern.compile("(?:(?<!" + NAME_CHARACTER + ")|(?<=" + PROJECT_LEAD + "))"
                    + Pattern.quote(project) + PROJECT_END).matcher(separated);
            while (matches.find()) {
                var candidate = new ProjectMention(matches.start(), project);
                byEnd.merge(matches.end(), candidate, (first, next) -> next.start() < first.start() ? next : first);
            }
        }
        Set<String> named = new LinkedHashSet<>();
        var remainder = new StringBuilder(separated);
        byEnd.forEach((end, mention) -> {
            named.add(mention.project());
            // 避免未在资料中出现的长名称退回到资料中恰好同后缀的短名称。
            remainder.replace(mention.start(), end, " ".repeat(end - mention.start()));
        });
        return new ProjectMentions(named, !projects(remainder.toString()).isEmpty());
    }

    private static Fact unique(List<Fact> facts, Field field) {
        var matches = facts.stream().filter(candidate -> candidate.field() == field).toList();
        if (matches.isEmpty()) return null;
        var first = matches.getFirst();
        if (matches.stream().anyMatch(candidate -> !Objects.equals(candidate.yuan(), first.yuan())
                || candidate.direction() != first.direction() || candidate.excludedFromPaid() != first.excludedFromPaid())) return null;
        return first;
    }

    private static List<String> quarters(String text) {
        return QUARTER.matcher(text).results().map(match -> match.group(1) + "年第"
                + "一二三四".charAt("一二三四1234".indexOf(match.group(2)) % 4) + "季度").distinct().toList();
    }

    private static Amount amount(String value, String unit) {
        int exponent = switch (unit) {
            case "亿元" -> 8;
            case "万元" -> 4;
            case "千元" -> 3;
            default -> 0;
        };
        String display = value.replace(",", "");
        return new Amount(new BigDecimal(display).scaleByPowerOfTen(exponent).stripTrailingZeros(), display, unit);
    }

    private static String inTenThousands(BigDecimal yuan) { return decimal(yuan.movePointLeft(4)) + "万元"; }

    private static String decimal(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }
}
