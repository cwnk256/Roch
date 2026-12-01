package com.wuyunbin.rag.desktop;

import com.wuyunbin.rag.dto.DocumentTaskStatus;
import com.wuyunbin.rag.persistence.task.DocumentTaskJpaRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@Profile("desktop")
final class DesktopActivity {
    private final DocumentTaskJpaRepository tasks;
    private final JdbcTemplate jdbc;
    private final boolean ocrEnabled;
    private int activeWrites;
    private int activeIndexWrites;
    private boolean closing;

    DesktopActivity(DocumentTaskJpaRepository tasks, JdbcTemplate jdbc,
                    @Value("${rag.ocr.enabled:false}") boolean ocrEnabled) {
        this.tasks = tasks;
        this.jdbc = jdbc;
        this.ocrEnabled = ocrEnabled;
    }

    synchronized boolean beginWrite() {
        if (closing) return false;
        activeWrites++;
        return true;
    }

    synchronized void endWrite() {
        activeWrites--;
    }

    synchronized boolean beginIndexWrite(DesktopSettingsStore settings) {
        if (closing || !settings.configured() || settings.needsRestart()) return false;
        activeIndexWrites++;
        return true;
    }

    synchronized void endIndexWrite() {
        activeIndexWrites--;
    }

    synchronized boolean indexWritesActive() {
        return activeIndexWrites > 0 || ocrJobsActive();
    }

    synchronized boolean active() {
        return activeWrites > 0 || activeIndexWrites > 0 || activeTasks();
    }

    boolean activeTasks() {
        return tasks.existsByStatusIn(List.of(DocumentTaskStatus.PENDING, DocumentTaskStatus.RUNNING))
                || (ocrEnabled && ocrJobsActive());
    }

    boolean ocrJobsActive() {
        // Queued jobs can publish vectors after the initiating HTTP request ends.
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ocr_pdf_imports WHERE status IN ('QUEUED', 'RUNNING', 'INDEXING'))
                """, Boolean.class));
    }

    synchronized boolean prepareShutdown() {
        if (closing || active()) return false;
        closing = true;
        return true;
    }

    synchronized void cancelShutdown() {
        closing = false;
    }
}
