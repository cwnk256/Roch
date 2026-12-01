package com.wuyunbin.rag.desktop;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class DesktopDatabaseMigrationIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @TempDir
    Path tempDir;

    @Test
    void emptyAndMainDatabasesUseCanonicalHistory() {
        var fresh = migration("fresh_desktop");
        DesktopDatabaseMigration.configure(fresh, null, false);
        assertEquals(12, fresh.load().migrate().migrationsExecuted);

        var oldMain = migration("old_main");
        oldMain.target("11").load().migrate();
        var upgrade = migration("old_main");
        DesktopDatabaseMigration.configure(upgrade, null, false);
        assertEquals(1, upgrade.load().migrate().migrationsExecuted);
        assertEquals("V8__ocr_pdf_imports.sql", jdbc().queryForObject(
                "SELECT script FROM old_main.flyway_schema_history WHERE version = '8'", String.class));
        assertEquals(1, jdbc().queryForObject(
                "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'old_main'"
                        + " AND table_name = 'document_tasks' AND column_name = 'generation_snapshot_json'",
                Integer.class));
    }

    @Test
    void oldDesktopRequiresConfirmationAndRetainsHistoricSettingsAndTasks() throws Exception {
        legacy("old_desktop", "9");
        var jdbc = jdbc();
        jdbc.update("INSERT INTO old_desktop.desktop_index_connection VALUES (1, 'old_collection')");
        String snapshot = "{\"model\":\"local-legacy\",\"outputDirectory\":\"D:/reports\"}";
        jdbc.update("""
                INSERT INTO old_desktop.document_tasks(task_id, type, instruction, status, created_at, generation_snapshot_json)
                VALUES ('legacy-task', 'SUMMARY', 'sample', 'COMPLETED', CURRENT_TIMESTAMP, ?)
                """, snapshot);

        Path marker = tempDir.resolve("needs-upgrade");
        assertThrows(IllegalStateException.class, () ->
                DesktopDatabaseMigration.configure(migration("old_desktop"), marker, false));
        assertEquals("legacy-desktop", Files.readString(marker));
        assertEquals(9, jdbc.queryForObject(
                "SELECT count(*) FROM old_desktop.flyway_schema_history WHERE version IS NOT NULL", Integer.class));

        var confirmed = migration("old_desktop");
        DesktopDatabaseMigration.configure(confirmed, marker, true);
        assertEquals(3, confirmed.load().migrate().migrationsExecuted);

        var restarted = migration("old_desktop");
        DesktopDatabaseMigration.configure(restarted, null, false);
        assertEquals(0, restarted.load().migrate().migrationsExecuted);
        assertEquals(snapshot, jdbc.queryForObject(
                "SELECT generation_snapshot_json FROM old_desktop.document_tasks WHERE task_id = 'legacy-task'",
                String.class));
        assertEquals("old_collection", jdbc.queryForObject(
                "SELECT collection_name FROM old_desktop.desktop_index_connection", String.class));
        assertEquals("V8__desktop_index_connection.sql", jdbc.queryForObject(
                "SELECT script FROM old_desktop.flyway_schema_history WHERE version = '8'", String.class));
        assertEquals(2, jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.tables WHERE table_schema = 'old_desktop'
                AND table_name IN ('ocr_pdf_imports', 'ocr_index_publication')
                """, Integer.class));
    }

    @Test
    void rejectsChangedOrUnknownHistoryWithoutApplyingPendingMigrations() {
        legacy("mixed_desktop", "9");
        jdbc().update("UPDATE mixed_desktop.flyway_schema_history SET checksum = 0 WHERE version = '9'");
        assertThrows(IllegalStateException.class, () ->
                DesktopDatabaseMigration.configure(migration("mixed_desktop"), null, true));

        migration("future_desktop").target("11").load().migrate();
        jdbc().update("""
                INSERT INTO future_desktop.flyway_schema_history
                    (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success)
                VALUES (99, '99', 'unknown', 'SQL', 'V99__unknown.sql', 0, 'test', 0, true)
                """);
        var future = migration("future_desktop");
        DesktopDatabaseMigration.configure(future, null, true);
        assertThrows(FlywayException.class, () -> future.load().migrate());
        assertEquals(0, jdbc().queryForObject(
                "SELECT count(*) FROM future_desktop.flyway_schema_history WHERE version = '12'", Integer.class));
    }

    @Test
    void nativeStorageRejectsAnExistingMilvusBindingWithoutChangingItsData() {
        var schema = "milvus_to_native";
        migration(schema).load().migrate();
        jdbc().update("INSERT INTO milvus_to_native.desktop_index_connection VALUES (1, 'existing_milvus')");

        var nativeConfig = migration(schema);
        DesktopDatabaseMigration.configure(nativeConfig, null, true, true);
        var failure = assertThrows(FlywayException.class, () -> nativeConfig.load().migrate());

        assertTrue(failure.getMessage().contains("requires a new dedicated Roch database"));
        assertEquals("existing_milvus", jdbc().queryForObject(
                "SELECT collection_name FROM milvus_to_native.desktop_index_connection", String.class));
        assertEquals(0, jdbc().queryForObject("""
                SELECT count(*) FROM milvus_to_native.flyway_schema_history WHERE version = '13'
                """, Integer.class));
    }

    private void legacy(String schema, String target) {
        migration(schema).locations("classpath:" + DesktopDatabaseMigration.SHARED_SCRIPTS,
                "classpath:" + DesktopDatabaseMigration.LEGACY_SCRIPTS).target(target).load().migrate();
    }

    private FluentConfiguration migration(String schema) {
        return Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .defaultSchema(schema);
    }

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    }
}
