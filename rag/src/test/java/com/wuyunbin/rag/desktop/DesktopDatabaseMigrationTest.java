package com.wuyunbin.rag.desktop;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DesktopDatabaseMigrationTest {
    private static final DesktopDatabaseMigration.Applied V8_LEGACY =
            new DesktopDatabaseMigration.Applied("V8__desktop_index_connection.sql", 1, true);
    private static final DesktopDatabaseMigration.Applied V9_LEGACY =
            new DesktopDatabaseMigration.Applied("V9__report_generation_snapshot.sql", 2, true);
    private static final DesktopDatabaseMigration.Applied V8_MAIN =
            new DesktopDatabaseMigration.Applied("V8__ocr_pdf_imports.sql", 3, true);
    private static final DesktopDatabaseMigration.Applied V9_MAIN =
            new DesktopDatabaseMigration.Applied("V9__ocr_index_publication.sql", 4, true);
    private static final DesktopDatabaseMigration.Applied V12 =
            new DesktopDatabaseMigration.Applied("V12__desktop_upgrade_compatibility.sql", 5, true);

    @Test
    void recognizesFreshMainAndBothStagesOfLegacy() {
        var checksums = Map.of("8", 1, "9", 2);
        assertEquals(DesktopDatabaseMigration.Lineage.MAIN, DesktopDatabaseMigration.classify(Map.of(), checksums));
        assertEquals(DesktopDatabaseMigration.Lineage.MAIN,
                DesktopDatabaseMigration.classify(Map.of("8", V8_MAIN, "9", V9_MAIN), checksums));
        assertEquals(DesktopDatabaseMigration.Lineage.LEGACY_PENDING,
                DesktopDatabaseMigration.classify(Map.of("8", V8_LEGACY), checksums));
        assertEquals(DesktopDatabaseMigration.Lineage.LEGACY_PENDING,
                DesktopDatabaseMigration.classify(Map.of("8", V8_LEGACY, "9", V9_LEGACY), checksums));
        assertEquals(DesktopDatabaseMigration.Lineage.LEGACY_UPGRADED,
                DesktopDatabaseMigration.classify(Map.of("8", V8_LEGACY, "9", V9_LEGACY, "12", V12), checksums));
    }

    @Test
    void rejectsMixedUnknownAndAlteredLegacyHistory() {
        var checksums = Map.of("8", 1, "9", 2);
        assertThrows(IllegalStateException.class,
                () -> DesktopDatabaseMigration.classify(Map.of("8", V8_LEGACY, "9", V9_MAIN), checksums));
        assertThrows(IllegalStateException.class,
                () -> DesktopDatabaseMigration.classify(Map.of("9", V9_LEGACY), checksums));
        var altered = new DesktopDatabaseMigration.Applied(V8_LEGACY.script(), 0, true);
        assertThrows(IllegalStateException.class,
                () -> DesktopDatabaseMigration.classify(Map.of("8", altered, "9", V9_LEGACY), checksums));
        var failed = new DesktopDatabaseMigration.Applied(V8_LEGACY.script(), 1, false);
        assertThrows(IllegalStateException.class,
                () -> DesktopDatabaseMigration.classify(Map.of("8", failed, "9", V9_LEGACY), checksums));
    }
}
