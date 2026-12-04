package com.wuyunbin.rag.service.task;

import com.wuyunbin.rag.dto.DocumentTask;
import com.wuyunbin.rag.dto.DocumentTaskType;
import com.wuyunbin.rag.dto.ReportConfiguration;
import com.wuyunbin.rag.dto.RetrievedChunk;
import com.wuyunbin.rag.persistence.chunk.DocumentChunkEntity;
import com.wuyunbin.rag.persistence.chunk.DocumentChunkJpaRepository;
import com.wuyunbin.rag.retrieval.ChunkRetriever;
import com.wuyunbin.rag.retrieval.DocumentRetriever;
import com.wuyunbin.rag.service.DocumentService;
import com.wuyunbin.rag.service.ExcelDocumentParser;
import com.wuyunbin.rag.service.comparison.ComparisonGenerator;
import com.wuyunbin.rag.service.generation.ClaimSupportJudge;
import com.wuyunbin.rag.service.generation.ClaimVerifier;
import com.wuyunbin.rag.service.generation.DocumentSummaryGenerator;
import com.wuyunbin.rag.service.generation.GeneratedDocumentAssembler;
import com.wuyunbin.rag.service.generation.LlmSectionGenerator;
import com.wuyunbin.rag.service.generation.OriginalPassages;
import com.wuyunbin.rag.service.generation.OutlineGenerator;
import com.wuyunbin.rag.service.generation.PromptTemplates;
import com.wuyunbin.rag.service.generation.model.SourceStatus;
import com.wuyunbin.rag.service.generation.model.SupportStatus;
import com.wuyunbin.rag.service.generation.model.VerifiedSummary;
import com.wuyunbin.rag.service.storage.DocumentStorage;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.ss.util.CellReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.util.DigestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorksheetReportReplayTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @ParameterizedTest
    @ValueSource(strings = {"archive-handoff", "storage-count"})
    void replaysTheUnchangedFrozenWorkspaceRequestAgainstTheOriginalWorkbook(String fixture) throws Exception {
        String workbookName = fixture + ".xlsx";
        byte[] workbook = resource(fixture, workbookName);
        byte[] expected = resource(fixture, "gold.json");
        var freeze = json.readTree(resource(fixture, "freeze.json"));
        assertHash(freeze.get(workbookName).asString(), workbook);
        assertHash(freeze.get("gold.json").asString(), expected);

        var request = json.readTree(resource(fixture, "request.json"));
        var gold = json.readTree(expected);
        var indexes = json.readTree(resource(fixture, "indexes.json")).get(workbookName);
        String documentId = DigestUtils.md5DigestAsHex(workbook);
        assertEquals(documentId, indexes.get("id").asString());
        assertEquals(documentId, request.get("documentIds").get(0).asString());
        assertEquals(gold.get("instruction").asString(), request.get("instruction").asString());
        assertEquals(gold.get("section").asString(), request.get("sections").get(0).get("instruction").asString());

        var repository = mock(DocumentChunkJpaRepository.class);
        var hits = frozenChunks(indexes.get("chunks"), repository);
        var retrieval = mock(ChunkRetriever.class);
        when(retrieval.search(anyString(), any())).thenReturn(hits);
        var storage = mock(DocumentStorage.class);
        when(storage.load(documentId)).thenReturn(Optional.of(new DocumentStorage.StoredDocument(documentId, workbookName, workbook)));
        var originals = new OriginalPassages(storage, null, null, new ExcelDocumentParser(null));
        var properties = new DocumentTaskProperties();
        var chat = mock(ChatClient.class);
        var prompt = mock(ChatClient.ChatClientRequestSpec.class);
        var response = mock(ChatClient.CallResponseSpec.class);
        when(chat.prompt()).thenReturn(prompt);
        when(prompt.user(anyString())).thenReturn(prompt);
        when(prompt.call()).thenReturn(response);
        when(response.entity(LlmSectionGenerator.SectionDraft.class)).thenReturn(new LlmSectionGenerator.SectionDraft(List.of(), ""));
        var generator = new LlmSectionGenerator(chat, new PromptTemplates(new DefaultResourceLoader()), properties,
                new ClaimVerifier(repository, mock(ClaimSupportJudge.class), originals));
        var summary = mock(DocumentSummaryGenerator.class);
        when(summary.generateSummary(anyString(), anyString(), anyList())).thenReturn(new VerifiedSummary("", List.of(), List.of()));
        var executor = new DocumentTaskExecutor(mock(DocumentRetriever.class), retrieval, mock(OutlineGenerator.class), generator,
                summary, new GeneratedDocumentAssembler(), mock(DocumentService.class), mock(ComparisonGenerator.class),
                mock(TaskEvidenceRetrieval.class), mock(TaskEvidenceLog.class), properties);

        DocumentTask task = frozenTask(request, documentId, properties);
        var section = executor.execute(task).sections().getFirst();
        var facts = gold.get("facts");
        assertEquals(facts.size(), section.claims().size(), section.content());
        try (var file = WorkbookFactory.create(new ByteArrayInputStream(workbook))) {
            for (int index = 0; index < facts.size(); index++) {
                var fact = facts.get(index);
                var claim = section.claims().get(index);
                var expectedSource = fact.get("source");
                var cell = new CellReference(fact.get("cell").asString());
                String sheet = expectedSource.get("sheet").asString();
                int expectedValue = fact.get("answer").asInt();
                assertEquals(expectedValue, file.getSheet(sheet).getRow(cell.getRow()).getCell(cell.getCol()).getNumericCellValue());
                assertEquals(SupportStatus.SUPPORTED, claim.supportStatus(), claim.text());
                assertTrue(claim.text().contains(fact.get("column").asString()), claim.text());
                assertTrue(Pattern.compile("(?<![0-9])" + expectedValue + "(?![0-9])").matcher(claim.text()).find(), claim.text());
                var evidence = section.evidences().stream().filter(item -> claim.evidenceIds().contains(item.evidenceId())).toList();
                assertEquals(1, evidence.size(), claim.text());
                assertEquals(SourceStatus.MATCHED, evidence.getFirst().sourceStatus());
                assertEquals(sheet + "!" + expectedSource.get("row").asString(), evidence.getFirst().nativeLocation());
                assertEquals(documentId, evidence.getFirst().documentId());
            }
        }
        verifyNoInteractions(chat);
    }

    private static List<RetrievedChunk> frozenChunks(JsonNode chunks, DocumentChunkJpaRepository repository) {
        var hits = new ArrayList<RetrievedChunk>();
        for (JsonNode chunk : chunks) {
            String id = chunk.get("chunkId").asString();
            var stored = new DocumentChunkEntity();
            stored.setChunkId(id);
            stored.setDocMd5(chunk.get("documentId").asString());
            stored.setFileName(chunk.get("fileName").asString());
            stored.setContent(chunk.get("content").asString());
            stored.setSectionPath(chunk.get("section").asString());
            when(repository.findById(id)).thenReturn(Optional.of(stored));
            hits.add(new RetrievedChunk(id, stored.getDocMd5(), stored.getFileName(), stored.getContent(),
                    stored.getSectionPath(), null, null, chunk.get("chunkIndex").asInt(), .9));
        }
        return hits;
    }

    private static DocumentTask frozenTask(JsonNode request, String documentId, DocumentTaskProperties properties) {
        String instruction = request.get("instruction").asString();
        var task = DocumentTask.create(DocumentTaskType.REPORT, List.of(documentId), instruction);
        var section = request.get("sections").get(0);
        var options = new ReportConfiguration(request.get("templateId").asString(), request.get("templateVersion").asString(),
                "分析报告", List.of(new ReportConfiguration.Section(section.get("sectionId").asString(), "分析结论", true,
                "提炼选定资料支持的主要结论，逐条列出依据。\n分章要求：" + section.get("instruction").asString())),
                instruction, null, List.of(), null, null).withRetrieval(properties.snapshotRetrieval());
        task.setConfiguration(options);
        return task;
    }

    private byte[] resource(String fixture, String filename) throws IOException {
        try (var stream = getClass().getResourceAsStream("/worksheet-replay/" + fixture + "/" + filename)) {
            assertNotNull(stream, filename);
            return stream.readAllBytes();
        }
    }

    private static void assertHash(String expected, byte[] bytes) throws Exception {
        assertEquals(expected, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    }
}
