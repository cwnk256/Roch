package com.wuyunbin.rag.desktop;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.springframework.http.HttpStatus.BAD_GATEWAY;
import static org.springframework.http.HttpStatus.CONFLICT;

@RestController
@Profile("desktop")
@RequestMapping("/api/desktop")
final class DesktopSettingsController {
    private final DesktopSettingsStore store;
    private final DesktopIndexBinding index;
    private final DesktopActivity activity;
    private final LmStudioClient models;
    @Value("${rag.desktop.native-vector.enabled:false}")
    private boolean nativeVectorEnabled;

    DesktopSettingsController(DesktopSettingsStore store, DesktopIndexBinding index, DesktopActivity activity,
                              LmStudioClient models) {
        this.store = store;
        this.index = index;
        this.activity = activity;
        this.models = models;
    }

    record State(DesktopSettings settings, DesktopSettings.Connection activeConnection, DesktopSettings generationSettings,
                 boolean restartRequired, boolean activeTasks, boolean embeddingLocked, boolean configured) {}
    record ModelAddress(String modelOrigin) {}
    record ModelList(List<LmStudioClient.Model> models) {}
    record ModelTest(String modelOrigin, String model, String type) {}
    record ConfigureModels(String modelOrigin, String generationModelId, String generationModelKey,
                           String embeddingModelId, String embeddingModelKey) {}
    private record SelectedModel(LmStudioClient.Model catalogModel, String inferenceId, String loadedInstanceId,
                                 boolean keepSavedCanonicalId) {}

    @GetMapping("/settings")
    synchronized State state() {
        var saved = store.get();
        return new State(saved, store.activeConnection(), store.generationSettings(), store.needsRestart(),
                activity.activeTasks(), index.locked(), store.configured());
    }

    @PutMapping("/settings")
    synchronized State save(@RequestBody DesktopSettings settings) throws IOException {
        var candidate = settings.validated();
        validateVectorDimensions(candidate.embeddingDimension());
        boolean connectionChanged = !candidate.connection().equals(store.activeConnection());
        if (connectionChanged) checkIndexCanSwitch();
        var previous = store.get();
        if (!store.configured() || (connectionChanged && !candidate.connection().equals(previous.connection()))) {
            int actual = models.test(candidate.modelOrigin(), candidate.embeddingModel(), "embedding").dimension();
            if (actual != candidate.embeddingDimension()) {
                throw new IllegalArgumentException("嵌入维度与实际模型不一致，请测试模型后保存。");
            }
        }
        if (!candidate.model().isBlank() && (!candidate.model().equals(previous.model())
                || !candidate.modelOrigin().equals(previous.modelOrigin()))) {
            models.test(candidate.modelOrigin(), candidate.model(), "llm");
        }
        return persist(candidate);
    }

    private State persist(DesktopSettings candidate) throws IOException {
        synchronized (activity) {
            if (!candidate.connection().equals(store.activeConnection())) checkIndexCanSwitch();
            store.save(candidate);
        }
        return state();
    }

    private void validateVectorDimensions(int dimensions) {
        if (nativeVectorEnabled) NativeDesktopVectorConfiguration.validateDimensions(dimensions);
    }

    private void checkIndexCanSwitch() {
        if (activity.indexWritesActive()) {
            throw new ResponseStatusException(CONFLICT, "正在导入或重建索引，请完成后再修改嵌入连接。");
        }
        if (index.locked()) {
            throw new ResponseStatusException(CONFLICT, "知识库已有索引，无法修改嵌入模型或模型服务地址。");
        }
    }

    @PostMapping("/settings/models")
    ModelList list(@RequestBody ModelAddress address) {
        return new ModelList(models.models(address.modelOrigin()));
    }

    @PostMapping("/settings/test-model")
    LmStudioClient.TestResult test(@RequestBody ModelTest request) {
        return models.test(request.modelOrigin(), request.model(), request.type());
    }

    @PostMapping("/settings/configure-models")
    synchronized State configureModels(@RequestBody ConfigureModels request) throws IOException {
        String origin = DesktopSettings.normalizeOrigin(request.modelOrigin());
        String generationId = DesktopSettings.modelId(request.generationModelId(), false);
        String generationKey = DesktopSettings.modelId(request.generationModelKey(), false);
        String embeddingId = DesktopSettings.modelId(request.embeddingModelId(), false);
        String embeddingKey = DesktopSettings.modelId(request.embeddingModelKey(), false);
        var active = store.activeConnection();
        boolean matchesActive = origin.equals(active.modelOrigin()) && embeddingId.equals(active.embeddingModel());
        if (!matchesActive) checkIndexCanSwitch();
        boolean preserveEmbedding = matchesActive && index.locked();

        var catalog = readCatalog(origin);
        var generation = selectModel(catalog, generationId, "llm", false);
        var embedding = selectModel(catalog, embeddingId, "embedding", preserveEmbedding);
        if (!generation.key().equals(generationKey)) throw selectionChanged(generation.type());
        if (!embedding.key().equals(embeddingKey)) throw selectionChanged(embedding.type());
        var selectedEmbedding = prepareModel(origin, embedding, preserveEmbedding);
        var selectedGeneration = prepareModel(origin, generation, false);
        if (!generation.loaded() || !embedding.loaded()) {
            verifySelections(readCatalog(origin), selectedGeneration, selectedEmbedding);
        }

        Integer dimension = runStage("测试嵌入模型失败。", () ->
                models.test(origin, selectedEmbedding.inferenceId(), "embedding")).dimension();
        if (dimension == null || dimension < 1 || dimension > 32768) {
            throw new ResponseStatusException(BAD_GATEWAY, "测试嵌入模型失败。模型返回的向量维度超出范围。");
        }
        validateVectorDimensions(dimension);
        if (preserveEmbedding && dimension != active.embeddingDimension()) {
            throw new ResponseStatusException(CONFLICT, "已锁定的嵌入模型返回了不同的向量维度，请恢复与现有索引匹配的模型。");
        }
        runStage("测试生成模型失败。", () -> models.test(origin, selectedGeneration.inferenceId(), "llm"));
        verifySelections(readCatalog(origin), selectedGeneration, selectedEmbedding);

        var previous = store.get();
        var candidate = new DesktopSettings(selectedGeneration.inferenceId(), previous.temperature(), previous.topP(),
                previous.maxTokens(), previous.outputDirectory(), origin, selectedEmbedding.inferenceId(), dimension);
        return persist(candidate.validated());
    }

    private List<LmStudioClient.Model> readCatalog(String origin) {
        return runStage("读取 LM Studio 模型列表失败。", () -> models.models(origin));
    }

    private static LmStudioClient.Model selectModel(List<LmStudioClient.Model> catalog, String id, String type,
                                                     boolean allowSavedCanonicalId) {
        var matches = catalog.stream().filter(model -> model.type().equals(type) && model.id().equals(id)).toList();
        if (matches.size() == 1 && catalog.stream().noneMatch(model ->
                model.type().equals(type) && model.key().equals(id) && !matches.getFirst().key().equals(id))) {
            return matches.getFirst();
        }
        if (matches.isEmpty() && allowSavedCanonicalId) {
            // A legacy index may already use the canonical key rather than an instance ID.
            var canonical = catalog.stream().filter(model -> model.type().equals(type) && model.key().equals(id))
                    .findFirst().orElse(null);
            if (canonical != null) {
                return new LmStudioClient.Model(id, canonical.name(), type, canonical.loaded(), canonical.key());
            }
        }
        throw selectionChanged(type);
    }

    private SelectedModel prepareModel(String address, LmStudioClient.Model model, boolean preserveEmbedding) {
        boolean keepSavedCanonicalId = preserveEmbedding && model.id().equals(model.key());
        String loadedInstanceId = model.loaded() ? null
                : runStage("加载" + modelLabel(model.type()) + "失败。", () -> models.load(address, model));
        String inferenceId = loadedInstanceId == null || keepSavedCanonicalId ? model.id() : loadedInstanceId;
        return new SelectedModel(model, inferenceId, loadedInstanceId, keepSavedCanonicalId);
    }

    private static void verifySelections(List<LmStudioClient.Model> catalog, SelectedModel... selections) {
        for (var selected : selections) {
            var original = selected.catalogModel();
            if (selected.loadedInstanceId() != null) {
                verifyListedModel(catalog, original, selected.loadedInstanceId(), false);
            }
            if (!selected.inferenceId().equals(selected.loadedInstanceId())) {
                verifyListedModel(catalog, original, selected.inferenceId(), selected.keepSavedCanonicalId());
            }
        }
    }

    private static void verifyListedModel(List<LmStudioClient.Model> catalog, LmStudioClient.Model original,
                                          String id, boolean allowSavedCanonicalId) {
        var listed = selectModel(catalog, id, original.type(), allowSavedCanonicalId);
        if (!listed.loaded() || !listed.key().equals(original.key())) {
            throw selectionChanged(original.type());
        }
    }

    private static ResponseStatusException selectionChanged(String modelType) {
        return new ResponseStatusException(CONFLICT,
                "所选" + modelLabel(modelType) + "已变化或不可用，请刷新列表并重新选择。");
    }

    private static String modelLabel(String type) {
        return "llm".equals(type) ? "生成模型" : "嵌入模型";
    }

    private static <T> T runStage(String message, Supplier<T> action) {
        try {
            return action.get();
        } catch (ResponseStatusException exception) {
            throw new ResponseStatusException(exception.getStatusCode(), message + exception.getReason(), exception);
        }
    }

    @PostMapping("/shutdown")
    ResponseEntity<Void> shutdown(@RequestParam(defaultValue = "true") boolean restart) {
        if (!activity.prepareShutdown()) {
            throw new ResponseStatusException(CONFLICT, "有操作或报告任务正在运行，请完成后再重启。");
        }
        try {
            if (restart && store.needsRestart() && index.locked()) {
                throw new ResponseStatusException(CONFLICT, "已有新索引，重启前请恢复当前生效的嵌入配置。");
            }
            return ResponseEntity.noContent().build();
        } catch (RuntimeException exception) {
            activity.cancelShutdown();
            throw exception;
        }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> invalid(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(Map.of("error", exception instanceof java.nio.file.InvalidPathException
                ? "报告输出路径无效。" : exception.getMessage()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> unavailable(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).body(Map.of("error", exception.getReason()));
    }

    @ExceptionHandler(IOException.class)
    ResponseEntity<Map<String, String>> writeFailed(IOException exception) {
        return ResponseEntity.unprocessableContent().body(Map.of("error", "无法写入报告目录或保存设置，请检查磁盘和目录权限。"));
    }
}
