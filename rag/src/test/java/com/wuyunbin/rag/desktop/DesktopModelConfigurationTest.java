package com.wuyunbin.rag.desktop;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DesktopModelConfigurationTest {
    @TempDir
    Path directory;

    private final ObjectMapper mapper = new ObjectMapper();
    private final DesktopIndexBinding index = mock(DesktopIndexBinding.class);
    private final DesktopActivity activity = mock(DesktopActivity.class);
    private final LmStudioClient models = mock(LmStudioClient.class);
    private DesktopSettingsStore store;
    private DesktopSettings saved;
    private DesktopSettingsController controller;

    @BeforeEach
    void setUp() throws IOException {
        store = new DesktopSettingsStore(directory.resolve("settings.json"), mapper);
        var defaults = store.get();
        saved = new DesktopSettings("old-model", 0.4, 0.8, 1024, defaults.outputDirectory(),
                defaults.modelOrigin(), defaults.embeddingModel(), defaults.embeddingDimension());
        store.save(saved);
        controller = new DesktopSettingsController(store, index, activity, models);
    }

    @Test
    void savesTheLoadedInstanceAndMeasuredDimensionWithoutChangingOtherSettings() throws Exception {
        var generation = new LmStudioClient.Model("generation", "生成", "llm", false, "generation");
        var loaded = new LmStudioClient.Model("generation-instance", "生成", "llm", true, "generation");
        var embedding = new LmStudioClient.Model("embedding-id", "嵌入", "embedding", true, "embedding-key");
        when(models.models(saved.modelOrigin())).thenReturn(List.of(generation, embedding),
                List.of(loaded, embedding), List.of(loaded, embedding));
        when(models.load(saved.modelOrigin(), generation)).thenReturn(loaded.id());
        probe(loaded.id(), embedding.id(), 12);

        var state = controller.configureModels(request(generation, embedding));

        assertEquals(new DesktopSettings(loaded.id(), saved.temperature(), saved.topP(), saved.maxTokens(),
                saved.outputDirectory(), saved.modelOrigin(), embedding.id(), 12), state.settings());
        assertTrue(state.restartRequired());
        assertEquals(state.settings(), readSettings());
        verify(models, never()).load(saved.modelOrigin(), embedding);
    }

    @Test
    void removedInstanceRequiresReselectionEvenIfAnotherInstanceOfTheSameModelIsAvailable() throws Exception {
        var replacement = new LmStudioClient.Model("generation-new", "生成", "llm", true, "generation-key");
        var embedding = new LmStudioClient.Model(saved.embeddingModel(), "嵌入", "embedding", true, "embedding-key");
        when(models.models(saved.modelOrigin())).thenReturn(List.of(replacement, embedding));

        var failure = assertThrows(ResponseStatusException.class, () ->
                controller.configureModels(request("generation-old", "generation-key", embedding.id(), embedding.key())));

        assertTrue(failure.getReason().contains("重新选择"));
        assertEquals(saved, readSettings());
        verify(models, never()).load(anyString(), any());
        verify(models, never()).test(anyString(), anyString(), anyString());
    }

    @Test
    void rejectsAMismatchedLoadInstanceBeforeInference() throws Exception {
        var generation = new LmStudioClient.Model("generation-key", "生成", "llm", false, "generation-key");
        var impostor = new LmStudioClient.Model("instance", "其他", "llm", true, "another-key");
        var embedding = new LmStudioClient.Model(saved.embeddingModel(), "嵌入", "embedding", true, "embedding-key");
        when(models.models(saved.modelOrigin())).thenReturn(List.of(generation, embedding), List.of(impostor, embedding));
        when(models.load(saved.modelOrigin(), generation)).thenReturn(impostor.id());

        var failure = assertThrows(ResponseStatusException.class, () ->
                controller.configureModels(request(generation, embedding)));

        assertTrue(failure.getReason().contains("生成模型"));
        assertEquals(saved, readSettings());
        verify(models, never()).test(anyString(), anyString(), anyString());
    }

    @Test
    void lockedEmbeddingPreservesExactLegacyCanonicalIdAndRejectsDimensionDrift() throws Exception {
        when(index.locked()).thenReturn(true);
        var generation = new LmStudioClient.Model("generation", "生成", "llm", true, "generation");
        var embedding = new LmStudioClient.Model("loaded-instance", "嵌入", "embedding", true, saved.embeddingModel());
        when(models.models(saved.modelOrigin())).thenReturn(List.of(generation, embedding));
        when(models.test(saved.modelOrigin(), saved.embeddingModel(), "embedding"))
                .thenReturn(new LmStudioClient.TestResult("ready", saved.embeddingDimension() + 1),
                        new LmStudioClient.TestResult("ready", saved.embeddingDimension()));
        when(models.test(saved.modelOrigin(), generation.id(), "llm"))
                .thenReturn(new LmStudioClient.TestResult("ready", null));
        var request = request(generation.id(), generation.key(), saved.embeddingModel(), embedding.key());

        var failure = assertThrows(ResponseStatusException.class, () -> controller.configureModels(request));
        assertTrue(failure.getReason().contains("维度"));
        assertEquals(saved, readSettings());
        verify(models, never()).test(anyString(), eq(embedding.id()), eq("embedding"));

        var state = controller.configureModels(request);
        assertEquals(saved.connection(), state.settings().connection());
        assertEquals(generation.id(), state.settings().model());
        assertFalse(state.restartRequired());
    }

    @Test
    void rechecksIndexLocksAfterSuccessfulModelProbesBeforePersisting() throws Exception {
        var generation = new LmStudioClient.Model("generation", "生成", "llm", true, "generation");
        var embedding = new LmStudioClient.Model("different-embedding", "嵌入", "embedding", true, "embedding-key");
        when(models.models(saved.modelOrigin())).thenReturn(List.of(generation, embedding));
        probe(generation.id(), embedding.id(), 12);
        when(models.test(saved.modelOrigin(), generation.id(), "llm")).thenAnswer(invocation -> {
            when(index.locked()).thenReturn(true);
            return new LmStudioClient.TestResult("ready", null);
        });

        assertEquals(409, assertThrows(ResponseStatusException.class, () ->
                controller.configureModels(request(generation, embedding))).getStatusCode().value());
        assertEquals(saved, readSettings());
    }

    @Test
    void failedGenerationProbeKeepsSavedSettingsIntact() throws Exception {
        var generation = new LmStudioClient.Model("generation", "生成", "llm", true, "generation");
        var embedding = new LmStudioClient.Model("different-embedding", "嵌入", "embedding", true, "embedding-key");
        when(models.models(saved.modelOrigin())).thenReturn(List.of(generation, embedding));
        probe(generation.id(), embedding.id(), 12);
        when(models.test(saved.modelOrigin(), generation.id(), "llm"))
                .thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY, "结构化输出无效。"));

        var failure = assertThrows(ResponseStatusException.class, () ->
                controller.configureModels(request(generation, embedding)));

        assertTrue(failure.getReason().contains("生成模型"));
        assertEquals(saved, readSettings());
    }

    @Test
    void rejectsTheSameInstanceIdIfItMovesToAnotherModelDuringProbes() throws Exception {
        var generation = new LmStudioClient.Model("generation", "生成", "llm", true, "generation");
        var rebound = new LmStudioClient.Model(generation.id(), "其他生成", "llm", true, "another-key");
        var embedding = new LmStudioClient.Model(saved.embeddingModel(), "嵌入", "embedding", true, "embedding-key");
        when(models.models(saved.modelOrigin())).thenReturn(List.of(generation, embedding), List.of(rebound, embedding));
        probe(generation.id(), embedding.id(), saved.embeddingDimension());

        var failure = assertThrows(ResponseStatusException.class, () ->
                controller.configureModels(request(generation, embedding)));

        assertTrue(failure.getReason().contains("重新选择"));
        assertEquals(saved, readSettings());
    }

    @Test
    void rechecksOngoingIndexWritesWhenDiscoveryShowsANewDimension() throws Exception {
        var generation = new LmStudioClient.Model("generation", "生成", "llm", true, "generation");
        var embedding = new LmStudioClient.Model(saved.embeddingModel(), "嵌入", "embedding", true, "embedding-key");
        when(models.models(saved.modelOrigin())).thenReturn(List.of(generation, embedding));
        probe(generation.id(), embedding.id(), saved.embeddingDimension() + 1);
        when(models.test(saved.modelOrigin(), generation.id(), "llm")).thenAnswer(invocation -> {
            when(activity.indexWritesActive()).thenReturn(true);
            return new LmStudioClient.TestResult("ready", null);
        });

        var failure = assertThrows(ResponseStatusException.class, () ->
                controller.configureModels(request(generation, embedding)));

        assertTrue(failure.getReason().contains("正在导入"));
        assertEquals(saved, readSettings());
    }

    @Test
    void loadsAnUnloadedModelForALockedCanonicalKeyAndProbesTheSavedId() throws Exception {
        when(index.locked()).thenReturn(true);
        var generation = new LmStudioClient.Model("generation", "生成", "llm", true, "generation");
        var unloaded = new LmStudioClient.Model(saved.embeddingModel(), "嵌入", "embedding", false, saved.embeddingModel());
        var loaded = new LmStudioClient.Model("new-instance", "嵌入", "embedding", true, saved.embeddingModel());
        when(models.models(saved.modelOrigin())).thenReturn(List.of(generation, unloaded), List.of(generation, loaded));
        when(models.load(saved.modelOrigin(), unloaded)).thenReturn(loaded.id());
        probe(generation.id(), saved.embeddingModel(), saved.embeddingDimension());

        var state = controller.configureModels(request(generation, unloaded));

        assertEquals(saved.connection(), state.settings().connection());
        assertEquals(generation.id(), state.settings().model());
        assertFalse(state.restartRequired());
        verify(models, never()).test(anyString(), eq(loaded.id()), eq("embedding"));
        assertEquals(state.settings(), readSettings());
    }

    @Test
    void rejectsAnInstanceReassignedBetweenDiscoveryAndSubmissionBeforeCallingEitherModel() throws Exception {
        var generation = new LmStudioClient.Model("custom-id", "其他生成", "llm", true, "another-key");
        var embedding = new LmStudioClient.Model(saved.embeddingModel(), "嵌入", "embedding", true, "embedding-key");
        when(models.models(saved.modelOrigin())).thenReturn(List.of(generation, embedding));
        probe(generation.id(), embedding.id(), saved.embeddingDimension());

        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(post("/api/desktop/settings/configure-models").contentType("application/json")
                        .content("""
                                {"modelOrigin":"%s","generationModelId":"custom-id","generationModelKey":"old-key",
                                 "embeddingModelId":"%s","embeddingModelKey":"embedding-key"}
                                """.formatted(saved.modelOrigin(), embedding.id())))
                .andExpect(status().isConflict());

        assertEquals(saved, readSettings());
        verify(models, never()).load(anyString(), any());
        verify(models, never()).test(anyString(), anyString(), anyString());
    }

    private void probe(String generation, String embedding, int dimension) {
        when(models.test(saved.modelOrigin(), embedding, "embedding"))
                .thenReturn(new LmStudioClient.TestResult("ready", dimension));
        when(models.test(saved.modelOrigin(), generation, "llm"))
                .thenReturn(new LmStudioClient.TestResult("ready", null));
    }

    private DesktopSettings readSettings() throws IOException {
        return mapper.readValue(directory.resolve("settings.json").toFile(), DesktopSettings.class);
    }

    private DesktopSettingsController.ConfigureModels request(LmStudioClient.Model generation,
                                                               LmStudioClient.Model embedding) {
        return request(generation.id(), generation.key(), embedding.id(), embedding.key());
    }

    private DesktopSettingsController.ConfigureModels request(String generationId, String generationKey,
                                                               String embeddingId, String embeddingKey) {
        return new DesktopSettingsController.ConfigureModels(saved.modelOrigin(), generationId, generationKey,
                embeddingId, embeddingKey);
    }
}
