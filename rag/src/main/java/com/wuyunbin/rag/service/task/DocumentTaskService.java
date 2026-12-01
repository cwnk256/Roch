package com.wuyunbin.rag.service.task;

import com.wuyunbin.rag.desktop.DesktopSettingsStore;
import com.wuyunbin.rag.dto.*;
import com.wuyunbin.rag.service.export.DocumentExporter;
import com.wuyunbin.rag.service.generation.model.GeneratedDocument;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;

/**
 * 文档任务服务：负责任务生命周期（校验 → 创建 → 执行 → 导出 → 终态），
 * 实际的"检索 + 生成"编排在 {@link DocumentTaskExecutor}，文件渲染在 {@link DocumentExporter}。
 *
 * <p>创建后立即返回 PENDING 快照，由后台执行器生成文档并更新任务状态。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentTaskService {

    private final DocumentTaskValidator validator;
    private final DocumentTaskStore taskStore;
    private final GeneratedDocumentStorage generatedDocumentStorage;
    private final TaskArtifactService artifactService;
    private final DocumentTaskRunner runner;
    private final DocumentTaskProperties properties;
    @Autowired(required = false)
    private DesktopSettingsStore desktopSettings;

    /**
     * 创建文档任务并提交给后台执行器。
     *
     * @throws IllegalArgumentException       参数非法（400）
     * @throws IllegalStateException          指定文档不存在或未就绪（404）
     */
    public DocumentTaskResponse createAndExecute(DocumentTaskRequest request) {
        // 1. 参数校验
        validator.validateRequest(request);
        ReportConfiguration configuration = ReportTemplates.resolve(request).withRetrieval(properties.snapshotRetrieval());
        // 2. 资料范围校验：先校验再建任务，非法引用不产生残留任务
        validator.validateDocumentsExist(request.documentIds());

        // 3. 创建任务（PENDING）
        DocumentTask task = DocumentTask.create(request.type(), request.documentIds(), request.instruction());
        task.setConfiguration(configuration);
        task.setGenerationSnapshot(currentDesktopSnapshot());
        return enqueue(task);
    }

    private ReportGenerationSnapshot currentDesktopSnapshot() {
        if (desktopSettings == null) {
            return null;
        }
        var snapshot = desktopSettings.generationSnapshot();
        if (snapshot.model().isBlank()) {
            throw new IllegalArgumentException("请先在设置中选择并保存 LM Studio 生成模型。");
        }
        return snapshot;
    }

    private DocumentTaskResponse enqueue(DocumentTask task) {
        taskStore.save(task);
        log.info("[DocumentTask] taskId={} type={} documents={} instructionLength={} status=PENDING",
                task.getTaskId(), task.getType(), task.getDocumentIds().size(),
                task.getInstruction().length());

        var pending = DocumentTaskResponse.from(task);
        try {
            runner.submit(task.getTaskId());
        } catch (RejectedExecutionException e) {
            task.markFailed("任务暂时无法入队，请稍后重试。");
            task.setErrorCode("TASK_QUEUE_REJECTED");
            taskStore.update(task);
            throw e;
        }
        return pending;
    }

    /**
     * 按 ID 查询任务。
     */
    public Optional<DocumentTask> find(String taskId) {
        return taskStore.find(taskId);
    }

    public PageResult<DocumentTask> list(int page, int size) {
        return taskStore.list(page, size);
    }

    public DocumentTaskResponse retry(String taskId) {
        DocumentTask old = find(taskId).orElseThrow(() -> new IllegalArgumentException("任务不存在: " + taskId));
        if (old.getStatus() != DocumentTaskStatus.FAILED)
            throw new IllegalStateException("仅 FAILED 任务可重试");
        var comparisonRetry = old.getComparisonRetry();
        validator.validateDocumentsExist(comparisonRetry == null ? old.getDocumentIds() : List.of(comparisonRetry.documentId()));
        DocumentTask retry = DocumentTask.create(old.getType(), old.getDocumentIds(), old.getInstruction());
        retry.setConfiguration(old.getConfiguration());
        var snapshot = old.getGenerationSnapshot();
        retry.setGenerationSnapshot(snapshot == null ? currentDesktopSnapshot() : snapshot);
        retry.setComparisonRetry(comparisonRetry);
        return enqueue(retry);
    }

    public DocumentTaskResponse retryExtraction(String taskId, String documentId) {
        DocumentTask original = find(taskId).orElseThrow(() -> new IllegalArgumentException("任务不存在: " + taskId));
        if (original.getType() != DocumentTaskType.COMPARE || original.getStatus() != DocumentTaskStatus.COMPLETED) {
            throw new IllegalStateException("仅已完成的多文档对比可以重试提取");
        }
        if (!original.getDocumentIds().contains(documentId)) {
            throw new IllegalArgumentException("该文档未参与本次对比");
        }
        GeneratedDocument snapshot = generatedDocumentStorage.read(taskId);
        if (snapshot.comparison() == null || !snapshot.comparison().canRetryExtraction(documentId)) {
            throw new IllegalStateException("该文档没有提取失败的比较维度");
        }
        var configuration = snapshot.configuration() != null ? snapshot.configuration() : original.getConfiguration();
        if (configuration == null) {
            throw new IllegalStateException("原报告缺少保存的比较配置");
        }
        validator.validateDocumentsExist(List.of(documentId));
        DocumentTask retry = DocumentTask.create(original.getType(), original.getDocumentIds(), original.getInstruction());
        retry.setTitle(snapshot.title());
        retry.setConfiguration(configuration);
        retry.setGenerationSnapshot(currentDesktopSnapshot());
        retry.setComparisonRetry(new DocumentTask.ComparisonRetry(taskId, documentId));
        return enqueue(retry);
    }

    public GeneratedDocument readResult(String taskId) {
        return generatedDocumentStorage.read(taskId);
    }

    public java.util.List<DocumentArtifactResponse> artifacts(String taskId) {
        return artifactService.list(taskId);
    }

    public java.nio.file.Path artifactPath(String taskId, String artifactId) {
        return artifactService.findPath(taskId, artifactId);
    }

    public DocumentArtifactResponse reExportPdf(String taskId, ReportExportOptions options) {
        find(taskId).orElseThrow(() -> new IllegalArgumentException("任务不存在: " + taskId));
        GeneratedDocument document = generatedDocumentStorage.read(taskId);
        return desktopSettings == null ? runner.reExport(taskId, document, options)
                : runner.reExport(taskId, document, options, Path.of(desktopSettings.get().outputDirectory()));
    }
}
