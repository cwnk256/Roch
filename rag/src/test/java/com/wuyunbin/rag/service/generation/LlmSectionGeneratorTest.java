package com.wuyunbin.rag.service.generation;

import com.wuyunbin.rag.dto.DocumentTaskType;
import com.wuyunbin.rag.dto.RetrievedChunk;
import com.wuyunbin.rag.persistence.chunk.DocumentChunkEntity;
import com.wuyunbin.rag.persistence.chunk.DocumentChunkJpaRepository;
import com.wuyunbin.rag.service.ExcelDocumentParser;
import com.wuyunbin.rag.service.generation.model.Claim;
import com.wuyunbin.rag.service.generation.model.ReportSectionPlan;
import com.wuyunbin.rag.service.generation.model.SupportStatus;
import com.wuyunbin.rag.service.task.DocumentTaskProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.DefaultResourceLoader;

import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class LlmSectionGeneratorTest {
    @Test void worksheetPromptUsesNamedSheetRowsBeforeSpendingTheQuestionBudget() {
        var note = new RetrievedChunk("derived", "book", "x.xlsx", "这是一个包含3行数据的表格", "验收成绩", null, null, 1, 1);
        var other = new RetrievedChunk("old", "book", "x.xlsx", "| Q17 | 2 |", "上轮记录", null, null, 2, 1);
        var row = new RetrievedChunk("table", "book", "x.xlsx", "| Q17 | 4 |", "验收成绩", null, null, 3, 1);
        var hits = List.of(note, other, row);
        assertEquals(List.of(row), LlmSectionGenerator.reportSources(hits, "在验收成绩工作表中，Q17 排第几？"));
        assertEquals(List.of(row), LlmSectionGenerator.reportSources(hits, "工作表《验收成绩》中，Q17 排第几？"));
        assertEquals(List.of(other, row), LlmSectionGenerator.reportSources(hits, "比较两个工作表中的排名"));
        assertEquals(List.of(row), LlmSectionGenerator.reportSources(hits, "工作表《验收成绩》中有哪些需要核对的记录？"));
        assertEquals(List.of(other, row), LlmSectionGenerator.reportSources(hits,
                "对照工作表《验收成绩》和《上轮记录》工作表，列出所有差异。"));
    }

    private static final String SOURCE_TEXT = "该设备已经通过审核。";
    private static final ReportSectionPlan PLAN = new ReportSectionPlan("逐项核对", "1. 是否通过审核\n2. 谁确认");
    private static final RetrievedChunk SOURCE = new RetrievedChunk(
            "chunk-1", "doc-1", "report.pdf", SOURCE_TEXT, "审核", 4, 4, 0, 0.9);
    private static final String SUPPORTED_RESPONSE = """
            {"claims":[{"question":1,"text":"该设备已经通过审核。","citations":[{"source":1,"quote":"该设备已经通过审核。"}]}],"unattributedText":""}
            """;

    private final ChatClient chatClient = mock(ChatClient.class);
    private final ChatClient.CallResponseSpec response = mock(ChatClient.CallResponseSpec.class);
    private LlmSectionGenerator generator;

    @BeforeEach
    void setUp() {
        var request = mock(ChatClient.ChatClientRequestSpec.class);
        when(chatClient.prompt()).thenReturn(request);
        when(request.user(anyString())).thenReturn(request);
        when(request.call()).thenReturn(response);

        var chunks = mock(DocumentChunkJpaRepository.class);
        var stored = new DocumentChunkEntity();
        stored.setChunkId("chunk-1");
        stored.setDocMd5("doc-1");
        stored.setContent(SOURCE_TEXT);
        stored.setFileName("report.pdf");
        stored.setPageStart(4);
        stored.setPageEnd(4);
        when(chunks.findById("chunk-1")).thenReturn(Optional.of(stored));
        var judge = mock(ClaimSupportJudge.class);
        when(judge.judge(anyString(), anyList()))
                .thenReturn(new ClaimSupportJudge.Judgment(SupportStatus.SUPPORTED, "引文直接支持。"));
        var properties = new DocumentTaskProperties();
        properties.setMaxContextChars(1);
        generator = new LlmSectionGenerator(chatClient, new PromptTemplates(new DefaultResourceLoader()),
                properties, new ClaimVerifier(chunks, judge));
    }

    @Test void explicitTableReferencesAreBoundToTheNumberedQuestion() {
        var first = new ClaimVerifier.Citation(1, "A 11", null, "caption", List.of("甲为11"), "表1 原始指标");
        var second = new ClaimVerifier.Citation(1, "A 12", null, "caption", List.of("甲为12"), "表12 其他指标");
        var noCaption = new ClaimVerifier.Citation(1, "A 13");
        var scope = new TableQuestionScope("1. 按表1回答。\n2. 按表12回答。\n3. 给出正文说明。");
        assertTrue(scope.allows(1, first));
        assertFalse(scope.allows(1, second));
        assertFalse(scope.allows(1, noCaption));
        assertTrue(scope.allows(2, second));
        assertTrue(scope.allows(3, noCaption));
        assertFalse(scope.allows(4, first));
        assertFalse(scope.allows(null, second));
    }
    @Test void anchoredBatchResolvesOnlyAnOfferedIdAndDisregardsModelTranscription() throws Exception {
        var storage = mock(com.wuyunbin.rag.service.storage.DocumentStorage.class);
        byte[] bytes = SOURCE_TEXT.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String digest = org.springframework.util.DigestUtils.md5DigestAsHex(bytes);
        when(storage.load(digest)).thenReturn(Optional.of(new com.wuyunbin.rag.service.storage.DocumentStorage.StoredDocument(
                digest,"source.txt",bytes)));
        var chunks = mock(DocumentChunkJpaRepository.class);
        var row = new DocumentChunkEntity();
        row.setDocMd5(digest);
        row.setContent(SOURCE_TEXT);
        row.setFileName("source.txt");
        when(chunks.findById("c")).thenReturn(Optional.of(row));
        var judge = mock(ClaimSupportJudge.class);
        when(judge.judge(anyString(), anyList())).thenReturn(new ClaimSupportJudge.Judgment(SupportStatus.SUPPORTED,"原文支持。"));
        var generator = new LlmSectionGenerator(chatClient, new PromptTemplates(new DefaultResourceLoader()),
                new DocumentTaskProperties(), new ClaimVerifier(chunks, judge, new OriginalPassages(storage,null,null,null)));
        when(response.content()).thenReturn("""
                {"claims":[{"question":1,"text":"该设备已经通过审核。","evidenceIds":["S1E1"],"citations":[{"source":1,"quote":"模型伪造"}]},
                           {"question":2,"text":"负责人已签字。","evidenceIds":["S9E9"]}]}
                """);
        var shown = new ArrayList<ClaimVerifier.AnchorSpan>();
        var result = generator.generateAnchoredBatch(DocumentTaskType.REPORT,PLAN,
                List.of(new RetrievedChunk("c",digest,"source.txt",SOURCE_TEXT,null,null,null,0,1)),Set.of(digest),"batch",
                120, shown::addAll);
        assertEquals(List.of(new ClaimVerifier.AnchorSpan("c", digest, null, null, 0, SOURCE_TEXT.length(), 1),
                new ClaimVerifier.AnchorSpan("c", digest, null, null, 0, SOURCE_TEXT.length(), 2)), shown);
        assertEquals(List.of(SupportStatus.SUPPORTED,SupportStatus.INSUFFICIENT),result.claims().stream().map(Claim::supportStatus).toList());
        assertEquals(SOURCE_TEXT,result.evidences().getFirst().quote());
        assertTrue(result.evidences().getFirst().nativeLocation().startsWith("原文字符"));
    }

    @Test void tableAnswerUsesAnOfferedFactNumberInsteadOfModelTranscription() {
        var verifier = mock(ClaimVerifier.class);
        String proven = "甲工厂的质检得分为17.5，排名第2";
        var citation = new ClaimVerifier.Citation(1, SOURCE_TEXT, null, "数据表", List.of(proven), "表3 数据表");
        when(verifier.evidenceOptions(anyList(), anyString(), anyInt()))
                .thenReturn(new ClaimVerifier.EvidenceOptions("[S1E1]", Map.of("S1E1", citation)));
        when(verifier.verifyStrict(anyString(), anyString(), anyList(), anyList(), anySet())).thenAnswer(call ->
                new ClaimVerifier.VerifiedClaim(Claim.unsupported(call.getArgument(0), call.getArgument(1), "测试"), List.of()));
        var anchored = new LlmSectionGenerator(chatClient, new PromptTemplates(new DefaultResourceLoader()),
                new DocumentTaskProperties(), verifier);
        when(response.content()).thenReturn("""
                {"claims":[{"question":1,"text":"甲工厂的质检得分为9.3。","evidenceIds":["S1E1"],"tableFact":1},
                           {"question":2,"text":"猜测的排名。","evidenceIds":["S1E1"],"tableFact":9}]}
                """);
        var plan = new ReportSectionPlan("核对", "1. 表3的对象得分和排名\n2. 表3的另外一项");
        var result = anchored.generateAnchoredBatch(DocumentTaskType.REPORT, plan, List.of(SOURCE), Set.of("doc-1"),
                "batch", 150, ignored -> {});
        assertEquals(proven, result.claims().getFirst().text());
        verify(verifier).verifyStrict(anyString(), eq(proven), eq(List.of(citation)), eq(List.of(SOURCE)), eq(Set.of("doc-1")));
        verify(verifier).verifyStrict(anyString(), eq("猜测的排名。"), eq(java.util.Collections.singletonList(null)),
                eq(List.of(SOURCE)), eq(Set.of("doc-1")));
    }

    @Test void rejectsARealButWrongMetricOrObjectFromTheAuthorizedPhysicalTable() {
        var verifier = mock(ClaimVerifier.class);
        String correct = "中国的国家/地区影响度得分为7.22";
        String wrongMetric = "中国的国家/地区贡献度得分为5.32";
        String wrongObject = "美国的国家/地区影响度得分为9.33";
        var citation = new ClaimVerifier.Citation(1, SOURCE_TEXT, null,
                String.join("；", correct, wrongMetric, wrongObject),
                List.of(correct, wrongMetric, wrongObject), "表11 数据表");
        when(verifier.evidenceOptions(anyList(), anyString(), anyInt()))
                .thenReturn(new ClaimVerifier.EvidenceOptions("", Map.of("S1E1", citation)));
        when(verifier.verifyStrict(anyString(), anyString(), anyList(), anyList(), anySet())).thenAnswer(call ->
                new ClaimVerifier.VerifiedClaim(Claim.unsupported(call.getArgument(0), call.getArgument(1), "测试"), List.of()));
        var anchored = new LlmSectionGenerator(chatClient, new PromptTemplates(new DefaultResourceLoader()),
                new DocumentTaskProperties(), verifier);
        when(response.content()).thenReturn("""
                {"claims":[{"question":1,"text":"","evidenceIds":["S1E1"],"tableFact":2},
                           {"question":2,"text":"美国的国家/地区影响度得分为9.33","evidenceIds":["S1E1"]},
                           {"question":3,"text":"","evidenceIds":["S1E1"],"tableFact":1}]}
                """);
        var plan = new ReportSectionPlan("核对", """
                1. 描述表11中国的国家/地区影响度。
                2. 描述表11中国的国家/地区影响度。
                3. 描述表11中国的国家/地区影响度。
                """);
        var result = anchored.generateAnchoredBatch(DocumentTaskType.REPORT, plan, List.of(SOURCE), Set.of("doc-1"),
                "batch", 1000, ignored -> {});

        assertEquals(correct, result.claims().getLast().text());
        verify(verifier, times(2)).verifyStrict(anyString(), anyString(), eq(Collections.singletonList(null)),
                eq(List.of(SOURCE)), eq(Set.of("doc-1")));
        verify(verifier).verifyStrict(anyString(), eq(correct), eq(List.of(citation)),
                eq(List.of(SOURCE)), eq(Set.of("doc-1")));
    }

    @Test void canonicalizesOnlyAnExactObjectMetricValueAndRankFromTheCitedRow() {
        var verifier = mock(ClaimVerifier.class);
        String physical = "中国的国家研究前沿热度指数得分为23.10，排名第1";
        var citation = new ClaimVerifier.Citation(1, SOURCE_TEXT, null, physical, List.of(physical), "表8 数据表");
        when(verifier.evidenceOptions(anyList(), anyString(), anyInt()))
                .thenReturn(new ClaimVerifier.EvidenceOptions("", Map.of("S1E1", citation)));
        when(verifier.verifyStrict(anyString(), anyString(), anyList(), anyList(), anySet())).thenAnswer(call -> {
            String text = call.getArgument(1);
            SupportStatus result = physical.equals(text) ? SupportStatus.SUPPORTED : SupportStatus.INSUFFICIENT;
            return new ClaimVerifier.VerifiedClaim(new Claim(call.getArgument(0), text, List.of(), result, "测试", true), List.of());
        });
        var anchored = new LlmSectionGenerator(chatClient, new PromptTemplates(new DefaultResourceLoader()),
                new DocumentTaskProperties(), verifier);
        when(response.content()).thenReturn("""
                {"claims":[{"question":1,"text":"表8中，中国的热度指数得分是23.1分，排名第一。","evidenceIds":["S1E1"]},
                           {"question":2,"text":"中国的热度指数得分是23.10分，排名第二。","evidenceIds":["S1E1"]},
                           {"question":3,"text":"中国的热度指数得分是23.10万元，排名第一。","evidenceIds":["S1E1"]},
                           {"question":4,"text":"中国的热度指数得分不是23.10分，排名第一。","evidenceIds":["S1E1"]}]}
                """);
        var plan = new ReportSectionPlan("核对", """
                1. 描述表8中中国的热度指数。
                2. 描述表8中中国的热度指数。
                3. 描述表8中中国的热度指数。
                4. 描述表8中中国的热度指数。
                """);
        var result = anchored.generateAnchoredBatch(DocumentTaskType.REPORT, plan, List.of(SOURCE), Set.of("doc-1"),
                "batch", 1000, ignored -> {});

        assertEquals(physical, result.claims().getFirst().text());
        assertEquals(List.of(SupportStatus.SUPPORTED, SupportStatus.INSUFFICIENT, SupportStatus.INSUFFICIENT, SupportStatus.INSUFFICIENT),
                result.claims().stream().map(Claim::supportStatus).toList());
    }

    @Test void derivesOnlyTheUniqueRequestedTableValueFromAuthorizedOriginalEvidence() {
        var verifier = mock(ClaimVerifier.class);
        String score = "中国的国家/地区影响度得分为7.22";
        var citation = new ClaimVerifier.Citation(1, SOURCE_TEXT, null, score,
                List.of(score, "中国的国家/地区影响度排名为2",
                        "中国的国家/地区贡献度得分为5.32", "美国的国家/地区影响度得分为8.46"), "表11 数据表");
        when(verifier.evidenceOptions(anyList(), anyString(), anyInt()))
                .thenReturn(new ClaimVerifier.EvidenceOptions("", Map.of("S1E1", citation)));
        stubVerification(verifier);
        var anchored = new LlmSectionGenerator(chatClient, new PromptTemplates(new DefaultResourceLoader()),
                new DocumentTaskProperties(), verifier);
        when(response.content()).thenReturn("""
                {"claims":[{"question":1,"text":"没有找到依据。","evidenceIds":[]},
                           {"question":2,"text":"尚未找到依据。","evidenceIds":[]}]}
                """);
        var plan = new ReportSectionPlan("核对", """
                1. 表11中国的国家/地区影响度是多少？
                2. 表11中国的国家/地区影响度是多少，排名第几？
                """);
        var result = anchored.generateAnchoredBatch(DocumentTaskType.REPORT, plan, List.of(SOURCE), Set.of("doc-1"),
                "batch", 1000, ignored -> {});

        assertEquals(List.of(score, "尚未找到依据。"), result.claims().stream().map(Claim::text).toList());
        assertEquals(List.of(SupportStatus.SUPPORTED, SupportStatus.INSUFFICIENT),
                result.claims().stream().map(Claim::supportStatus).toList());
    }

    @Test
    void invalidCitationsDowngradeOnlyTheirClaimAndQuestionOrderIsRestored() {
        when(response.content()).thenReturn("""
                {"claims":[
                  {"question":2,"text":"审核负责人明确。","citations":[{"source":null,"quote":"审核负责人"},{"source":1,"quote":"该设备已经通过审核。"}]},
                  {"question":1,"text":"该设备已经通过审核。","citations":[{"source":1,"quote":"该设备已经通过审核。"}]},
                  {"question":3,"text":"审核条件明确。","citations":[{"source":"2","quote":"审核条件"}]},
                  {"question":4,"text":"审核手续完毕。","citations":[{"source":2,"quote":"审核手续"}]}
                ]}
                """);

        var section = generator.generateBatch(DocumentTaskType.REPORT, PLAN, List.of(SOURCE), Set.of("doc-1"),
                "section-1-batch-1", true);

        assertEquals(List.of(SOURCE_TEXT, "审核负责人明确。", "审核条件明确。", "审核手续完毕。"),
                section.claims().stream().map(Claim::text).toList());
        assertEquals(List.of(SupportStatus.SUPPORTED, SupportStatus.INSUFFICIENT,
                SupportStatus.INSUFFICIENT, SupportStatus.INSUFFICIENT), section.claims().stream().map(Claim::supportStatus).toList());
        assertEquals(1, section.evidences().size());
        assertEquals(4, section.evidences().getFirst().pageStart());
        assertEquals(section.claims().getFirst().evidenceIds(), section.claims().get(1).evidenceIds());
        verify(response).content();
    }

    @Test
    void malformedJsonIsRetriedOnceAndBatchesHaveDistinctClaimIds() {
        when(response.content()).thenReturn("{", SUPPORTED_RESPONSE, SUPPORTED_RESPONSE);

        var first = generator.generateBatch(DocumentTaskType.REPORT, PLAN, List.of(SOURCE), Set.of("doc-1"),
                "section-1-batch-1", true);
        var second = generator.generateBatch(DocumentTaskType.REPORT, PLAN, List.of(SOURCE), Set.of("doc-1"),
                "section-1-batch-2", true);

        assertEquals(SupportStatus.SUPPORTED, first.claims().getFirst().supportStatus());
        assertEquals(SupportStatus.SUPPORTED, second.claims().getFirst().supportStatus());
        assertNotEquals(first.claims().getFirst().claimId(), second.claims().getFirst().claimId());
        verify(response, times(3)).content();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anchoredRetryOffersOnlyTheTopEvidencePerQuestionAndRejectsDroppedIds(boolean timeout) {
        var verifier = mock(ClaimVerifier.class);
        var approval = new ClaimVerifier.Citation(1, SOURCE_TEXT);
        String confirmerText = "由供应商确认。";
        var confirmerChunk = new RetrievedChunk("chunk-2", "doc-1", "report.pdf", confirmerText, "审核", 5, 5, 1, 0.8);
        var confirmer = new ClaimVerifier.Citation(2, confirmerText);
        var supplement = new ClaimVerifier.Citation(1, "流程安排另行通知。");
        var other = new ClaimVerifier.Citation(1, "文档附有审核记录。");
        var approvalChunk = new RetrievedChunk("chunk-1", "doc-1", "report.pdf",
                SOURCE_TEXT + "\n" + other.quote() + "\n" + supplement.quote(), "审核", 4, 4, 0, 0.9);
        Map<String, ClaimVerifier.Citation> options = new LinkedHashMap<>();
        options.put("S1E1", approval);
        options.put("S2E2", confirmer);
        options.put("S1E3", supplement);
        options.put("S1E4", other);
        when(verifier.evidenceOptions(anyList(), anyString(), anyInt())).thenReturn(new ClaimVerifier.EvidenceOptions("", options));
        stubVerification(verifier);
        var anchored = new LlmSectionGenerator(chatClient, new PromptTemplates(new DefaultResourceLoader()),
                new DocumentTaskProperties(), verifier);
        String answer = """
                {"claims":[{"question":2,"text":"由供应商确认。","evidenceIds":["S2E2"]},
                           {"question":1,"text":"文档附有审核记录。","evidenceIds":["S1E4"]}]}
                """;
        if (timeout) {
            when(response.content()).thenThrow(new IllegalStateException(new SocketTimeoutException("timeout"))).thenReturn(answer);
        } else {
            when(response.content()).thenReturn("{", answer);
        }

        var questions = List.of(new SectionGenerator.QuestionEvidence(1, "是否通过审核", List.of("chunk-1")),
                new SectionGenerator.QuestionEvidence(2, "谁确认", List.of("chunk-2")));
        var attempts = new ArrayList<List<ClaimVerifier.AnchorSpan>>();
        var result = anchored.generateAnchoredBatch(DocumentTaskType.REPORT, PLAN, List.of(approvalChunk, confirmerChunk),
                Set.of("doc-1"), "batch", 200, questions, attempts::add);

        var prompt = ArgumentCaptor.forClass(String.class);
        verify(chatClient.prompt(), times(2)).user(prompt.capture());
        assertTrue(prompt.getAllValues().getFirst().contains("[S1E4]"));
        assertFalse(prompt.getAllValues().getFirst().contains("[S1E3]"));
        assertTrue(prompt.getAllValues().getLast().contains("[S1E1]"));
        assertTrue(prompt.getAllValues().getLast().contains("[S2E2]"));
        assertFalse(prompt.getAllValues().getLast().contains("[S1E4]"));
        assertFalse(prompt.getAllValues().getLast().contains("[S1E3]"));
        assertEquals(List.of(SupportStatus.INSUFFICIENT, SupportStatus.SUPPORTED),
                result.claims().stream().map(Claim::supportStatus).toList());
        var approvalSpan = new ClaimVerifier.AnchorSpan("chunk-1", "doc-1", 4, 4, 0, SOURCE_TEXT.length(), 1);
        var otherSpan = new ClaimVerifier.AnchorSpan("chunk-1", "doc-1", 4, 4, SOURCE_TEXT.length() + 1, other.quote().length(), 1);
        var confirmerSpan = new ClaimVerifier.AnchorSpan("chunk-2", "doc-1", 5, 5, 0, confirmerText.length(), 2);
        assertEquals(List.of(List.of(approvalSpan, otherSpan, confirmerSpan), List.of(approvalSpan, confirmerSpan)), attempts);
    }

    @Test
    void anchoredBatchReservesEvidenceForEachQuestionAndRejectsOtherQuestionsIds() {
        String confirmerText = "结果由供应商确认。";
        var confirmerChunk = new RetrievedChunk("chunk-2", "doc-1", "report.pdf", confirmerText, "审核", 5, 5, 1, 0.8);
        var approval = new ClaimVerifier.Citation(1, SOURCE_TEXT);
        var supplement = new ClaimVerifier.Citation(1, "设备例行审核流程另行安排。");
        var confirmer = new ClaimVerifier.Citation(2, confirmerText);
        Map<String, ClaimVerifier.Citation> options = new LinkedHashMap<>();
        options.put("S1E1", approval);
        options.put("S1E2", supplement);
        options.put("S2E3", confirmer);
        var verifier = mock(ClaimVerifier.class);
        when(verifier.evidenceOptions(anyList(), anyString(), anyInt()))
                .thenReturn(new ClaimVerifier.EvidenceOptions("", options));
        stubVerification(verifier);
        var anchored = new LlmSectionGenerator(chatClient, new PromptTemplates(new DefaultResourceLoader()),
                new DocumentTaskProperties(), verifier);
        when(response.content()).thenReturn("""
                {"claims":[{"question":2,"text":"结果由供应商确认。","evidenceIds":["S2E3"]},
                           {"question":1,"text":"该设备已经通过审核。","evidenceIds":["S1E1"]},
                           {"question":1,"text":"供应商审批了设备。","evidenceIds":["S1E1","S2E3"]}]}
                """);
        var questions = List.of(new SectionGenerator.QuestionEvidence(1, "是否通过审核", List.of("chunk-1")),
                new SectionGenerator.QuestionEvidence(2, "谁确认", List.of("chunk-2")));
        int budget = ClaimVerifier.renderOption("S1E1", approval).length() + ClaimVerifier.renderOption("S2E3", confirmer).length();

        var result = anchored.generateAnchoredBatch(DocumentTaskType.REPORT, PLAN, List.of(SOURCE, confirmerChunk),
                Set.of("doc-1"), "batch", budget, questions, ignored -> {});

        var prompt = ArgumentCaptor.forClass(String.class);
        verify(chatClient.prompt()).user(prompt.capture());
        assertTrue(prompt.getValue().contains("第 1 题可用证据编号：S1E1\n"));
        assertTrue(prompt.getValue().contains("第 2 题可用证据编号：S2E3\n"));
        assertFalse(prompt.getValue().contains("S1E2"));
        assertEquals(List.of(SupportStatus.SUPPORTED, SupportStatus.INSUFFICIENT, SupportStatus.SUPPORTED),
                result.claims().stream().map(Claim::supportStatus).toList());
    }

    @Test
    void anchoredResponseKeepsValidFactsWhenOtherQuestionIndexesAreInvalidOrOmitted() {
        var verifier = mock(ClaimVerifier.class);
        var approval = new ClaimVerifier.Citation(1, SOURCE_TEXT);
        when(verifier.evidenceOptions(anyList(), anyString(), anyInt())).thenReturn(new ClaimVerifier.EvidenceOptions(
                "[S1E1] " + SOURCE_TEXT, Map.of("S1E1", approval)));
        stubVerification(verifier);
        var anchored = new LlmSectionGenerator(chatClient, new PromptTemplates(new DefaultResourceLoader()),
                new DocumentTaskProperties(), verifier);
        when(response.content()).thenReturn("""
                {"claims":[{"question":1,"text":"该设备已经通过审核。","evidenceIds":["unknown"]},
                           {"question":1,"text":"该设备已经通过审核。","evidenceIds":["S1E1"]},
                           {"question":3,"text":"流程安排另行通知。","evidenceIds":["S1E1"]},
                           {"text":"负责人已签字。","evidenceIds":["S1E1"]}]}
                """);

        var result = anchored.generateAnchoredBatch(DocumentTaskType.REPORT, PLAN, List.of(SOURCE), Set.of("doc-1"),
                "batch", 200, ignored -> {});

        assertEquals(SOURCE_TEXT, result.claims().getFirst().text());
        assertEquals(SupportStatus.SUPPORTED, result.claims().getFirst().supportStatus());
        assertEquals(1, result.claims().stream().filter(claim -> claim.text().equals(SOURCE_TEXT)).count());
        assertTrue(result.claims().get(1).text().contains("谁确认"));
        assertTrue(result.claims().subList(1, 4).stream().allMatch(claim -> claim.supportStatus() == SupportStatus.INSUFFICIENT));
        verify(response).content();
    }

    @Test void unnumberedSectionRetainsAllOriginalFactsWithinItsBudget() {
        String text = "每天核对库存。供应商负责签字。周末暂停收货。异常单独登记。";
        var chunk = new RetrievedChunk("chunk-1", "doc-1", "report.pdf", text, "审核", 4, 4, 0, 0.9);
        Map<String, ClaimVerifier.Citation> citations = new LinkedHashMap<>();
        for (String fact : text.split("(?<=。)")) {
            citations.put("S1E" + (citations.size() + 1), new ClaimVerifier.Citation(1, fact));
        }
        var verifier = mock(ClaimVerifier.class);
        when(verifier.evidenceOptions(anyList(), anyString(), anyInt()))
                .thenReturn(new ClaimVerifier.EvidenceOptions("", citations));
        stubVerification(verifier);
        var anchored = new LlmSectionGenerator(chatClient, new PromptTemplates(new DefaultResourceLoader()),
                new DocumentTaskProperties(), verifier);
        when(response.content()).thenReturn("""
                {"claims":[{"question":1,"text":"每天核对库存。","evidenceIds":["S1E1"]},
                           {"question":1,"text":"供应商负责签字。","evidenceIds":["S1E2"]},
                           {"question":1,"text":"周末暂停收货。","evidenceIds":["S1E3"]},
                           {"question":1,"text":"异常单独登记。","evidenceIds":["S1E4"]}]}
                """);
        var attempts = new ArrayList<List<ClaimVerifier.AnchorSpan>>();
        var result = anchored.generateAnchoredBatch(DocumentTaskType.REPORT,
                new ReportSectionPlan("核查", "逐条说明所有要求。"), List.of(chunk), Set.of("doc-1"), "batch",
                120, attempts::add);

        assertEquals(4, result.claims().stream().filter(claim -> claim.supportStatus() == SupportStatus.SUPPORTED).count());
        assertEquals(4, attempts.getFirst().size());
        assertTrue(attempts.getFirst().stream().allMatch(span -> span.question() == null));
    }

    private static void stubVerification(ClaimVerifier verifier) {
        when(verifier.verifyStrict(anyString(), anyString(), anyList(), anyList(), anySet())).thenAnswer(call -> {
            List<ClaimVerifier.Citation> citations = call.getArgument(2);
            SupportStatus status = !citations.isEmpty() && citations.stream().noneMatch(java.util.Objects::isNull)
                    ? SupportStatus.SUPPORTED : SupportStatus.INSUFFICIENT;
            return new ClaimVerifier.VerifiedClaim(new Claim(call.getArgument(0), call.getArgument(1), List.of(),
                    status, "测试", true), List.of());
        });
    }

    @Test
    void persistentTimeoutIsExposedAsABatchFailureAfterOneRetry() {
        when(response.content()).thenThrow(new IllegalStateException(new SocketTimeoutException("timeout")));

        var failure = assertThrows(SectionGenerator.BatchFailure.class,
                () -> generator.generateBatch(DocumentTaskType.REPORT, PLAN, List.of(SOURCE), Set.of("doc-1"),
                        "section-1-batch-1", true));

        assertEquals(SectionGenerator.BatchFailureKind.TIMEOUT, failure.failureKind());
        verify(response, times(2)).content();
    }

    @Test
    void unexpectedProgrammingErrorsAreNotRetried() {
        var error = new NullPointerException("test plumbing");
        when(response.content()).thenThrow(error);

        assertSame(error, assertThrows(NullPointerException.class,
                () -> generator.generateBatch(DocumentTaskType.REPORT, PLAN, List.of(SOURCE), Set.of("doc-1"),
                        "section-1-batch-1", true)));
        verify(response).content();
    }

    @Test void retriesOnlyTheCurrentReportQuestionWhenItsModelJsonIsMalformed() {
        var invalid = assertThrows(tools.jackson.core.JacksonException.class, () ->
                tools.jackson.databind.json.JsonMapper.builder().build().readTree("{]"));
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenThrow(invalid).thenReturn(
                new LlmSectionGenerator.SectionDraft(List.of(), ""));
        var attempts = new ArrayList<List<RetrievedChunk>>();
        generator.generateReportQuestion(DocumentTaskType.REPORT, PLAN, List.of(SOURCE), Set.of("doc-1"),
                "batch", "设备是否通过审核？", attempts::add);
        assertEquals(List.of(List.of(SOURCE), List.of(SOURCE)), attempts);
        verify(response, times(2)).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void recoversTheExactWarehouseProcedureWithoutStrengtheningItsObligation() {
        String source = "北仓 Q17 停电后由值班员在 12 分钟内登记温度。";
        var hit = textSource("warehouse", "仓库指南.txt", source);
        var report = originalReportGenerator(List.of(hit));
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(
                new LlmSectionGenerator.DraftClaim("北仓 Q17 停电后值班员必须在 12 分钟内登记温度。",
                        List.of(new ClaimVerifier.Citation(1, source))),
                new LlmSectionGenerator.DraftClaim("资料不足。", List.of())), "未找到依据。"));

        String question = "北仓 Q17 停电后由谁在多久内登记温度？";
        var result = report.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("应急处理", question),
                List.of(hit), Set.of("warehouse"), "warehouse", question, ignored -> {});

        assertEquals(List.of(source), result.claims().stream().map(Claim::text).toList());
        assertEquals(SupportStatus.SUPPORTED, result.claims().getFirst().supportStatus());
        assertEquals(source, result.evidences().getFirst().quote());
    }

    @Test void answersAnExplicitInspectionQuestionWithTheCompleteOriginalSentence() {
        String expected = "建议每月巡检 K17 设备。";
        var hit = textSource("maintenance", "维护指南.txt", "常规环境下，K17 设备必须按每 30 天一次的固定周期校准。\n"
                + "建议每月巡检 K17 设备。\n必须每月巡检 K18 设备。");
        var report = originalReportGenerator(List.of(hit));
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(
                new LlmSectionGenerator.DraftClaim("建议每月巡检。", List.of(new ClaimVerifier.Citation(1, expected)))), ""));
        String question = "K17 每月巡检的要求强度是什么？";
        var result = report.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("维护", question),
                List.of(hit), Set.of(hit.documentId()), "inspection", question, ignored -> {});

        assertEquals(expected, result.content());
        assertEquals(expected, result.evidences().getFirst().quote());
        assertEquals(SupportStatus.SUPPORTED, result.claims().getFirst().supportStatus());
        verify(response, never()).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void leavesCompoundOrConflictingInspectionQuestionsToNormalGeneration() {
        String source = "建议每月巡检 K17 设备。\n必须每月巡检 K17 设备。";
        var hit = textSource("manual", "maintenance.txt", source);
        var report = originalReportGenerator(List.of(hit));
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));
        var questions = List.of("K17 每月巡检的要求强度是什么？", "K17 每月巡检的要求强度是什么？另外谁负责夜间巡检？");
        for (String question : questions) {
            var result = report.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("维护", question),
                    List.of(hit), Set.of(hit.documentId()), question, question, ignored -> {});
            assertEquals(SupportStatus.INSUFFICIENT, result.claims().getFirst().supportStatus());
        }
        verify(response, times(2)).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void extractsTheActorAndDeadlineForADifferentActionWithoutCrossingEntityBoundaries() {
        String expected = "机房 W31 告警后由值守人员在 4 分钟内登记故障。";
        var hit = textSource("alarm", "告警处置.txt", expected + "\n机房 W32 告警后由运维主管在 8 分钟内登记故障。"
                + "\n机房 W31 告警后由工程师在 3 分钟内切断电源。");
        var report = originalReportGenerator(List.of(hit));
        String question = "机房 W31 告警后谁在多久内登记故障？";
        var result = report.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("处置", question),
                List.of(hit), Set.of(hit.documentId()), "alarm", question, ignored -> {});
        assertEquals(expected, result.content());
        assertEquals(expected, result.evidences().getFirst().quote());
        verify(response, never()).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void retainsTheDeadlineAndItsAdvisoryQualifierFromTheSameOriginalSentence() {
        String expected = "值守人员可以在接到故障通知后9分钟内完成复核；该时限只是建议。";
        var hit = textSource("response", "告警处置.txt", "应急复核流程。\n" + expected
                + "\n值班主管必须在告警后4分钟内复核故障登记。\n");
        var report = originalReportGenerator(List.of(hit));
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(
                new LlmSectionGenerator.DraftClaim("值守人员应在收到故障通知后9分钟内复核。",
                        List.of(new ClaimVerifier.Citation(1, "值守人员可以在接到故障通知后9分钟内完成复核；")))), ""));
        String question = "值守人员的故障复核时限是多久，义务强度是什么？";
        var result = report.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("处置", question),
                List.of(hit), Set.of(hit.documentId()), "advisory", question, ignored -> {});
        assertEquals(expected, result.content());
        assertEquals(expected, result.evidences().getFirst().quote());
        assertEquals(SupportStatus.SUPPORTED, result.claims().getFirst().supportStatus());
        verify(response, never()).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void reportsMissingEvidenceForAnUnselectedDuplicateWorksheetObject() {
        String header = "| 设备 | 排名 |";
        String row = "| Q17 | 2 |";
        var hit = new RetrievedChunk("scores", "workbook", "scores.xlsx", header + "\n" + row,
                "验收成绩", null, null, 0, 0.9);
        var originals = mock(OriginalPassages.class);
        when(originals.rows("workbook")).thenReturn(List.of(new ExcelDocumentParser.NativeRow("验收成绩", "A2:B2", header, row),
                new ExcelDocumentParser.NativeRow("验收成绩", "A81:B81", header, "| Q17 | 3 |")));
        var report = originalReportGenerator(List.of(hit), originals);
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));
        String question = "在验收成绩工作表中，Q17 排第几名？";
        var result = report.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("成绩", question),
                List.of(hit), Set.of(hit.documentId()), "duplicate", question, ignored -> {});
        assertEquals(SupportStatus.INSUFFICIENT, result.claims().getFirst().supportStatus());
        assertTrue(result.evidences().isEmpty());
        verify(response, never()).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void readsAQuotedWorksheetInBothNamePositionsAndSubtractsItsTwoPhysicalRowColumns() {
        String sheet = "北坡 水样";
        String header = "| 设备编号 | 收样量（升） | 留样量（毫升） | 浊度 |";
        String selected = "| WT23 | 2.75 | 250 | 8 |";
        String other = "| WT24 | 40 | 250 | 4 |";
        var hit = new RetrievedChunk("water", "lab-book", "water.xlsx", header + "\n" + selected + "\n" + other,
                sheet, null, null, 0, 0.9);
        var originals = mock(OriginalPassages.class);
        when(originals.rows("lab-book")).thenReturn(List.of(new ExcelDocumentParser.NativeRow(sheet, "A2:D2", header, selected),
                new ExcelDocumentParser.NativeRow(sheet, "A3:D3", header, other),
                new ExcelDocumentParser.NativeRow("其他分站", "A2:D2", header, "| WT23 | 9 | 1 | 3 |")));
        when(originals.ocrAnchors(eq("lab-book"), any(), any())).thenReturn(Optional.of(List.of()));
        var report = originalReportGenerator(List.of(hit), originals);
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));

        var questions = List.of("在工作表《北坡 水样》中，WT23 的收样量是多少升？",
                "在《北坡 水样》工作表内，WT23 的收样量减去留样量的差额是多少升？写出算式。");
        var results = questions.stream().map(question -> report.generateReportQuestion(DocumentTaskType.REPORT,
                new ReportSectionPlan("水样核算", question), List.of(hit), Set.of(hit.documentId()), question, question,
                ignored -> {})).toList();

        assertTrue(results.getFirst().content().contains("2.75升"));
        assertTrue(results.getLast().content().contains("收样量（升）减去留样量（毫升）"));
        assertTrue(results.getLast().content().contains("2.75升 − 250毫升 = 2.5升"));
        for (var result : results) {
            assertEquals(SupportStatus.SUPPORTED, result.claims().getFirst().supportStatus());
            assertEquals(sheet + "!A2:D2", result.evidences().getFirst().nativeLocation());
            assertEquals(selected, result.evidences().getFirst().quote());
        }
        verify(response, never()).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void refusesAmbiguousColumnsDifferentDimensionsAndValuesFromAnotherRow() {
        String sheet = "冷却液";
        String header = "| 设备 | 总量（升） | 样品量（升） | 样品量（毫升） | 检查次数 | 检查用时（分） | 检查得分（分） |";
        String first = "| WT23 | 2 |  |  | 6 | 12 | 10 |";
        String other = "| WT24 | 40 | 1 | 1000 | 2 | 9 | 8 |";
        var hit = new RetrievedChunk("coolant", "book", "coolant.xlsx", header + "\n" + first + "\n" + other,
                sheet, null, null, 0, 0.9);
        var originals = mock(OriginalPassages.class);
        when(originals.rows("book")).thenReturn(List.of(new ExcelDocumentParser.NativeRow(sheet, "A2:G2", header, first),
                new ExcelDocumentParser.NativeRow(sheet, "A3:G3", header, other)));
        var report = originalReportGenerator(List.of(hit), originals);
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));
        var questions = List.of("工作表《冷却液》中，WT24 的总量减样品量是多少？",
                "工作表《冷却液》中，WT23 的总量减检查次数是多少？",
                "工作表《冷却液》中，WT23 的总量减样品量（升）是多少？",
                "工作表《冷却液》中，WT23 的检查用时减检查得分是多少？");

        for (String question : questions) {
            var result = report.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("水样核算", question),
                    List.of(hit), Set.of(hit.documentId()), question, question, ignored -> {});
            assertEquals(SupportStatus.INSUFFICIENT, result.claims().getFirst().supportStatus());
            assertTrue(result.evidences().isEmpty());
            assertTrue(result.claims().getFirst().reason().contains("同一原行"));
        }
        verify(response, never()).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void statesTheProvenWorksheetDifferenceWithoutGivingItAnUnverifiedBusinessMeaning() {
        String sheet = "物资流转";
        String header = "| 编号 | 出库件数 | 退库件数 |";
        String row = "| OUT1 | 14 | 3 |";
        var hit = new RetrievedChunk("ware", "stock-book", "stock.xlsx", header + "\n" + row, sheet, null, null, 0, 0.9);
        var originals = mock(OriginalPassages.class);
        when(originals.rows("stock-book")).thenReturn(List.of(new ExcelDocumentParser.NativeRow(sheet, "A2:C2", header, row)));
        when(originals.ocrAnchors(eq("stock-book"), any(), any())).thenReturn(Optional.of(List.of()));
        var report = originalReportGenerator(List.of(hit), originals);
        String question = "按工作表《物资流转》的 OUT1 记录，用出库件数减退库件数，算出净入账件数，并列算式。";

        var result = report.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("台账核算", question),
                List.of(hit), Set.of(hit.documentId()), question, question, ignored -> {});

        assertEquals(SupportStatus.SUPPORTED, result.claims().getFirst().supportStatus());
        assertTrue(result.content().contains("出库件数减去退库件数"));
        assertTrue(result.content().contains("14件 − 3件 = 11件"));
        assertFalse(result.content().contains("净入账件数"));
        assertEquals(row, result.evidences().getFirst().quote());
        verify(response, never()).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void readsArbitraryOriginalCellsUsingTheActualQualifiedRowKeyAndColumn() {
        String sheet = "标本留存";
        String header = "| 保存条件 | 架位标识 | 获准盘数 | 复核盘数（盘） |";
        String row = "| 避光冷藏 | SP-18 | 12 | 3 |";
        var hit = new RetrievedChunk("specimens", "catalog", "specimens.xlsx", header + "\n" + row,
                sheet, null, null, 0, .9);
        var originals = mock(OriginalPassages.class);
        when(originals.rows("catalog")).thenReturn(List.of(new ExcelDocumentParser.NativeRow(sheet, "A2:D2", header, row)));
        when(originals.ocrAnchors(eq("catalog"), any(), any())).thenReturn(Optional.of(List.of()));
        var report = originalReportGenerator(List.of(hit), originals);
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));

        var questions = List.of("工作表《标本留存》中，架位 SP-18 的保存条件是什么？",
                "工作表《标本留存》中，架位标识 SP-18 的获准盘数是多少盘？",
                "工作表《标本留存》中，架位 SP-18 的获准盘数减去复核盘数的差额是多少盘？");
        var expected = List.of("保存条件为避光冷藏", "获准盘数为12盘", "12盘 − 3盘 = 9盘");
        for (int index = 0; index < questions.size(); index++) {
            String question = questions.get(index);
            var result = report.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("取值核对", question),
                    List.of(hit), Set.of(hit.documentId()), question, question, ignored -> {});
            assertTrue(result.content().contains(expected.get(index)), result.content());
            assertEquals(SupportStatus.SUPPORTED, result.claims().getFirst().supportStatus());
            assertEquals(row, result.evidences().getFirst().quote());
        }
        String wrong = "工作表《标本留存》中，工作人员 SP-18 的保存条件是什么？";
        var rejected = report.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("取值核对", wrong),
                List.of(hit), Set.of(hit.documentId()), wrong, wrong, ignored -> {});
        assertEquals(SupportStatus.INSUFFICIENT, rejected.claims().getFirst().supportStatus());
        assertTrue(rejected.evidences().isEmpty());
        verify(response, never()).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void answersOnlyTheRequestedValueFromTheNamedPhysicalWorksheet() throws Exception {
        var storage = mock(com.wuyunbin.rag.service.storage.DocumentStorage.class);
        byte[] workbook;
        try (var source = getClass().getResourceAsStream("/traceability/fixtures/scores.xlsx")) {
            workbook = source.readAllBytes();
        }
        String id = org.springframework.util.DigestUtils.md5DigestAsHex(workbook);
        when(storage.load(id)).thenReturn(Optional.of(new com.wuyunbin.rag.service.storage.DocumentStorage.StoredDocument(
                id, "scores.xlsx", workbook)));
        var excel = new ExcelDocumentParser(null);
        var originals = new OriginalPassages(storage, null, null, excel);
        var hits = excel.nativeRows(new java.io.ByteArrayInputStream(workbook)).stream()
                .collect(java.util.stream.Collectors.groupingBy(ExcelDocumentParser.NativeRow::sheet)).entrySet().stream()
                .map(entry -> new RetrievedChunk(entry.getKey(), id, "scores.xlsx", entry.getValue().stream()
                        .map(ExcelDocumentParser.NativeRow::text).collect(java.util.stream.Collectors.joining("\n")),
                        entry.getKey(), null, null, 0, 0.9)).toList();
        var report = originalReportGenerator(hits, originals);
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));
        var questions = List.of("在验收成绩工作表中，Q17 排第几名？", "在验收成绩工作表中，Q18 的质检得分是多少？",
                "在验收成绩工作表中，Q19 返工多少次？");
        var values = List.of("排名第2", "质检得分为9.5分", "返工7次");
        var ranges = List.of("验收成绩!A2:D2", "验收成绩!A3:D3", "验收成绩!A4:D4");
        for (int index = 0; index < questions.size(); index++) {
            String question = questions.get(index);
            var result = report.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("成绩", question),
                    hits, Set.of(id), question, question, ignored -> {});
            assertTrue(result.content().contains(values.get(index)), result.content());
            assertEquals(SupportStatus.SUPPORTED, result.claims().getFirst().supportStatus());
            assertEquals(ranges.get(index), result.evidences().getFirst().nativeLocation());
        }
        verify(response, never()).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void keepsOneGapPerQuestionAndPreservesTheIndividualVerificationReasons() {
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(
                new LlmSectionGenerator.DraftClaim("李某确认。", List.of(new ClaimVerifier.Citation(1, "不存在的引文。"))),
                new LlmSectionGenerator.DraftClaim("不能确认。", List.of())), "也未识别人名。"));
        String question = "谁确认？";
        var result = generator.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("逐项核对", question),
                List.of(SOURCE), Set.of("doc-1"), "gap", question, ignored -> {});

        assertEquals(1, result.claims().size());
        var gap = result.claims().getFirst();
        assertTrue(gap.reason().contains("引文与检索片段或存档原文不匹配"));
        assertTrue(gap.reason().contains("陈述没有引用"));
        assertEquals(1, gap.evidenceIds().size());
    }

    @Test void recoversDirectFinancialFieldsAndComputesOnlyTheRequestedSamePeriodDifference() {
        var approval = textSource("approval", "approval.txt", """
                云岬雨量站校准项目｜预算变更批复
                第一条 本批复覆盖2031年第四季度。原核定季度总预算为42.8万元。
                第二条 经批准，本季度总预算调增3.6万元，调整后总预算为46.4万元，自2031年11月起执行。
                第三条 当年第三季度总预算为39.0万元，作为历史参照。
                """);
        var closing = textSource("closing", "closing.txt", """
                云岬雨量站校准项目｜财务结账摘录
                第一条 2031年第四季度实际支付人民币413000元，金额包括该季度全部已支付项目支出。
                第二条 本季度另有已签约未支付款19000元；该款尚未计入实际支付。
                第三条 2032年第一季度的付款数据尚未归档。
                """);
        var other = textSource("unrelated", "other.txt", """
                海口风向仪维护项目｜财务结账摘录
                第一条 2031年第四季度实际支付人民币412000元。
                """);
        var hits = List.of(approval, closing, other);
        var report = originalReportGenerator(hits);
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));
        var questions = List.of("2031年第四季度原预算、调整额与调整后总预算各是多少？",
                "当季实际支付多少元，折合多少万元？另列签约未支付金额，说明它是否计入实际支付。",
                "按调整后总预算减实际支付，当季还差多少万元？列出算式。",
                "2032年第一季度实际支付多少？材料不能确定时说明原因。");
        var results = questions.stream().map(question -> report.generateReportQuestion(DocumentTaskType.REPORT,
                new ReportSectionPlan("预算核对", "云岬雨量站校准项目\n" + question), hits,
                Set.of("approval", "closing", "unrelated"), question, question, ignored -> {})).toList();

        assertTrue(results.get(0).content().contains("42.8万元"));
        assertTrue(results.get(0).content().contains("3.6万元"));
        assertTrue(results.get(0).content().contains("46.4万元"));
        assertFalse(results.get(0).content().contains("39.0万元"));
        assertTrue(results.get(1).content().contains("413000元"));
        assertTrue(results.get(1).content().contains("41.3万元"));
        assertTrue(results.get(1).content().contains("19000元"));
        assertTrue(results.get(1).content().contains("未计入实际支付"));
        assertTrue(results.get(2).content().contains("46.4万元 − 41.3万元 = 5.1万元"));
        assertEquals(2, results.get(2).claims().getFirst().evidenceIds().size());
        assertTrue(results.get(3).content().contains("付款数据尚未归档"));
        assertFalse(results.get(3).content().contains("19000元"));
        assertTrue(results.stream().flatMap(result -> result.claims().stream())
                .allMatch(claim -> claim.supportStatus() == SupportStatus.SUPPORTED));
        assertTrue(results.stream().flatMap(result -> result.evidences().stream())
                .noneMatch(evidence -> evidence.documentId().equals("unrelated")));
    }

    @Test void refusesToCalculateFromDifferentQuartersOrFromForecasts() {
        var approval = textSource("approval", "approval.txt", """
                灯塔维护项目｜预算变更批复
                2090年第三季度调整后总预算为50万元。
                """);
        var closing = textSource("closing", "closing.txt", """
                灯塔维护项目｜财务结账摘录
                2090年第三季度预计实际支付40万元。
                2090年第四季度实际支付人民币41万元。
                """);
        var hits = List.of(approval, closing);
        var report = originalReportGenerator(hits);
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));
        String question = "按调整后总预算减实际支付，当季还差多少万元？";
        var result = report.generateReportQuestion(DocumentTaskType.REPORT,
                new ReportSectionPlan("预算核对", "灯塔维护项目\n" + question), hits,
                Set.of("approval", "closing"), "mismatch", question, ignored -> {});
        assertEquals(SupportStatus.INSUFFICIENT, result.claims().getFirst().supportStatus());
        assertTrue(result.evidences().isEmpty());
        assertFalse(result.content().contains("50万元"));
        verify(response).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void derivesFinancialAnswersFromInlineProjectAndQuarterWithoutACanonicalTitle() {
        var approval = textSource("approval", "approval.txt", """
                码头设施投资核对记录。
                第1行事项：2040年第二季度古塔港项目原核定预算为32.0万元，随后减少2.0万元，调整后总预算为30.0万元。
                第2行事项：相邻的东湾港项目原预算为70万元，使用另一套台账。
                """);
        var closing = textSource("closing", "closing.txt", """
                财务结算与归档记录。
                第1行事项：2040 年第 2 季度古塔港项目实际支付241,000元，即24.1万元。
                第2行事项：同季度18,000元是已验收但未付款的金额，未计入实际支付。
                第3行事项：2040年第三季度的付款数据尚未归档，最终实付金额暂不能确定。
                """);
        var hits = List.of(approval, closing);
        var report = originalReportGenerator(hits);
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));
        var questions = List.of("古塔港项目2040年第二季度原核定预算、调整额和调整后总预算是多少？",
                "当季实际支付多少元，折合多少万元？当季已验收但未付款金额是多少，是否计入实付？",
                "调整后总预算减去当季实际支付，差额是多少万元？写出算式。",
                "2040年第三季度实际付款金额能否确定？说明依据。");
        var results = questions.stream().map(question -> report.generateReportQuestion(DocumentTaskType.REPORT,
                new ReportSectionPlan("预算核对", "仅根据所选资料逐题回答。\n" + question), hits,
                Set.of("approval", "closing"), question, question, questions, ignored -> {})).toList();

        assertTrue(results.get(0).content().contains("32.0万元"));
        assertTrue(results.get(0).content().contains("调减额为2.0万元"));
        assertTrue(results.get(0).content().contains("30.0万元"));
        assertFalse(results.get(0).content().contains("70万元"));
        assertTrue(results.get(1).content().contains("241000元，折合24.1万元"));
        assertTrue(results.get(1).content().contains("已验收未付款为18000元，未计入实际支付"));
        assertFalse(results.get(1).content().contains("签约"));
        assertTrue(results.get(2).content().contains("30.0万元 − 24.1万元 = 5.9万元"));
        assertEquals(2, results.get(2).claims().getFirst().evidenceIds().size());
        assertTrue(results.get(3).content().contains("付款数据尚未归档"));
        assertTrue(results.stream().flatMap(result -> result.claims().stream())
                .allMatch(claim -> claim.supportStatus() == SupportStatus.SUPPORTED));
        verify(response, never()).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void doesNotCarryTheQuarterAcrossProjectChangesOrEquateAcceptanceWithSigning() {
        var switched = textSource("switched", "switched.txt", """
                2040年第二季度古塔港项目调整后总预算为30万元。
                东湾港项目同季度实际支付1万元。
                同季度已验收未付款金额为18000元，未计入实际支付。
                """);
        var closed = textSource("closed", "closed.txt", """
                2040年第二季度古塔港项目实际支付为241000元。
                同季度已验收未付款金额为18000元，未计入实际支付。

                2040年第三季度的付款数据尚未归档。
                """);
        var closing = originalReportGenerator(List.of(switched, closed));
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));
        var questions = List.of("东湾港项目2040年第二季度实际支付多少元？",
                "古塔港项目2040年第二季度已签约未支付金额是多少？",
                "古塔港项目2040年第三季度实际付款金额能否确定？");
        for (String question : questions) {
            var result = closing.generateReportQuestion(DocumentTaskType.REPORT,
                    new ReportSectionPlan("预算核对", question), List.of(switched, closed),
                    Set.of("switched", "closed"), question, question, ignored -> {});
            assertEquals(SupportStatus.INSUFFICIENT, result.claims().getFirst().supportStatus());
            assertTrue(result.evidences().isEmpty());
        }
        verify(response, times(3)).entity(LlmSectionGenerator.SectionDraft.class);
    }

    @Test void doesNotSelectAnotherProjectsPaymentWhenTheQuestionOnlySaysThisQuarter() {
        var hit = textSource("two-projects", "ledger.txt", """
                2040年第二季度古塔港项目调整后总预算为30万元。
                2040年第二季度东湾港项目实际支付18万元。
                """);
        var report = originalReportGenerator(List.of(hit));
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));
        String question = "当季实际支付多少元？";
        var ambiguous = report.generateReportQuestion(DocumentTaskType.REPORT, new ReportSectionPlan("预算核对", question),
                List.of(hit), Set.of(hit.documentId()), question, question, ignored -> {});
        assertEquals(SupportStatus.INSUFFICIENT, ambiguous.claims().getFirst().supportStatus());
        assertTrue(ambiguous.evidences().isEmpty());
    }

    @Test void reviewsQuotedProbeAgainstTheMatchingPdfSentenceWithoutTreatingItAsAFact() {
        String advice = "建议每月巡检 K17 设备。";
        String filler = "青松项目 2026 年度设备预算为 100 万元。";
        var hit = new RetrievedChunk("pdf-2", "manual", "A.pdf", advice + "\n" + filler, "保养", 2, 2, 1, 0.9);
        var report = originalReportGenerator(List.of(hit));
        String statement = "必须每月巡检 K17 设备。";
        String missing = "K17 次年节省 20 万元。";
        var reviewed = new ArrayList<com.wuyunbin.rag.service.generation.model.GeneratedSection>();
        for (String proposition : List.of(statement, missing)) {
            String question = "逐字核验「" + proposition + "」是否被原文支持？";
            reviewed.add(report.generateReportQuestion(DocumentTaskType.REPORT,
                    new ReportSectionPlan("核验", question), List.of(hit), Set.of("manual"), question, question,
                    prompted -> assertTrue(prompted.isEmpty())));
        }

        var strengthened = reviewed.getFirst();
        assertEquals(SupportStatus.INSUFFICIENT, strengthened.claims().getFirst().supportStatus());
        assertTrue(strengthened.claims().getFirst().reason().contains("义务强度"));
        assertTrue(strengthened.content().contains("待核验陈述"));
        assertEquals(List.of(advice), strengthened.evidences().stream().map(evidence -> evidence.quote()).toList());
        assertEquals(2, strengthened.evidences().getFirst().pageStart());

        var unsupported = reviewed.getLast();
        assertEquals(SupportStatus.INSUFFICIENT, unsupported.claims().getFirst().supportStatus());
        assertTrue(unsupported.content().contains("未定位到对应原句"));
        assertTrue(unsupported.evidences().isEmpty());
        verify(response, never()).entity(LlmSectionGenerator.SectionDraft.class);
    }

    private LlmSectionGenerator originalReportGenerator(List<RetrievedChunk> hits) {
        var originals = mock(OriginalPassages.class);
        for (var hit : hits) {
            when(originals.nativeOfficeOrText(hit.documentId())).thenReturn(hit.content());
            when(originals.nativePdfPage(hit.documentId(), hit.pageStart())).thenReturn(hit.content());
            when(originals.ocrAnchors(eq(hit.documentId()), any(), any())).thenReturn(Optional.of(List.of()));
            when(originals.find(eq(hit.documentId()), any(), any())).thenAnswer(call -> {
                var matcher = call.<java.util.regex.Pattern>getArgument(2).matcher(hit.content());
                return new OriginalPassages.Match(true, matcher.find() ? matcher.group() : null, hit.content());
            });
        }
        return originalReportGenerator(hits, originals);
    }

    private LlmSectionGenerator originalReportGenerator(List<RetrievedChunk> hits, OriginalPassages originals) {
        var chunks = mock(DocumentChunkJpaRepository.class);
        var judge = mock(ClaimSupportJudge.class);
        when(judge.judgeInScope(anyString(), anyList(), anyString()))
                .thenReturn(new ClaimSupportJudge.Judgment(SupportStatus.SUPPORTED, "引文直接支持。"));
        for (var hit : hits) {
            var stored = new DocumentChunkEntity();
            stored.setDocMd5(hit.documentId());
            stored.setContent(hit.content());
            stored.setFileName(hit.fileName());
            stored.setPageStart(hit.pageStart());
            stored.setPageEnd(hit.pageEnd());
            stored.setSectionPath(hit.section());
            when(chunks.findById(hit.chunkId())).thenReturn(Optional.of(stored));
        }
        return new LlmSectionGenerator(chatClient, new PromptTemplates(new DefaultResourceLoader()),
                new DocumentTaskProperties(), new ClaimVerifier(chunks, judge, originals));
    }

    private static RetrievedChunk textSource(String id, String name, String text) {
        return new RetrievedChunk(id, id, name, text, "", null, null, 0, 0.9);
    }

    @Test
    void legacyGenerationKeepsItsOutputSchemaAndConfiguredBudget() {
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(
                new LlmSectionGenerator.SectionDraft(List.of(), ""));

        generator.generate(DocumentTaskType.REPORT, PLAN, List.of(SOURCE), Set.of("doc-1"));

        var request = chatClient.prompt();
        var prompt = ArgumentCaptor.forClass(String.class);
        verify(request).user(prompt.capture());
        assertTrue(prompt.getValue().contains("[资料 1]\n该\n"));
        assertFalse(prompt.getValue().contains(SOURCE_TEXT));
        verify(response).entity(LlmSectionGenerator.SectionDraft.class);
        verify(response, never()).content();
    }
}
