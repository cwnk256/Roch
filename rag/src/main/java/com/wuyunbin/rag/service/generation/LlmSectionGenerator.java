package com.wuyunbin.rag.service.generation;

import com.wuyunbin.rag.dto.DocumentTaskType;
import com.wuyunbin.rag.dto.RetrievedChunk;
import com.wuyunbin.rag.service.generation.model.*;
import com.wuyunbin.rag.service.task.DocumentTaskProperties;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Component
public class LlmSectionGenerator implements SectionGenerator {
    public record DraftClaim(String text, List<ClaimVerifier.Citation> citations) {}
    public record SectionDraft(List<DraftClaim> claims, String unattributedText) {}
    private record OrderedClaim(int question, DraftClaim claim) {}
    private record QuestionClaim(int question, String text) {}

    private static final JsonMapper DRAFT_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private final ChatClient chatClient;
    private final PromptTemplates templates;
    private final DocumentTaskProperties properties;
    private final ClaimVerifier verifier;

    @Autowired
    public LlmSectionGenerator(ChatClient chatClient, PromptTemplates templates, DocumentTaskProperties properties,
                               ClaimVerifier verifier) {
        this.chatClient = chatClient;
        this.templates = templates;
        this.properties = properties;
        this.verifier = verifier;
    }

    public LlmSectionGenerator(ChatClient chatClient, PromptTemplates templates, DocumentTaskProperties properties) {
        this(chatClient, templates, properties, null);
    }

    @Override
    public GeneratedSection generate(DocumentTaskType type, ReportSectionPlan plan, List<RetrievedChunk> chunks) {
        Set<String> scope = chunks == null ? Set.of() : chunks.stream().filter(Objects::nonNull)
                .map(RetrievedChunk::documentId).filter(Objects::nonNull).collect(Collectors.toSet());
        return generate(type, plan, chunks, scope);
    }

    @Override
    public GeneratedSection generate(DocumentTaskType type, ReportSectionPlan plan, List<RetrievedChunk> chunks,
                                     Set<String> allowedDocumentIds) {
        List<RetrievedChunk> selected = selectWithinBudget(chunks, allowedDocumentIds, properties.getMaxContextChars());
        return generateSection(plan, selected, allowedDocumentIds, plan.title(), false,
                generateUnanchoredDraft(type, plan, selected, false));
    }

    @Override
    public GeneratedSection generateBatch(DocumentTaskType type, ReportSectionPlan plan, List<RetrievedChunk> chunks,
                                           Set<String> allowedDocumentIds, String batchId, boolean strict) {
        // 批次上下文已由执行器分配预算，这里仅沿用来源过滤和切片去重。
        List<RetrievedChunk> selected = selectWithinBudget(chunks, allowedDocumentIds, Integer.MAX_VALUE);
        return generateSection(plan, selected, allowedDocumentIds, batchId, strict,
                generateUnanchoredDraft(type, plan, selected, strict));
    }

    @Override
    public GeneratedSection generateReportQuestion(DocumentTaskType type, ReportSectionPlan plan, List<RetrievedChunk> chunks,
                                                   Set<String> allowed, String batchId, String question,
                                                   Consumer<List<RetrievedChunk>> onPrompt) {
        return generateReportQuestion(type, plan, chunks, allowed, batchId, question, List.of(), onPrompt);
    }

    @Override
    public GeneratedSection generateReportQuestion(DocumentTaskType type, ReportSectionPlan plan, List<RetrievedChunk> chunks,
                                                   Set<String> allowed, String batchId, String question,
                                                   List<String> sectionQuestions, Consumer<List<RetrievedChunk>> onPrompt) {
        var selected = selectWithinBudget(chunks, allowed, Integer.MAX_VALUE);
        var checked = StatementReview.review(verifier, plan, selected, allowed, batchId, question, onPrompt);
        if (checked.isPresent()) return checked.get();
        var worksheet = WorksheetReportEvidence.parse(question);
        selected = reportSources(selected, question);
        if (verifier != null) {
            var direct = worksheet == null ? DirectReportEvidence.answer(question, plan.purpose(), selected, verifier)
                    : DirectReportEvidence.supportsScope(question, plan.purpose())
                        ? WorksheetReportEvidence.answer(worksheet, question, selected, allowed, verifier) : null;
            var candidates = direct != null ? List.of(direct) : worksheet == null
                    ? ReportFinancialEvidence.answers(question, plan.purpose(), sectionQuestions, selected, verifier) : List.<DraftClaim>of();
            var supported = generateDirectQuestion(plan, selected, allowed, batchId, candidates);
            if (supported != null) {
                onPrompt.accept(List.of());
                return supported;
            }
        }
        if (worksheet != null && (worksheet.explicitDifference() || worksheet.explicitLookup())) {
            onPrompt.accept(List.of());
            String gap = question + "（缺少充分依据）";
            String reason = worksheet.explicitDifference() ? "未能在指定工作表的同一原行中确认两个唯一且单位相容的数值列。"
                    : "未能在指定工作表中确认唯一的行键和对应原值。";
            var claim = Claim.unsupported("C-" + ClaimVerifier.hashText(batchId).substring(0, 16) + "-1", gap,
                    reason);
            return new GeneratedSection(plan.title(), gap, List.of(), List.of(claim));
        }
        var draft = generateUnanchoredDraft(type, plan, selected, false, onPrompt, true);
        if (question != null && !question.isBlank() && verifier != null) {
            return generateVerifiedQuestion(plan, selected, allowed, batchId, question, draft);
        }
        return generateSection(plan, selected, allowed, batchId, false, draft, question);
    }

    private GeneratedSection generateDirectQuestion(ReportSectionPlan plan, List<RetrievedChunk> selected,
                                                       Set<String> allowed, String batchId, List<DraftClaim> candidates) {
        if (candidates.isEmpty()) return null;
        String prefix = "C-" + ClaimVerifier.hashText(batchId).substring(0, 16) + "-";
        var claims = new ArrayList<Claim>();
        Map<String, Evidence> snapshots = new LinkedHashMap<>();
        for (var candidate : candidates) {
            var verified = verifier.verifyDirectReportFact(prefix + (claims.size() + 1),
                    candidate.text(), candidate.citations(), selected, allowed);
            if (verified.claim().supportStatus() != SupportStatus.SUPPORTED) return null;
            claims.add(verified.claim());
            verified.evidences().forEach(evidence -> snapshots.putIfAbsent(evidence.evidenceId(), evidence));
        }
        return new GeneratedSection(plan.title(), String.join("\n", claims.stream().map(Claim::text).toList()),
                List.copyOf(snapshots.values()), claims);
    }

    private GeneratedSection generateVerifiedQuestion(ReportSectionPlan plan, List<RetrievedChunk> selected,
                                                       Set<String> allowed, String batchId, String question,
                                                       SectionDraft draft) {
        String prefix = "C-" + ClaimVerifier.hashText(batchId).substring(0, 16) + "-";
        Map<String, Evidence> snapshots = new LinkedHashMap<>();
        Map<String, Claim> answers = new LinkedHashMap<>();
        Set<String> reasons = new LinkedHashSet<>();
        Set<String> unresolved = new LinkedHashSet<>();
        SupportStatus gapStatus = SupportStatus.INSUFFICIENT;
        boolean unansweredDetail = false;
        ClaimVerifier.EvidenceOptions original = null;
        for (DraftClaim item : draft.claims() == null ? List.<DraftClaim>of() : draft.claims()) {
            if (item == null || item.text() == null || item.text().isBlank()) continue;
            String id = prefix + (answers.size() + 1);
            String text = item.text().strip();
            if (answers.containsKey(normalizeAnswer(text))) continue;
            var verified = verifier.verifyReportQuestion(id, text, item.citations(), selected, allowed, question, plan.purpose());
            if (verified.claim().supportStatus() != SupportStatus.SUPPORTED
                    && verified.evidences().stream().anyMatch(evidence -> evidence.sourceStatus() == SourceStatus.MATCHED)) {
                if (original == null) original = verifier.evidenceOptions(selected, question, Integer.MAX_VALUE);
                var excerpt = recoverExcerpt(id, question, plan.purpose(), item, original, selected, allowed);
                if (excerpt != null) verified = excerpt;
            }
            verified.evidences().forEach(evidence -> snapshots.putIfAbsent(evidence.evidenceId(), evidence));
            var claim = verified.claim();
            if (claim.supportStatus() == SupportStatus.SUPPORTED) {
                answers.putIfAbsent(normalizeAnswer(claim.text()), claim);
            } else {
                unresolved.addAll(claim.evidenceIds());
                reasons.add(claim.reason());
                unansweredDetail |= claim.evidenceIds().isEmpty()
                        && !normalizeAnswer(text).matches("(?:资料|材料|证据|依据)不足|未找到依据|无法确定");
                if (claim.supportStatus() == SupportStatus.CONFLICT || claim.supportStatus() == SupportStatus.PARTIAL
                        && gapStatus != SupportStatus.CONFLICT) {
                    gapStatus = claim.supportStatus();
                }
            }
        }
        if (draft.unattributedText() != null && !draft.unattributedText().isBlank()) reasons.add("正文未关联来源。");
        var claims = new ArrayList<>(answers.values());
        claims.forEach(claim -> unresolved.removeAll(claim.evidenceIds()));
        if (claims.isEmpty() || !unresolved.isEmpty() || unansweredDetail) {
            String gap = question + switch (gapStatus) {
                case CONFLICT -> "（陈述与材料存在冲突）";
                case PARTIAL -> "（材料只支持部分陈述）";
                default -> "（缺少充分依据）";
            };
            String reason = reasons.isEmpty() ? "本题没有可核验的陈述。" : String.join(" ", reasons);
            claims.add(new Claim(prefix + (claims.size() + 1), gap, List.copyOf(unresolved),
                    gapStatus, reason, true));
        }
        return new GeneratedSection(plan.title(), claims.stream().map(Claim::text).collect(Collectors.joining("\n")),
                List.copyOf(snapshots.values()), claims);
    }

    private ClaimVerifier.VerifiedClaim recoverExcerpt(String id, String question, String purpose, DraftClaim item,
                                                        ClaimVerifier.EvidenceOptions original,
                                                        List<RetrievedChunk> selected, Set<String> allowed) {
        if (item.citations() == null) return null;
        var quotations = original.citations().values().stream().filter(anchor -> anchor.physicalFacts() == null
                && anchor.cellLocation() == null && item.citations().stream().anyMatch(citation -> citation != null
                && citation.source() == anchor.source() && citation.quote() != null
                && (NativeTextSpan.find(anchor.quote(), citation.quote()) != null
                    || NativeTextSpan.find(citation.quote(), anchor.quote()) != null))).toList();
        // 多条候选原句可能各说不同的事，保留缺证以免把其中一句当作完整回答。
        if (quotations.size() != 1) return null;
        var anchor = quotations.getFirst();
        if (normalizeAnswer(anchor.quote()).equals(normalizeAnswer(item.text()))) return null;
        var verified = verifier.verifyReportQuestion(id, anchor.quote(), List.of(anchor), selected, allowed, question, purpose);
        return verified.claim().supportStatus() == SupportStatus.SUPPORTED ? verified : null;
    }

    private static String normalizeAnswer(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("(?U)\\s+", "").replaceFirst("[。.]$", "");
    }

    @Override
    public GeneratedSection generateAnchoredBatch(DocumentTaskType type, ReportSectionPlan plan,
                                                 List<RetrievedChunk> chunks, Set<String> allowed, String batchId,
                                                 int budget, Consumer<List<ClaimVerifier.AnchorSpan>> onAnchors) {
        var scope = new TableQuestionScope(plan.purpose());
        var chunkIds = selectWithinBudget(chunks, allowed, Integer.MAX_VALUE).stream().map(RetrievedChunk::chunkId).toList();
        var questions = scope.questionTexts().entrySet().stream()
                .map(entry -> new QuestionEvidence(entry.getKey(), entry.getValue(), chunkIds)).toList();
        if (questions.isEmpty()) questions = List.of(new QuestionEvidence(1, planQuery(plan), chunkIds));
        return generateAnchoredBatch(type, plan, chunks, allowed, batchId, budget, questions, onAnchors);
    }

    @Override
    public GeneratedSection generateAnchoredBatch(DocumentTaskType type, ReportSectionPlan plan,
                                                  List<RetrievedChunk> chunks, Set<String> allowed, String batchId,
                                                  int budget, List<QuestionEvidence> questions,
                                                  Consumer<List<ClaimVerifier.AnchorSpan>> onAnchors) {
        var selected = selectWithinBudget(chunks, allowed, Integer.MAX_VALUE);
        var available = verifier.evidenceOptions(selected, "", Integer.MAX_VALUE);
        var tableScope = new TableQuestionScope(plan.purpose());
        var evidence = SectionEvidence.allocate(available, selected, questions, tableScope, budget);
        var initial = evidence.initial();
        onAnchors.accept(initial.spans(selected, tableScope.hasQuestionNumbers()));
        SectionDraft draft;
        if (initial.options().citations().isEmpty()) {
            draft = new SectionDraft(completeQuestions(List.of(), evidence.questions()), null);
        } else {
            String template = templates.load("classpath:prompts/document-task-section-anchored.txt");
            draft = generateStrictDraft(
                    () -> requestStrictDraft(prompt(template, type, plan, initial.options().prompt()), initial, evidence.questions()),
                    () -> {
                        var retry = evidence.retry();
                        onAnchors.accept(retry.spans(selected, tableScope.hasQuestionNumbers()));
                        return requestStrictDraft(prompt(template, type, plan, retry.options().prompt()), retry, evidence.questions());
                    });
        }
        return generateSection(plan, selected, allowed, batchId, true, draft);
    }

    private SectionDraft generateUnanchoredDraft(DocumentTaskType type, ReportSectionPlan plan,
                                                 List<RetrievedChunk> selected, boolean strict) {
        return generateUnanchoredDraft(type, plan, selected, strict, ignored -> {}, false);
    }

    private SectionDraft generateUnanchoredDraft(DocumentTaskType type, ReportSectionPlan plan,
                                                 List<RetrievedChunk> selected, boolean strict,
                                                 Consumer<List<RetrievedChunk>> onPrompt, boolean retryMalformed) {
        if (selected.isEmpty()) {
            onPrompt.accept(List.of());
            return new SectionDraft(List.of(), null);
        }
        var context = new StringBuilder();
        for (int i = 0; i < selected.size(); i++) {
            var source = selected.get(i);
            context.append("\n[资料 ").append(i + 1).append("]\n");
            if (worksheet(source)) {
                context.append("工作表：").append(source.section())
                        .append("。引用时逐字复制完整数据行，保留首尾竖线。\n");
            }
            context.append(source.content()).append('\n');
        }
        String template = strict ? "classpath:prompts/document-task-section-strict.txt" : "classpath:prompts/document-task-section.txt";
        String prompt = prompt(templates.load(template), type, plan, context.toString()) + (retryMalformed
                ? "\n仅回答本次分问。原句已完整回答时，直接复制这句到 text 并引用原句，保留原来的限定和措辞。"
                + "有多个明确请求时逐项作答。只对具体无法证实的部分说明缺口，已回答的事实只出现一次。" : "");
        onPrompt.accept(selected);
        if (strict) {
            Supplier<SectionDraft> request = () -> requestStrictDraft(prompt, null, Map.of());
            return generateStrictDraft(request, request);
        }
        SectionDraft draft;
        try {
            draft = chatClient.prompt().user(prompt).call().entity(SectionDraft.class);
        } catch (JacksonException invalidJson) {
            if (!retryMalformed) throw invalidJson;
            onPrompt.accept(selected);
            String retry = prompt + "\n重新生成本题的完整 JSON。citations 中每项是含 source 和 quote 的对象。";
            draft = chatClient.prompt().user(retry).call().entity(SectionDraft.class);
        }
        if (draft == null) throw new IllegalStateException("章节生成结果为空：" + plan.title());
        return draft;
    }

    private static String prompt(String template, DocumentTaskType type, ReportSectionPlan plan, String context) {
        return PromptTemplates.render(template,
                Map.of("documentKind", type == DocumentTaskType.REPORT ? "正式报告" : "资料总结",
                        "sectionTitle", plan.title(), "sectionPurpose", Objects.toString(plan.purpose(), ""),
                        "evidenceContext", context));
    }

    private static String planQuery(ReportSectionPlan plan) {
        return plan.purpose() == null || plan.purpose().isBlank() ? plan.title() : plan.purpose();
    }

    private GeneratedSection generateSection(ReportSectionPlan plan, List<RetrievedChunk> selected,
                                             Set<String> allowedDocumentIds, String claimNamespace, boolean strict,
                                             SectionDraft draft) {
        return generateSection(plan, selected, allowedDocumentIds, claimNamespace, strict, draft, null);
    }

    private GeneratedSection generateSection(ReportSectionPlan plan, List<RetrievedChunk> selected, Set<String> allowedDocumentIds,
                                             String claimNamespace, boolean strict, SectionDraft draft, String question) {
        String gap = question == null || question.isBlank() ? "本条缺少充分依据。" : question + "（缺少充分依据）";
        String prefix = "C-" + ClaimVerifier.hashText(claimNamespace).substring(0, 16) + "-";
        Map<String,Evidence> snapshots = new LinkedHashMap<>();
        List<Claim> claims = new ArrayList<>();
        for (DraftClaim item : draft.claims() == null ? List.<DraftClaim>of() : draft.claims()) {
            if (item == null || item.text() == null || item.text().isBlank()) continue;
            String id = prefix + (claims.size() + 1);
            if (verifier == null) {
                claims.add(Claim.unsupported(id, question == null ? item.text() : gap, "未配置来源核验器。"));
                continue;
            }
            String text = item.text().strip();
            ClaimVerifier.VerifiedClaim verified;
            if (question != null) {
                verified = verifier.verifyReportQuestion(id, text, item.citations(), selected, allowedDocumentIds, question, plan.purpose());
            } else if (strict) {
                verified = verifier.verifyStrict(id, text, item.citations(), selected, allowedDocumentIds);
            } else {
                verified = verifier.verify(id, text, item.citations(), selected, allowedDocumentIds);
            }
            var claim = verified.claim();
            claims.add(question != null && claim.supportStatus() != SupportStatus.SUPPORTED
                    ? new Claim(id, gap, claim.evidenceIds(), claim.supportStatus(), claim.reason(), claim.automatic())
                    : claim);
            verified.evidences().forEach(e -> snapshots.putIfAbsent(e.evidenceId(), e));
        }
        if (draft.unattributedText() != null && !draft.unattributedText().isBlank()) {
            claims.add(Claim.unsupported(prefix + (claims.size() + 1), question == null ? draft.unattributedText().strip() : gap,
                    "正文未关联来源。"));
        }
        if (claims.isEmpty()) {
            claims.add(Claim.unsupported(prefix + "1", question == null ? "本次未找到可引用的事实。" : gap, "本章没有可核验的陈述。"));
        }
        String content = claims.stream().map(Claim::text).collect(Collectors.joining("\n"));
        return new GeneratedSection(plan.title(), content, List.copyOf(snapshots.values()), claims);
    }

    private static SectionDraft generateStrictDraft(Supplier<SectionDraft> request, Supplier<SectionDraft> retry) {
        try {
            return request.get();
        } catch (BatchFailure first) {
            try {
                return retry.get();
            } catch (BatchFailure second) {
                second.addSuppressed(first);
                throw second;
            }
        }
    }

    private SectionDraft requestStrictDraft(String prompt, SectionEvidence.Attempt attempt, Map<Integer, String> questions) {
        String response;
        try {
            response = chatClient.prompt().user(prompt).call().content();
        } catch (RuntimeException failure) {
            if (isTimeout(failure)) throw new BatchFailure(BatchFailureKind.TIMEOUT, failure);
            throw failure;
        }

        if (response == null || response.isBlank()) throw new BatchFailure(BatchFailureKind.INVALID_RESPONSE, null);
        String json = response.strip();
        if (json.startsWith("```") && json.endsWith("```")) {
            int lineBreak = json.indexOf('\n');
            if (lineBreak > 0 && lineBreak < json.length() - 3) {
                json = json.substring(lineBreak + 1, json.length() - 3).strip();
            }
        }
        JsonNode draft;
        try {
            draft = DRAFT_MAPPER.readTree(json);
        } catch (JacksonException failure) {
            throw new BatchFailure(BatchFailureKind.INVALID_RESPONSE, failure);
        }
        JsonNode claims = draft == null ? null : draft.get("claims");
        if (claims == null || !claims.isArray()) throw new BatchFailure(BatchFailureKind.INVALID_RESPONSE, null);

        List<OrderedClaim> ordered = new ArrayList<>();
        for (JsonNode claim : claims) {
            String text = stringValue(claim.get("text"));
            Integer question = positiveInteger(claim.get("question"));
            boolean validQuestion = question != null && (attempt == null || questions.containsKey(question));
            String asked = attempt != null && validQuestion ? questions.get(question) : "";
            List<ClaimVerifier.Citation> citations = attempt == null ? readCitations(claim.get("citations"))
                    : readAnchors(claim.get("evidenceIds"), attempt, validQuestion ? question : null);
            JsonNode tableFact = claim.get("tableFact");
            if (attempt != null && tableFact != null && !tableFact.isNull()) {
                String proven = resolveTableFact(positiveInteger(tableFact), citations);
                if (proven != null && answersTableQuestion(citations.getFirst(), asked, proven)) {
                    text = proven;
                } else {
                    citations = Collections.singletonList(null);
                    if (text == null || text.isBlank()) text = "指定的表格事实无法回查。";
                }
            } else if (attempt != null && citations.size() == 1 && citations.getFirst() != null
                    && citations.getFirst().physicalFacts() != null && text != null) {
                var citation = citations.getFirst();
                String canonical = citation.ocrTable() == null
                        ? StructuredEvidence.canonicalTableAnswer(text, citation.physicalFacts())
                        : citation.ocrTable().canonicalAnswer(text);
                if (canonical != null) text = canonical;
            }
            if (text == null || text.isBlank()) continue;
            String answerText = text;
            if (attempt != null && citations.stream().anyMatch(citation -> citation != null && citation.physicalFacts() != null
                    && !answersTableQuestion(citation, asked, answerText))) {
                citations = Collections.singletonList(null);
            }
            ordered.add(new OrderedClaim(validQuestion ? question : Integer.MAX_VALUE, new DraftClaim(text, citations)));
        }
        if (!claims.isEmpty() && ordered.isEmpty()) throw new BatchFailure(BatchFailureKind.INVALID_RESPONSE, null);
        if (attempt != null) {
            questions.forEach((number, question) -> attempt.uniqueTableAnswer(number, question).ifPresent(answer -> {
                ordered.removeIf(claim -> claim.question() == number);
                ordered.add(new OrderedClaim(number, new DraftClaim(answer.text(), List.of(answer.citation()))));
            }));
        }
        List<DraftClaim> result = attempt == null ? inQuestionOrder(ordered) : completeQuestions(ordered, questions);
        return new SectionDraft(result, stringValue(draft.get("unattributedText")));
    }

    private static boolean answersTableQuestion(ClaimVerifier.Citation citation, String question, String answer) {
        return citation.ocrTable() == null ? StructuredEvidence.answersTableQuestion(question, answer)
                : citation.ocrTable().answersQuestion(question);
    }

    private static List<DraftClaim> completeQuestions(List<OrderedClaim> ordered, Map<Integer, String> questions) {
        Map<QuestionClaim, OrderedClaim> distinct = new LinkedHashMap<>();
        List<OrderedClaim> result = new ArrayList<>();
        Set<Integer> answered = new HashSet<>();
        for (var item : ordered) {
            if (!questions.containsKey(item.question())) {
                result.add(item);
                continue;
            }
            answered.add(item.question());
            String normalized = normalizeAnswer(item.claim().text());
            distinct.merge(new QuestionClaim(item.question(), normalized), item,
                    (first, next) -> !hasValidCitations(first.claim()) && hasValidCitations(next.claim()) ? next : first);
        }
        result.addAll(distinct.values());
        questions.forEach((number, text) -> {
            if (!answered.contains(number)) {
                result.add(new OrderedClaim(number, new DraftClaim(text + "（未生成可核验事实）", List.of())));
            }
        });
        return inQuestionOrder(result);
    }

    private static boolean hasValidCitations(DraftClaim claim) {
        return !claim.citations().isEmpty() && claim.citations().stream().noneMatch(Objects::isNull);
    }

    private static List<DraftClaim> inQuestionOrder(List<OrderedClaim> claims) {
        return claims.stream().sorted(Comparator.comparingInt(OrderedClaim::question)).map(OrderedClaim::claim).toList();
    }

    private static String resolveTableFact(Integer number, List<ClaimVerifier.Citation> citations) {
        if (number == null || citations.size() != 1 || citations.getFirst() == null) return null;
        var facts = citations.getFirst().physicalFacts();
        return facts == null || number > facts.size() ? null : facts.get(number - 1);
    }

    private static List<ClaimVerifier.Citation> readAnchors(JsonNode ids, SectionEvidence.Attempt attempt, Integer question) {
        if (question == null || ids == null || !ids.isArray()) return Collections.singletonList(null);
        var citations = new ArrayList<ClaimVerifier.Citation>();
        for (JsonNode id : ids) {
            citations.add(id.isString() ? attempt.citation(question, id.asString()) : null);
        }
        return citations;
    }

    private static List<ClaimVerifier.Citation> readCitations(JsonNode citations) {
        if (citations == null || citations.isNull()) return List.of();
        if (!citations.isArray()) return Collections.singletonList(null);
        List<ClaimVerifier.Citation> result = new ArrayList<>();
        for (JsonNode citation : citations) {
            Integer source = positiveInteger(citation.get("source"));
            String quote = stringValue(citation.get("quote"));
            // 保留无效位置，让核验器单独降级此事实并保留其余合法的来源快照。
            result.add(source == null ? null : new ClaimVerifier.Citation(source, quote));
        }
        return result;
    }

    private static String stringValue(JsonNode value) {
        return value != null && value.isString() ? value.asString() : null;
    }

    private static Integer positiveInteger(JsonNode value) {
        return value != null && value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0
                ? value.intValue() : null;
    }

    private static boolean isTimeout(Throwable failure) {
        if (Thread.currentThread().isInterrupted()) return false;
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof SocketTimeoutException || current instanceof HttpTimeoutException
                    || current instanceof TimeoutException || current instanceof InterruptedIOException
                    && "timeout".equalsIgnoreCase(current.getMessage())) return true;
        }
        return false;
    }

    private static boolean worksheet(RetrievedChunk source) {
        String name = Objects.toString(source.fileName(), "").toLowerCase(Locale.ROOT);
        return name.endsWith(".xlsx") || name.endsWith(".xls");
    }

    /** Excel 的检索增强文本没有单元格位置。给模型保留可回查的原行以及问题点名的工作表。 */
    public static List<RetrievedChunk> reportSources(List<RetrievedChunk> candidates, String purpose) {
        var namedSheets = WorksheetReportEvidence.requestedSheets(purpose, candidates);
        return candidates.stream().filter(source -> {
            if (!namedSheets.isEmpty() && !WorksheetReportEvidence.belongsToSheet(source, namedSheets)) return false;
            return !worksheet(source) || source.content().lines().anyMatch(line -> line.stripLeading().startsWith("|"));
        }).toList();
    }


    public static List<RetrievedChunk> selectWithinBudget(List<RetrievedChunk> chunks, Set<String> allowed, int maxChars) {
        if (chunks == null || allowed == null || allowed.isEmpty()) return List.of();
        int remaining = Math.max(1, maxChars);
        Set<String> seen = new HashSet<>();
        List<RetrievedChunk> selected = new ArrayList<>();
        for (RetrievedChunk chunk : chunks) {
            if (chunk == null || chunk.documentId() == null || !allowed.contains(chunk.documentId())
                    || chunk.chunkId() == null || chunk.chunkId().isBlank() || chunk.content() == null
                    || chunk.content().isBlank() || !seen.add(chunk.chunkId())) continue;
            String content = chunk.content();
            if (content.length() > remaining) {
                content = content.substring(0, remaining);
                if (Character.isHighSurrogate(content.charAt(content.length() - 1))) {
                    content = content.substring(0, content.length() - 1);
                }
                if (!content.isBlank()) selected.add(new RetrievedChunk(chunk.chunkId(), chunk.documentId(),
                        chunk.fileName(), content, chunk.section(), chunk.pageStart(), chunk.pageEnd(),
                        chunk.chunkIndex(), chunk.score()));
                break;
            }
            selected.add(chunk);
            remaining -= content.length();
            if (remaining == 0) break;
        }
        return selected;
    }
}
