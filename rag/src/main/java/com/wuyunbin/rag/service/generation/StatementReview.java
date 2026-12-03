package com.wuyunbin.rag.service.generation;

import com.wuyunbin.rag.dto.RetrievedChunk;
import com.wuyunbin.rag.service.generation.model.Claim;
import com.wuyunbin.rag.service.generation.model.GeneratedSection;
import com.wuyunbin.rag.service.generation.model.ReportSectionPlan;
import com.wuyunbin.rag.service.generation.model.SupportStatus;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** 逐字核验单条引述时，用户提供的陈述是核验对象，不能让生成模型改写成别的问题。 */
final class StatementReview {
    private static final Pattern QUOTED = Pattern.compile("「([^「」]+)」|“([^“”]+)”");
    private static final Pattern STRENGTH = Pattern.compile("建议|必须|务必|应当|可以");

    private StatementReview() {}

    static Optional<GeneratedSection> review(ClaimVerifier verifier, ReportSectionPlan plan,
            List<RetrievedChunk> selected, Set<String> allowed, String batchId, String question,
            Consumer<List<RetrievedChunk>> onPrompt) {
        if (verifier == null || question == null || !question.contains("逐字") || !question.contains("核验"))
            return Optional.empty();
        var quoted = QUOTED.matcher(question);
        if (!quoted.find()) return Optional.empty();
        String statement = quoted.group(1) == null ? quoted.group(2) : quoted.group(1);
        if (quoted.find() || statement.isBlank()) return Optional.empty();

        String id = "C-" + ClaimVerifier.hashText(batchId).substring(0, 16) + "-1";
        String subject = subject(statement);
        var evidence = verifier.evidenceOptions(selected, statement, Integer.MAX_VALUE);
        var citations = evidence.citations().values().stream()
                .filter(option -> !subject.isBlank() && subject.equalsIgnoreCase(subject(option.quote())))
                .toList();
        // 本路径没有章节生成提示。原引文与义务强度仍交给常规核验器判断。
        onPrompt.accept(List.of());
        if (citations.isEmpty()) {
            String text = "待核验陈述「" + statement + "」（未定位到对应原句）";
            Claim missing = Claim.unsupported(id, text, "本次检索范围内未找到可逐字核对的原句。");
            return Optional.of(new GeneratedSection(plan.title(), text, List.of(), List.of(missing)));
        }
        var result = verifier.verifyReportQuestion(id, statement, citations, selected, allowed, question, plan.purpose());
        Claim claim = result.claim();
        if (claim.supportStatus() != SupportStatus.SUPPORTED) {
            claim = new Claim(id, "待核验陈述「" + statement + "」（证据未充分支持）",
                    claim.evidenceIds(), claim.supportStatus(), claim.reason(), claim.automatic());
        }
        return Optional.of(new GeneratedSection(plan.title(), claim.text(), result.evidences(), List.of(claim)));
    }

    private static String subject(String text) {
        return STRENGTH.matcher(text).replaceAll("").replaceAll("\\s+", "").replaceFirst("[。！？.!?]$", "");
    }
}
