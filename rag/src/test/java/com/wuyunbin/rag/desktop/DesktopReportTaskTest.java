package com.wuyunbin.rag.desktop;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuyunbin.rag.dto.DocumentTask;
import com.wuyunbin.rag.dto.DocumentTaskRequest;
import com.wuyunbin.rag.dto.DocumentTaskType;
import com.wuyunbin.rag.dto.ReportConfiguration;
import com.wuyunbin.rag.dto.ReportExportOptions;
import com.wuyunbin.rag.service.comparison.ComparisonResult;
import com.wuyunbin.rag.service.export.DocumentExporter;
import com.wuyunbin.rag.service.generation.EvidenceIntegrityValidator;
import com.wuyunbin.rag.service.generation.OriginalPassages;
import com.wuyunbin.rag.service.generation.model.GeneratedDocument;
import com.wuyunbin.rag.service.task.DocumentTaskExecutor;
import com.wuyunbin.rag.service.task.DocumentTaskProperties;
import com.wuyunbin.rag.service.task.DocumentTaskRunner;
import com.wuyunbin.rag.service.task.DocumentTaskService;
import com.wuyunbin.rag.service.task.DocumentTaskValidator;
import com.wuyunbin.rag.service.task.GeneratedDocumentStorage;
import com.wuyunbin.rag.service.task.InMemoryDocumentTaskStore;
import com.wuyunbin.rag.service.task.TaskArtifactService;
import com.wuyunbin.rag.service.task.TaskProgressPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DesktopReportTaskTest {
    @TempDir
    Path directory;
    private DesktopSettingsStore settings;
    private final InMemoryDocumentTaskStore tasks = new InMemoryDocumentTaskStore();
    private final GeneratedDocumentStorage results = mock(GeneratedDocumentStorage.class);
    private final TaskArtifactService artifacts = mock(TaskArtifactService.class);
    private final DocumentTaskValidator validator = mock(DocumentTaskValidator.class);

    @BeforeEach
    void configureDesktop() throws IOException {
        settings = new DesktopSettingsStore(directory.resolve("settings.json"), new ObjectMapper());
        saveSettings("original-model", "旧目录");
    }

    @Test
    void submissionAndOrdinaryRetryUseTheFirstSnapshot() throws IOException {
        var taskService = service(mock(DocumentTaskRunner.class));
        var frozen = settings.generationSnapshot();
        var response = taskService.createAndExecute(new DocumentTaskRequest(DocumentTaskType.SUMMARY,
                List.of("doc"), "生成"));
        var original = tasks.find(response.taskId()).orElseThrow();
        original.markFailed("模型暂时不可用");
        tasks.update(original);
        saveSettings("new-model", "新目录");

        var retry = taskService.retry(original.getTaskId());
        assertEquals(frozen, tasks.find(original.getTaskId()).orElseThrow().getGenerationSnapshot());
        assertEquals(frozen, tasks.find(retry.taskId()).orElseThrow().getGenerationSnapshot());
    }

    @Test
    void retryOfHistoricalTaskFreezesSettingsWhenNoSnapshotWasSaved() {
        var taskService = service(mock(DocumentTaskRunner.class));
        var original = DocumentTask.create(DocumentTaskType.REPORT, List.of("doc"), "历史任务");
        original.markFailed("模型暂时不可用");
        tasks.save(original);

        var retry = taskService.retry(original.getTaskId());

        assertEquals(settings.generationSnapshot(), tasks.find(retry.taskId()).orElseThrow().getGenerationSnapshot());
    }

    @Test
    void extractionRetryFreezesCurrentSettingsAndKeepsArchivedReportConfiguration() throws IOException {
        var taskService = service(mock(DocumentTaskRunner.class));
        var original = DocumentTask.create(DocumentTaskType.COMPARE, List.of("a", "b"), "提取");
        original.setGenerationSnapshot(settings.generationSnapshot());
        original.markCompleted("已存档", "original.pdf", "original.pdf");
        tasks.save(original);
        var comparison = new ComparisonResult(List.of(new ComparisonResult.Source("a", "甲.pdf"),
                new ComparisonResult.Source("b", "乙.pdf")), List.of(new ComparisonResult.Row("巡检", List.of(
                new ComparisonResult.Cell("a", ComparisonResult.Status.EXTRACTION_FAILED, "提取失败", List.of()),
                new ComparisonResult.Cell("b", ComparisonResult.Status.NOT_FOUND, "缺少依据", List.of())))),
                List.of(), new ComparisonResult.Metrics(2, 1, 100));
        var archived = new ReportConfiguration(null, null, "已存档", List.of(), "提取",
                ReportExportOptions.DEFAULT, List.of("巡检"), "original-model", "traceable-report-v2.2");
        var originalReport = new GeneratedDocument("已存档", "", List.of(), List.of())
                .withComparison(comparison).withConfiguration(archived);
        when(results.read(original.getTaskId())).thenReturn(originalReport);
        saveSettings("new-model", "新目录");

        var retried = taskService.retryExtraction(original.getTaskId(), "a");
        var queued = tasks.find(retried.taskId()).orElseThrow();
        assertNotEquals(original.getTaskId(), retried.taskId());
        assertEquals(archived, queued.getConfiguration());
        assertEquals(settings.generationSnapshot(), queued.getGenerationSnapshot());
        assertEquals(new DocumentTask.ComparisonRetry(original.getTaskId(), "a"), queued.getComparisonRetry());
        verify(validator).validateDocumentsExist(List.of("a"));
    }

    @Test
    void reExportOfHistoricalTaskUsesCurrentOutputWithoutCallingTheModel() throws IOException {
        var generator = mock(DocumentTaskExecutor.class);
        var model = mock(ChatModel.class);
        var exporter = mock(DocumentExporter.class);
        var runner = new DocumentTaskRunner(tasks, generator, model, exporter, results, artifacts,
                mock(EvidenceIntegrityValidator.class), mock(TaskProgressPublisher.class),
                mock(OriginalPassages.class), Runnable::run);
        var taskService = service(runner);
        var original = DocumentTask.create(DocumentTaskType.REPORT, List.of("doc"), "生成");
        tasks.save(original);
        var report = new GeneratedDocument("历史报告", "摘要", List.of(), List.of());
        when(results.read(original.getTaskId())).thenReturn(report);
        saveSettings("new-model", "新目录");

        taskService.reExportPdf(original.getTaskId(), ReportExportOptions.DEFAULT);

        verify(exporter).export(same(report), startsWith(original.getTaskId() + "-reexport-"),
                same(ReportExportOptions.DEFAULT), eq(directory.resolve("新目录")));
        verifyNoInteractions(generator, model);
    }

    private DocumentTaskService service(DocumentTaskRunner runner) {
        var service = new DocumentTaskService(validator, tasks, results, artifacts, runner, new DocumentTaskProperties());
        ReflectionTestUtils.setField(service, "desktopSettings", settings);
        return service;
    }

    private void saveSettings(String model, String outputDirectory) throws IOException {
        var connection = settings.activeConnection();
        settings.save(new DesktopSettings(model, 0.4, 0.8, 512, directory.resolve(outputDirectory).toString(),
                connection.modelOrigin(), connection.embeddingModel(), connection.embeddingDimension()));
    }
}
