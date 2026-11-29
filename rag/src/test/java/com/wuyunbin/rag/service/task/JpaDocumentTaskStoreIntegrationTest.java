package com.wuyunbin.rag.service.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuyunbin.rag.controller.DocumentTaskController;
import com.wuyunbin.rag.dto.ReportConfiguration;
import com.wuyunbin.rag.dto.ReportExportOptions;
import com.wuyunbin.rag.dto.DocumentTask;
import com.wuyunbin.rag.dto.DocumentTaskType;
import com.wuyunbin.rag.dto.DocumentTaskStatus;
import com.wuyunbin.rag.dto.DocumentTaskResponse;
import com.wuyunbin.rag.persistence.task.DocumentArtifactEntity;
import com.wuyunbin.rag.persistence.task.DocumentArtifactJpaRepository;
import com.wuyunbin.rag.persistence.task.DocumentTaskJpaRepository;
import com.wuyunbin.rag.service.export.DocumentExporter;
import com.wuyunbin.rag.service.generation.model.Evidence;
import com.wuyunbin.rag.service.generation.model.GeneratedDocument;
import com.wuyunbin.rag.service.generation.model.GeneratedSection;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@Testcontainers
class JpaDocumentTaskStoreIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("roch")
            .withUsername("roch")
            .withPassword("roch");
    @Autowired
    private JpaDocumentTaskStore store;
    @Autowired
    private DocumentTaskJpaRepository repository;
    @Autowired
    private DocumentArtifactJpaRepository artifactRepository;
    @Autowired
    private TaskArtifactService artifacts;
    @Autowired
    private DocumentExporter exporter;
    @Autowired
    private GeneratedDocumentStorage results;
    @Autowired
    private DocumentTaskController controller;
    @Autowired
    private ObjectMapper objectMapper;
    @TempDir
    static Path reportOutput;
    private String taskId;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("rag.document-task.output-dir", () -> reportOutput.toString());
    }

    @Test
    void recoversBothUnfinishedStatesAndKeepsTerminalHistory() {
        for (var status : DocumentTaskStatus.values()) {
            var task = DocumentTask.create(DocumentTaskType.REPORT, List.of("doc"), "recovery test");
            task.setStatus(status);
            task.updateProgress(37, status.name());
            store.save(task);
            store.failInterruptedTasks();
            var response = DocumentTaskResponse.from(store.find(task.getTaskId()).orElseThrow());
            boolean interrupted = status == DocumentTaskStatus.PENDING || status == DocumentTaskStatus.RUNNING;
            assertEquals(interrupted ? DocumentTaskStatus.FAILED : status, response.status());
            assertEquals(37, response.progress());
            assertEquals(response.status().name(), response.currentStep());
            assertEquals(interrupted ? "TASK_INTERRUPTED" : null, response.errorCode());
        }
    }

    @Test
    void onlyOneWorkerCanClaimPendingTask() {
        var task = DocumentTask.create(DocumentTaskType.REPORT, List.of("doc"), "claim");
        store.save(task);
        int claims = IntStream.range(0, 4).parallel()
                .map(i -> store.claimRunning(task.getTaskId())).sum();
        assertEquals(1, claims);
        assertNotNull(store.find(task.getTaskId()).orElseThrow().getStartedAt());
    }

    @AfterEach
    void cleanUp() {
        if (taskId != null) {
            repository.findByTaskId(taskId).ifPresent(repository::delete);
        }
    }

    @Test
    void pdfDownloadsExposeTheirOwnSettingsAndKeepLegacyArtifactsReadable() throws Exception {
        var savedOptions = ReportExportOptions.DEFAULT;
        var configuration = new ReportConfiguration(null, null, "导出核验", List.of(), "",
                savedOptions, null, null, null);
        var source = new Evidence("document-a", "设备手册.pdf", "chunk-a", "维护", 7, 7, 0.9);
        var document = new GeneratedDocument("导出核验", "核验摘要",
                List.of(new GeneratedSection("维护事项", "维护正文", List.of(source))), List.of(source))
                .withConfiguration(configuration);
        var task = DocumentTask.create(DocumentTaskType.REPORT, List.of("document-a"), "导出核验");
        taskId = task.getTaskId();
        var initialFile = exporter.export(document, taskId);
        task.markCompleted(document.title(), initialFile.path().toString(), initialFile.fileName());
        store.save(task);
        results.save(taskId, document);

        var legacy = new DocumentArtifactEntity();
        legacy.setTask(repository.findByTaskId(taskId).orElseThrow());
        legacy.setArtifactId("legacy-" + taskId);
        legacy.setFileName(initialFile.fileName());
        legacy.setContentType(initialFile.contentType());
        legacy.setPath(initialFile.path().toString());
        legacy.setFileSize(Files.size(initialFile.path()));
        legacy.setCreatedAt(LocalDateTime.now().minusDays(1));
        artifactRepository.saveAndFlush(legacy);
        var initial = artifacts.register(taskId, initialFile);

        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var artifactsUrl = "/api/document-tasks/" + taskId + "/artifacts";
        var firstExport = mvc.perform(post(artifactsUrl + "/pdf").contentType("application/json")
                        .content("""
                                {"citationStyle":"FILE_LOCATION","includeEvidenceAppendix":false}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exportOptions.citationStyle").value("FILE_LOCATION"))
                .andExpect(jsonPath("$.exportOptions.includeToc").value(true))
                .andExpect(jsonPath("$.exportOptions.includeEvidenceAppendix").value(false))
                .andReturn().getResponse();
        var firstDownloadUrl = objectMapper.readTree(firstExport.getContentAsByteArray()).get("downloadUrl").asText();

        mvc.perform(post(artifactsUrl + "/pdf").contentType("application/json")
                        .content("""
                                {"includeToc":false}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exportOptions.citationStyle").value("NUMBERED"))
                .andExpect(jsonPath("$.exportOptions.includeToc").value(false))
                .andExpect(jsonPath("$.exportOptions.includeEvidenceAppendix").value(true));

        mvc.perform(get(artifactsUrl))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(4))
                .andExpect(jsonPath("$[0].artifactId").value(legacy.getArtifactId()))
                .andExpect(jsonPath("$[0].exportOptions").doesNotExist())
                .andExpect(jsonPath("$[1].artifactId").value(initial.artifactId()))
                .andExpect(jsonPath("$[1].exportOptions.citationStyle").value("NUMBERED"))
                .andExpect(jsonPath("$[2].downloadUrl").value(firstDownloadUrl))
                .andExpect(jsonPath("$[2].exportOptions.includeEvidenceAppendix").value(false))
                .andExpect(jsonPath("$[3].exportOptions.includeToc").value(false));

        mvc.perform(get(artifactsUrl + "/" + legacy.getArtifactId()))
                .andExpect(status().isOk()).andExpect(content().contentType("application/pdf"))
                .andExpect(content().bytes(Files.readAllBytes(initialFile.path())));
        var download = mvc.perform(get(firstDownloadUrl))
                .andExpect(status().isOk()).andExpect(content().contentType("application/pdf"))
                .andReturn().getResponse().getContentAsByteArray();
        try (var pdf = Loader.loadPDF(download)) {
            var text = new PDFTextStripper().getText(pdf);
            assertTrue(text.contains("目录"));
            assertTrue(text.contains("设备手册.pdf"));
            assertFalse(text.contains("参考资料"));
        }
        assertEquals(savedOptions, results.read(taskId).configuration().exportOptions());
    }

    @Test
    void updateAfterReadingPersistsTaskWithDocumentIds() {
        DocumentTask task = DocumentTask.create(
                DocumentTaskType.REPORT, List.of("document-a"), "integration test");
        task.setConfiguration(ReportTemplates.resolve(new com.wuyunbin.rag.dto.DocumentTaskRequest(
                DocumentTaskType.REPORT, task.getDocumentIds(), task.getInstruction(), "ANALYSIS", "1", null, null, null)));
        taskId = task.getTaskId();
        store.save(task);

        DocumentTask loaded = store.find(taskId).orElseThrow();
        assertEquals(task.getConfiguration(), loaded.getConfiguration());
        loaded.markRunning();

        assertDoesNotThrow(() -> store.update(loaded));
    }
}
