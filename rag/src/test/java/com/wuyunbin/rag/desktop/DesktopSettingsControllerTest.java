package com.wuyunbin.rag.desktop;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuyunbin.rag.persistence.task.DocumentTaskJpaRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DesktopSettingsControllerTest {
    @TempDir
    Path directory;

    @Test
    void firstSaveProbesEvenTheDefaultEmbeddingConnection() throws Exception {
        var store = new DesktopSettingsStore(directory.resolve("settings.json"), new ObjectMapper());
        var models = mock(LmStudioClient.class);
        var settings = store.get();
        when(models.test(settings.modelOrigin(), settings.embeddingModel(), "embedding"))
                .thenReturn(new LmStudioClient.TestResult("ready", settings.embeddingDimension() + 1));
        var controller = new DesktopSettingsController(store, mock(DesktopIndexBinding.class),
                new DesktopActivity(mock(DocumentTaskJpaRepository.class), mock(JdbcTemplate.class), false), models);

        assertFalse(controller.state().configured());
        assertThrows(IllegalArgumentException.class, () -> controller.save(settings));
        assertFalse(controller.state().configured());
        assertFalse(java.nio.file.Files.exists(directory.resolve("settings.json")));
    }

    @Test
    void durableOcrActivityPreventsEmbeddingChangesAndShutdown() throws Exception {
        var store = new DesktopSettingsStore(directory.resolve("settings.json"), new ObjectMapper());
        var saved = store.get();
        store.save(saved);
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(contains("status IN ('QUEUED', 'RUNNING', 'INDEXING')"), eq(Boolean.class)))
                .thenReturn(true, true, true, false);
        var activity = new DesktopActivity(mock(DocumentTaskJpaRepository.class), jdbc, true);
        var controller = new DesktopSettingsController(store, mock(DesktopIndexBinding.class), activity,
                mock(LmStudioClient.class));
        var candidate = new DesktopSettings(saved.model(), saved.temperature(), saved.topP(), saved.maxTokens(),
                saved.outputDirectory(), saved.modelOrigin(), "different-embedding", saved.embeddingDimension());

        var state = controller.state();
        assertTrue(state.configured());
        assertTrue(state.activeTasks());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.save(candidate))
                .getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.shutdown(true))
                .getStatusCode().value());
        assertEquals(204, controller.shutdown(true).getStatusCode().value());
        assertEquals(saved, store.get());
    }
}
