package com.wuyunbin.rag.service.task;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.wuyunbin.rag.dto.*;
import com.wuyunbin.rag.persistence.chunk.DocumentChunkEntity;
import com.wuyunbin.rag.persistence.chunk.DocumentChunkJpaRepository;
import com.wuyunbin.rag.retrieval.RetrievalLogProperties;
import com.wuyunbin.rag.service.generation.ClaimSupportJudge;
import com.wuyunbin.rag.service.generation.ClaimVerifier;
import com.wuyunbin.rag.service.generation.LlmSectionGenerator;
import com.wuyunbin.rag.service.generation.OriginalPassages;
import com.wuyunbin.rag.service.generation.PromptTemplates;
import com.wuyunbin.rag.service.storage.DocumentStorage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.DefaultResourceLoader;
import tools.jackson.databind.json.JsonMapper;
import com.wuyunbin.rag.retrieval.ChunkRetriever;
import com.wuyunbin.rag.retrieval.DocumentRetriever;
import com.wuyunbin.rag.service.DocumentService;
import com.wuyunbin.rag.service.comparison.ComparisonGenerator;
import com.wuyunbin.rag.service.generation.DocumentSummaryGenerator;
import com.wuyunbin.rag.service.generation.GeneratedDocumentAssembler;
import com.wuyunbin.rag.service.generation.OutlineGenerator;
import com.wuyunbin.rag.service.generation.SectionGenerator;
import com.wuyunbin.rag.service.generation.model.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * DocumentTaskExecutor 单测：
 * <ul>
 *   <li>文档级与章节级检索都强制携带完整 documentIds（绝不引用未选文档的核心保证）；</li>
 *   <li>检索器即使误返回未选文档也会被防御性过滤，不带入大纲；</li>
 *   <li>章节严格按大纲顺序生成；Evidence 由真实入参切片构造、最终去重。</li>
 * </ul>
 */
class DocumentTaskExecutorTest {

    private static final Set<String> SELECTED = Set.of("docA", "docB");
    private DocumentRetriever documentRetriever;
    private ChunkRetriever chunkRetriever;
    private OutlineGenerator outlineGenerator;
    private SectionGenerator sectionGenerator;
    private DocumentSummaryGenerator summaryGenerator;
    private DocumentService documentService;
    private DocumentTaskExecutor executor;
    private TaskEvidenceRetrieval taskRetrieval;
    private TaskEvidenceLog evidenceLog;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        documentRetriever = mock(DocumentRetriever.class);
        chunkRetriever = mock(ChunkRetriever.class);
        outlineGenerator = mock(OutlineGenerator.class);
        sectionGenerator = mock(SectionGenerator.class);
        summaryGenerator = mock(DocumentSummaryGenerator.class);
        documentService = mock(DocumentService.class);
        // 组装器使用真实实现，连带验证章节保序 + Evidence 去重
        GeneratedDocumentAssembler assembler = new GeneratedDocumentAssembler();
        taskRetrieval = mock(TaskEvidenceRetrieval.class);
        evidenceLog = mock(TaskEvidenceLog.class);

        executor = new DocumentTaskExecutor(
                documentRetriever, chunkRetriever, outlineGenerator,
                sectionGenerator, summaryGenerator, assembler, documentService, mock(ComparisonGenerator.class),
                taskRetrieval, evidenceLog, new DocumentTaskProperties());
        ReflectionTestUtils.setField(executor, "defaultTopK", 8);
        ReflectionTestUtils.setField(executor, "defaultThreshold", 0.5);
    }

    private DocumentTask runningTask() {
        DocumentTask task = DocumentTask.create(
                DocumentTaskType.REPORT, List.of("docA", "docB"), "生成一份设备维护报告");
        task.markRunning();
        return task;
    }

    private RetrievedChunk chunk(String chunkId, String docId, String fileName,
                                 Integer pageStart, Integer pageEnd, double score) {
        return new RetrievedChunk(chunkId, docId, fileName, "正文-" + chunkId,
                "章节路径", pageStart, pageEnd, 0, score);
    }

    private RetrievedDocument doc(String id, String fileName) {
        return new RetrievedDocument(id, fileName, 0.8, 1, List.of());
    }

    @Test
    @SuppressWarnings("unchecked")
    void execute_allRetrievalsScopedToSelectedDocuments_andUnselectedDocFiltered() {
        DocumentTask task = runningTask();

        // 文档级检索：返回命中 docA，并故意混入未选 docX（应被防御性过滤）；docB 未命中需占位
        when(documentRetriever.search(anyString(), any()))
                .thenReturn(List.of(doc("docA", "a.md"), doc("docX", "x.md")));
        when(documentService.getDocument("docB"))
                .thenReturn(new DocumentMetadata("docB", "b.md", "TXT", "docB",
                        1L, 2, "v2", DocumentStatus.READY.name(), null));

        ReportSectionPlan s1 = new ReportSectionPlan("第一章 概述", "介绍设备总体情况");
        ReportSectionPlan s2 = new ReportSectionPlan("第二章 维护周期", "说明周期与频次");
        when(outlineGenerator.generate(anyString(), eq(DocumentTaskType.REPORT), anyList()))
                .thenReturn(new ReportPlan("设备维护报告", List.of(s1, s2)));

        // 章节检索：第 1 章 cA1+cB1；第 2 章 cA1(重复)+cB2
        AtomicInteger chunkCall = new AtomicInteger();
        when(chunkRetriever.search(anyString(), any())).thenAnswer(invocation -> {
            int idx = chunkCall.getAndIncrement();
            if (idx == 0) {
                return List.of(chunk("cA1", "docA", "a.md", null, null, 0.91),
                        chunk("cB1", "docB", "b.md", null, null, 0.88));
            }
            return List.of(chunk("cA1", "docA", "a.md", null, null, 0.90),
                    chunk("cB2", "docB", "b.md", 3, 4, 0.80));
        });

        // 章节正文与证据均来自实际传入的检索切片
        when(sectionGenerator.generate(eq(DocumentTaskType.REPORT), any(), anyList(), eq(SELECTED)))
                .thenAnswer(invocation -> {
                    ReportSectionPlan plan = invocation.getArgument(1);
                    List<RetrievedChunk> chunks = invocation.getArgument(2);
                    List<Evidence> evidences = chunks.stream().map(Evidence::from).toList();
                    return new GeneratedSection(plan.title(), "正文-" + plan.title(), evidences);
                });
        when(summaryGenerator.generateSummary(anyString(), anyString(), anyList()))
                .thenReturn(new VerifiedSummary("这是整体摘要。", List.of(), List.of()));

        GeneratedDocument result = executor.execute(task);

        // 1. 文档级检索参数：topK / 阈值复用既有配置，documentIds 恰好是选中的两个
        ArgumentCaptor<RetrievalOptions> docOptionsCaptor = ArgumentCaptor.forClass(RetrievalOptions.class);
        verify(documentRetriever).search(eq("生成一份设备维护报告"), docOptionsCaptor.capture());
        RetrievalOptions docOptions = docOptionsCaptor.getValue();
        assertEquals(8, docOptions.topK());
        assertEquals(0.5, docOptions.threshold(), 1e-9);
        assertTrue(docOptions.hasDocumentFilter());
        assertEquals(SELECTED, docOptions.documentIds());

        // 2. 章节级检索执行 2 次，每次都携带完整 documentIds，且查询包含章节标题
        ArgumentCaptor<RetrievalOptions> chunkOptionsCaptor = ArgumentCaptor.forClass(RetrievalOptions.class);
        verify(chunkRetriever, times(2)).search(anyString(), chunkOptionsCaptor.capture());
        for (RetrievalOptions options : chunkOptionsCaptor.getAllValues()) {
            assertEquals(SELECTED, options.documentIds());
            assertTrue(options.hasDocumentFilter());
        }
        verify(chunkRetriever).search(contains("第一章 概述"), any());
        verify(chunkRetriever).search(contains("第二章 维护周期"), any());

        // 3. 大纲只看到 docA / docB，未选 docX 被过滤；未命中的 docB 走元数据占位
        ArgumentCaptor<List<RetrievedDocument>> outlineDocsCaptor =
                ArgumentCaptor.forClass(List.class);
        verify(outlineGenerator).generate(anyString(), eq(DocumentTaskType.REPORT),
                outlineDocsCaptor.capture());
        List<String> outlineDocIds = outlineDocsCaptor.getValue().stream()
                .map(RetrievedDocument::documentId).toList();
        assertEquals(2, outlineDocIds.size());
        assertTrue(outlineDocIds.contains("docA"));
        assertTrue(outlineDocIds.contains("docB"));
        assertTrue(!outlineDocIds.contains("docX"));
        verify(documentService).getDocument("docB");
        verify(documentService, never()).getDocument("docX");

        // 4. 章节顺序与大纲一致
        assertEquals(List.of("第一章 概述", "第二章 维护周期"),
                result.sections().stream().map(GeneratedSection::title).toList());

        // 5. 最终参考资料按文档去重：docA/docB 各保留首次出现的 cA1 / cB1，全部属于选中文档
        assertEquals(2, result.references().size());
        assertEquals(List.of("cA1", "cB1"),
                result.references().stream().map(Evidence::chunkId).toList());
        for (Evidence evidence : result.references()) {
            assertTrue(SELECTED.contains(evidence.documentId()));
        }
        // 章节级证据仍保留切片粒度：cB2 携带 3-4 页（页码不伪造），存在于第二章证据中
        Evidence cB2 = result.sections().stream()
                .flatMap(s -> s.evidences().stream())
                .filter(e -> e.chunkId().equals("cB2")).findFirst().orElseThrow();
        assertEquals(3, cB2.pageStart());
        assertEquals(4, cB2.pageEnd());
        Evidence cA1 = result.references().stream()
                .filter(e -> e.chunkId().equals("cA1")).findFirst().orElseThrow();
        assertEquals(null, cA1.pageStart());

        assertEquals("这是整体摘要。", result.summary());
        assertEquals("设备维护报告", result.title());
    }

    @Test
    void execute_sectionGenerationFails_propagatesException() {
        DocumentTask task = runningTask();
        when(documentRetriever.search(anyString(), any())).thenReturn(List.of(doc("docA", "a.md")));
        when(outlineGenerator.generate(anyString(), eq(DocumentTaskType.REPORT), anyList()))
                .thenReturn(new ReportPlan("标题",
                        List.of(new ReportSectionPlan("第一章", "目的"))));
        when(chunkRetriever.search(anyString(), any())).thenReturn(List.of());
        when(sectionGenerator.generate(any(), any(), anyList(), eq(SELECTED)))
                .thenThrow(new RuntimeException("LLM 服务不可用"));

        // 章节失败必须向上抛出（由 Service 转为整个任务 FAILED，不静默跳过）
        RuntimeException ex = assertThrows(RuntimeException.class, () -> executor.execute(task));
        assertTrue(ex.getMessage().contains("LLM 服务不可用"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void defaultReportTracksEachRequestedQuestionThroughTheActualPromptAndFinalEvidence(boolean template) {
        String budget = "甲项目年度设备预算为100万元。";
        String spend = "甲项目实际支出为80万元。";
        String wrong = "甲项目实际支出为100万元。";
        String instruction = "1. 预算是多少？\n2. 实际支出是多少？\n3. 谁签收？";
        var task = DocumentTask.create(DocumentTaskType.REPORT, List.of("docA"), instruction);
        var properties = new DocumentTaskProperties();
        properties.setMaxContextChars(3 * budget.length());
        var settings = properties.snapshotRetrieval();
        assertEquals("baseline", settings.strategy());
        var config = new ReportConfiguration(template ? "ANALYSIS" : null, null, "报告",
                List.of(new ReportConfiguration.Section("findings", "事实", true, "保留单位。")),
                instruction, null, List.of(), null, null).withRetrieval(settings);
        task.setConfiguration(config);
        when(documentRetriever.search(anyString(), any())).thenReturn(List.of(doc("docA", "a.txt")));
        when(outlineGenerator.generate(anyString(), any(), anyList()))
                .thenReturn(new ReportPlan("报告", List.of(new ReportSectionPlan("事实", "保留单位。"))));

        var repository = mock(DocumentChunkJpaRepository.class);
        var budgetHit = reportHit(repository, "budget", budget);
        var spendHit = reportHit(repository, "actual", spend);
        var tail = reportHit(repository, "tail", "内部未选资料".repeat(20));
        when(chunkRetriever.search(anyString(), any())).thenAnswer(call -> {
            String query = call.getArgument(0);
            RetrievalOptions options = call.getArgument(1);
            assertEquals(settings.baselineMode(), options.mode());
            assertEquals(Set.of("docA"), options.documentIds());
            if (query.contains("预算")) return List.of(budgetHit, tail);
            return query.contains("支出") ? List.of(spendHit) : List.of();
        });
        var judge = mock(ClaimSupportJudge.class);
        var approved = new ClaimSupportJudge.Judgment(SupportStatus.SUPPORTED, "模拟过于宽松的语义判断");
        when(judge.judge(anyString(), anyList())).thenReturn(approved);
        when(judge.judgeInScope(anyString(), anyList(), anyString())).thenReturn(approved);
        var chat = mock(ChatClient.class);
        var request = mock(ChatClient.ChatClientRequestSpec.class);
        var response = mock(ChatClient.CallResponseSpec.class);
        var prompts = new java.util.ArrayList<String>();
        when(chat.prompt()).thenReturn(request);
        when(request.user(anyString())).thenAnswer(call -> { prompts.add(call.getArgument(0)); return request; });
        when(request.call()).thenReturn(response);
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenAnswer(call -> {
            String quote = prompts.getLast().contains(spend) ? spend : budget;
            var citation = List.of(new ClaimVerifier.Citation(1, quote));
            var fact = new LlmSectionGenerator.DraftClaim(quote, citation);
            return new LlmSectionGenerator.SectionDraft(quote.equals(spend)
                    ? List.of(fact, new LlmSectionGenerator.DraftClaim(wrong, citation)) : List.of(fact), null);
        });
        var sections = new LlmSectionGenerator(chat, new PromptTemplates(new DefaultResourceLoader()),
                properties, new ClaimVerifier(repository, judge));
        when(summaryGenerator.generateSummary(anyString(), anyString(), anyList()))
                .thenReturn(new VerifiedSummary("", List.of(), List.of()));
        var logs = new RetrievalLogProperties();
        logs.setLogEnabled(true);
        var mapper = JsonMapper.builder().build();
        var runner = new DocumentTaskExecutor(documentRetriever, chunkRetriever, outlineGenerator, sections,
                summaryGenerator, new GeneratedDocumentAssembler(), documentService, mock(ComparisonGenerator.class),
                taskRetrieval, new TaskEvidenceLog(mapper, logs), properties);
        var logger = (Logger) LoggerFactory.getLogger("rag.retrieval");
        var audit = new ListAppender<ILoggingEvent>();
        audit.start();
        logger.addAppender(audit);
        GeneratedDocument report;
        try {
            report = runner.execute(task);
        } finally {
            logger.detachAppender(audit);
            audit.stop();
        }

        assertEquals(2, prompts.size());
        assertTrue(prompts.getFirst().contains(budget));
        assertTrue(prompts.getLast().contains(spend));
        assertTrue(prompts.stream().noneMatch(prompt -> prompt.contains("内部未选资料")));
        var section = report.sections().getFirst();
        assertEquals(List.of(budget, spend), section.claims().stream()
                .filter(claim -> claim.supportStatus() == SupportStatus.SUPPORTED).map(Claim::text).toList());
        assertFalse(section.content().contains(wrong));
        assertTrue(section.content().contains("谁签收"));
        var records = audit.list.stream().map(event -> mapper.readTree(event.getFormattedMessage()))
                .filter(event -> event.has("question")).toList();
        for (int question = 1; question <= 3; question++) {
            int number = question;
            var stages = records.stream().filter(event -> event.get("question").intValue() == number).toList();
            assertEquals(List.of("retrieval", "prompt", "evidence"),
                    stages.stream().map(event -> event.get("phase").asString()).toList());
            if (question == 1) {
                assertEquals(2, stages.getFirst().get("selected").size());
                assertEquals(1, stages.get(1).get("selected").size());
            }
            var finalEvidence = stages.getLast().get("selected");
            assertEquals(question == 3 ? 0 : 1, finalEvidence.size());
            if (question != 3) assertEquals(section.claims().stream().filter(claim -> claim.supportStatus() == SupportStatus.SUPPORTED)
                    .toList().get(question - 1).evidenceIds().getFirst(), finalEvidence.get(0).get("evidenceId").asString());
        }
        assertTrue(audit.list.stream().noneMatch(event -> event.getFormattedMessage().contains("甲项目")
                || event.getFormattedMessage().contains("谁签收") || event.getFormattedMessage().contains("内部未选资料")));
    }

    private RetrievedChunk reportHit(DocumentChunkJpaRepository repository, String id, String text) {
        var row = new DocumentChunkEntity();
        row.setChunkId(id);
        row.setDocMd5("docA");
        row.setContent(text);
        row.setFileName("a.txt");
        when(repository.findById(id)).thenReturn(java.util.Optional.of(row));
        return new RetrievedChunk(id, "docA", "a.txt", text, null, null, null, 0, .9);
    }

    @Test
    void resolvesTheProjectFromTheCompleteInlineNumberedRainGaugeRequest() throws Exception {
        String requirements = "按编号回答云岬雨量站校准项目的问题，每项给出原文引文。"
                + "1. 2031年第四季度原预算、调整额与调整后总预算各是多少？"
                + "2. 当季实际支付多少元，折合多少万元？另列签约未支付金额，说明它是否计入实际支付。"
                + "3. 按调整后总预算减实际支付，当季还差多少万元？列出算式。"
                + "4. 2032年第一季度实际支付多少？材料不能确定时说明原因。";
        var report = executeFinancialReport(requirements, requirements, Map.of("approval.txt", """
                云岬雨量站校准项目｜预算变更批复
                第一条 本批复覆盖2031年第四季度。原核定季度总预算为42.8万元。
                第二条 经批准，本季度总预算调增3.6万元，调整后总预算为46.4万元，自2031年11月起执行。
                第三条 当年第三季度总预算为39.0万元，作为历史参照。
                """, "closing.txt", """
                云岬雨量站校准项目｜财务结账摘录
                第一条 2031年第四季度实际支付人民币413000元，金额包括该季度全部已支付项目支出。
                第二条 本季度另有已签约未支付款19000元；该款尚未计入实际支付。
                第三条 2032年第一季度的付款数据尚未归档。
                """));
        assertOrderedFinancialFacts(report, List.of("原预算为42.8万元", "预算调增额为3.6万元", "调整后总预算为46.4万元",
                "413000元，折合41.3万元", "19000元，未计入实际支付", "46.4万元 − 41.3万元 = 5.1万元", "付款数据尚未归档"));
    }

    @Test
    void resolvesSiblingQuestionsOfTheCompleteHarborRequestAgainstTheOriginalProject() throws Exception {
        String requirements = """
                1. 北栖港项目2034年第二季度原核定预算、增加额和调整后总预算各是多少？
                2. 当季实际支付多少元，折合多少万元？当季已验收但未付款金额是多少，是否计入实付？
                3. 调整后总预算减去当季实际支付，差额是多少万元？写出算式。
                4. 值班员的故障登记时限是多久，要求强度是什么？
                5. 2034年第三季度实际付款金额能否确定？说明依据。
                """.strip();
        var report = executeFinancialReport("仅根据所选资料，按编号逐题回答并指出原文依据。", requirements,
                Map.of("program-approval.txt", """
                        北栖港临时浮标巡检，立项与变更台账（合成）。
                        第1行事项：2034年第二季度北栖港项目原核定预算为27.6万元，随后增加2.4万元，调整后总预算为30.0万元。
                        第2行事项：北栖港采用夜间通告制，值班员可以在收到港灯故障通知后15分钟内登记；台账把这一时限列为建议。
                        第3行事项：相邻的南桥港项目原预算为62万元，使用另一套台账。
                        """, "program-closeout.txt", """
                        北栖港临时浮标巡检，结算和归档台账（合成）。
                        第1行事项：2034年第二季度北栖港项目实际支付241,000元，即24.1万元。
                        第2行事项：同季度18,000元是已验收但未付款的金额，未计入实际支付。
                        第3行事项：2034年第三季度的付款数据尚未归档，最终实付金额暂不能确定。
                        """));
        assertOrderedFinancialFacts(report, List.of("原预算为27.6万元", "预算调增额为2.4万元", "调整后总预算为30.0万元",
                "241000元，折合24.1万元", "已验收未付款为18000元，未计入实际支付", "30.0万元 − 24.1万元 = 5.9万元",
                "15分钟内登记；台账把这一时限列为建议", "付款数据尚未归档"));
    }

    @Test
    void neverTreatsTheSuffixOfAnExplicitProjectAsTheRequestedProject() throws Exception {
        var texts = Map.of("short.txt", "2031年第四季度云岬项目原核定预算为42.8万元。",
                "long.txt", "2031年第四季度东云岬项目原核定预算为23万元。");
        String question = "按编号回答东云岬项目的问题。1. 2031年第四季度原预算是多少？";
        var report = executeFinancialReport(question, question, texts);
        assertOrderedFinancialFacts(report, List.of("东云岬项目2031年第四季度原预算为23万元"));

        question = "按编号回答西云岬项目的问题。1. 2031年第四季度原预算是多少？";
        var unresolved = executeFinancialReport(question, question, Map.of("short.txt", texts.get("short.txt")));
        assertEquals(SupportStatus.INSUFFICIENT, unresolved.claims().getFirst().supportStatus());
        assertTrue(unresolved.evidences().isEmpty());
    }

    private GeneratedSection executeFinancialReport(String instruction, String requirements, Map<String, String> texts) throws Exception {
        var properties = new DocumentTaskProperties();
        var repository = mock(DocumentChunkJpaRepository.class);
        var storage = mock(DocumentStorage.class);
        var hits = new java.util.ArrayList<RetrievedChunk>();
        for (var text : texts.entrySet()) {
            byte[] bytes = text.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String document = org.springframework.util.DigestUtils.md5DigestAsHex(bytes);
            when(storage.load(document)).thenReturn(Optional.of(new DocumentStorage.StoredDocument(document, text.getKey(), bytes)));
            String indexed = text.getValue().strip().replace("\n", "");
            var stored = new DocumentChunkEntity();
            stored.setDocMd5(document);
            stored.setFileName(text.getKey());
            stored.setContent(indexed);
            when(repository.findById(text.getKey())).thenReturn(Optional.of(stored));
            hits.add(new RetrievedChunk(text.getKey(), document, text.getKey(), indexed, "", null, null, 0, .9));
        }
        var task = DocumentTask.create(DocumentTaskType.REPORT, hits.stream().map(RetrievedChunk::documentId).toList(), instruction);
        var config = new ReportConfiguration("ANALYSIS", "1", "分析报告",
                List.of(new ReportConfiguration.Section("findings", "分析结论", true,
                        "提炼选定资料支持的主要结论，逐条列出依据。\n分章要求：" + requirements)),
                instruction, null, List.of(), null, null).withRetrieval(properties.snapshotRetrieval());
        task.setConfiguration(config);
        when(chunkRetriever.search(anyString(), any())).thenReturn(hits);
        when(summaryGenerator.generateSummary(anyString(), anyString(), anyList()))
                .thenReturn(new VerifiedSummary("", List.of(), List.of()));
        var chat = mock(ChatClient.class);
        var request = mock(ChatClient.ChatClientRequestSpec.class);
        var response = mock(ChatClient.CallResponseSpec.class);
        when(chat.prompt()).thenReturn(request);
        when(request.user(anyString())).thenReturn(request);
        when(request.call()).thenReturn(response);
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));
        var sections = new LlmSectionGenerator(chat, new PromptTemplates(new DefaultResourceLoader()), properties,
                new ClaimVerifier(repository, mock(ClaimSupportJudge.class), new OriginalPassages(storage, null, null, null)));
        var runner = new DocumentTaskExecutor(documentRetriever, chunkRetriever, outlineGenerator, sections,
                summaryGenerator, new GeneratedDocumentAssembler(), documentService, mock(ComparisonGenerator.class),
                taskRetrieval, evidenceLog, properties);
        return runner.execute(task).sections().getFirst();
    }

    private static void assertOrderedFinancialFacts(GeneratedSection report, List<String> facts) {
        assertEquals(facts.size(), report.claims().size(), report.content());
        for (int index = 0; index < facts.size(); index++) {
            var claim = report.claims().get(index);
            assertEquals(SupportStatus.SUPPORTED, claim.supportStatus(), claim.text());
            assertTrue(claim.text().contains(facts.get(index)), claim.text());
            assertFalse(claim.evidenceIds().isEmpty(), claim.text());
        }
        assertTrue(report.evidences().stream().allMatch(evidence -> evidence.sourceStatus() == SourceStatus.MATCHED));
    }

    @Test
    void fullStrategyKeepsTheSuccessfulBatchWhenAnotherBatchTimesOut() {
        DocumentTask task = runningTask();
        var settings = new ReportRetrievalSettings("full", 8, 0.35, 40, 40);
        var plan = new ReportConfiguration("ANALYSIS", "1", "报告",
                List.of(new ReportConfiguration.Section("findings", "事实", true, "保留条件。")),
                "1. 数量\n2. 条件\n3. 金额\n4. 时间\n5. 范围",
                null, List.of(), null, null).withRetrieval(settings);
        task.setConfiguration(plan);
        when(taskRetrieval.hybrid(anyString(), eq(SELECTED), eq(settings)))
                .thenAnswer(call -> List.of(new RetrievedChunk(call.getArgument(0), "docA", "a.txt",
                        "示例", "", null, null, 0, 0.8)));
        var known = new Claim("C-1-1-1", "已处理", List.of(), SupportStatus.INSUFFICIENT, "测试", true);
        when(sectionGenerator.generateBatch(any(), any(), anyList(), eq(SELECTED), eq("C-1-1-"), eq(true)))
                .thenReturn(new GeneratedSection("事实", "已处理", List.of(), List.of(known)));
        when(sectionGenerator.generateBatch(any(), any(), anyList(), eq(SELECTED), eq("C-1-2-"), eq(true)))
                .thenThrow(new SectionGenerator.BatchFailure(SectionGenerator.BatchFailureKind.TIMEOUT, null));
        when(summaryGenerator.generateSummary(anyString(), anyString(), anyList()))
                .thenReturn(new VerifiedSummary("摘要", List.of(), List.of()));

        var section = executor.execute(task).sections().getFirst();
        assertEquals(List.of("C-1-1-1", "C-1-2-1"), section.claims().stream().map(Claim::claimId).toList());
        assertTrue(section.content().contains("已处理"));
        assertTrue(section.content().contains("范围（本批次生成失败）"));
        verify(taskRetrieval, times(5)).hybrid(anyString(), eq(SELECTED), eq(settings));
        verifyNoMoreInteractions(taskRetrieval);
        verifyNoInteractions(chunkRetriever);
    }

    @Test
    void anchoredStrategyGeneratesAndLogsTheActualSupplementedBatch() {
        DocumentTask task = runningTask();
        var settings = new ReportRetrievalSettings("full-v2", 8, 0.35, 120, 40);
        String question = "维护周期是多少？";
        task.setConfiguration(new ReportConfiguration("ANALYSIS", "1", "报告",
                List.of(new ReportConfiguration.Section("findings", "事实", true, "保留条件。")),
                "1. " + question, null, List.of(), null, null).withRetrieval(settings));
        var original = chunk("original", "docA", "a.pdf", 1, 1, 0.9);
        var added = chunk("added", "docA", "a.pdf", 2, 2, 0.0);
        var selected = List.of(original, added);
        var questions = List.of(new SectionGenerator.QuestionEvidence(1, question, List.of("original", "added")));
        var section = new GeneratedSection("事实", "已处理", List.of());
        when(taskRetrieval.hybrid(question, SELECTED, settings)).thenReturn(List.of(original));
        when(taskRetrieval.supplement(List.of(question), List.of(original), SELECTED, 120))
                .thenReturn(new TaskEvidenceRetrieval.Supplement(selected, 3, List.of(List.of("added"))));
        when(sectionGenerator.generateAnchoredBatch(any(), any(), eq(selected), eq(SELECTED), eq("C-1-1-"), eq(120),
                eq(questions), any()))
                .thenReturn(section);
        when(summaryGenerator.generateSummary(anyString(), anyString(), anyList()))
                .thenReturn(new VerifiedSummary("摘要", List.of(), List.of()));

        assertEquals("已处理", executor.execute(task).sections().getFirst().content());
        verify(sectionGenerator).generateAnchoredBatch(eq(DocumentTaskType.REPORT), any(), eq(selected),
                eq(SELECTED), eq("C-1-1-"), eq(120), eq(questions), any());
        verify(sectionGenerator, never()).generateBatch(any(), any(), any(), any(), any(), anyBoolean());
        verify(evidenceLog).event(eq(task.getTaskId()), eq(1), eq(1), eq("context"), eq("selected"),
                eq(4), eq(selected), anyLong());
    }

    @Test
    void anchoredStrategyPassesRankedRetrievalMembershipForEachQuestion() {
        DocumentTask task = runningTask();
        var settings = new ReportRetrievalSettings("full-v2", 8, 0.35, 120, 40);
        String firstQuestion = "维护周期是多少？";
        String secondQuestion = "谁负责巡检？";
        task.setConfiguration(new ReportConfiguration("ANALYSIS", "1", "报告",
                List.of(new ReportConfiguration.Section("findings", "事实", true, "保留条件。")),
                "1. " + firstQuestion + "\n2. " + secondQuestion, null, List.of(), null, null).withRetrieval(settings));
        var lead = chunk("lead", "docA", "a.pdf", 1, 1, 0.9);
        var inspector = chunk("inspector", "docA", "a.pdf", 2, 2, 0.9);
        var optional = chunk("optional", "docA", "a.pdf", 3, 3, 0.6);
        var selected = List.of(lead, inspector, optional);
        var questions = List.of(new SectionGenerator.QuestionEvidence(1, firstQuestion, List.of("lead", "optional")),
                new SectionGenerator.QuestionEvidence(2, secondQuestion, List.of("inspector", "lead")));
        var section = new GeneratedSection("事实", "已处理", List.of());
        when(taskRetrieval.hybrid(firstQuestion, SELECTED, settings)).thenReturn(List.of(lead, optional));
        when(taskRetrieval.hybrid(secondQuestion, SELECTED, settings)).thenReturn(List.of(inspector, lead));
        when(taskRetrieval.supplement(List.of(firstQuestion, secondQuestion), selected, SELECTED, 120))
                .thenReturn(new TaskEvidenceRetrieval.Supplement(selected, 0, List.of(List.of(), List.of())));
        when(sectionGenerator.generateAnchoredBatch(any(), any(), eq(selected), eq(SELECTED), eq("C-1-1-"), eq(120),
                eq(questions), any())).thenReturn(section);
        when(summaryGenerator.generateSummary(anyString(), anyString(), anyList()))
                .thenReturn(new VerifiedSummary("摘要", List.of(), List.of()));

        executor.execute(task);

        verify(sectionGenerator).generateAnchoredBatch(eq(DocumentTaskType.REPORT), any(), eq(selected), eq(SELECTED),
                eq("C-1-1-"), eq(120), eq(questions), any());
    }
}
