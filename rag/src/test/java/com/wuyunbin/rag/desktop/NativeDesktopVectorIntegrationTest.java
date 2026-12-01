package com.wuyunbin.rag.desktop;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuyunbin.rag.cleaning.CleaningProperties;
import com.wuyunbin.rag.cleaning.TextNormalizer;
import com.wuyunbin.rag.dto.RetrievalOptions;
import com.wuyunbin.rag.retrieval.MilvusChunkRetriever;
import com.wuyunbin.rag.service.ocr.OcrIndexPublication;
import com.wuyunbin.rag.service.storage.PgVectorDocumentIndex;
import com.wuyunbin.rag.testutil.FakeEmbeddingModel;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class NativeDesktopVectorIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"));

    @TempDir
    Path tempDir;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate transactions;

    @BeforeAll
    static void migrateNativeDatabase() {
        var datasource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(datasource);
        transactions = new TransactionTemplate(new JdbcTransactionManager(datasource));
        var config = Flyway.configure().dataSource(datasource).defaultSchema("public");
        DesktopDatabaseMigration.configure(config, null, false, true);
        assertEquals(13, config.load().migrate().migrationsExecuted);
    }

    @Test
    void retrievesOnlySelectedDocumentsAndCommitsVectorsAndOcrPublicationTogether() throws Exception {
        transactions.executeWithoutResult(status -> NativeDesktopVectorConfiguration.ensureVectorDimension(jdbc, 8));
        var index = new PgVectorDocumentIndex(jdbc, new ObjectMapper());
        var settingsFile = tempDir.resolve("settings.json");
        var initial = new DesktopSettingsStore(settingsFile, new ObjectMapper());
        var defaults = initial.get();
        initial.save(new DesktopSettings("local-test", null, null, null, defaults.outputDirectory(),
                defaults.modelOrigin(), defaults.embeddingModel(), 8));
        var store = new DesktopSettingsStore(settingsFile, new ObjectMapper());
        var vectors = new NativeDesktopVectorConfiguration().nativeVectorStore(jdbc, new FakeEmbeddingModel(), store);
        var publications = new OcrIndexPublication(new NamedParameterJdbcTemplate(jdbc));
        var selected = chunk("a", "stable-a");
        var other = chunk("b", "stable-b");
        var ocr = chunk("cccccccccccccccccccccccccccccccc", "stable-ocr");
        var ocrGeneration = publications.markVectors(List.of(ocr));

        transactions.executeWithoutResult(status -> {
            vectors.add(List.of(selected, other, ocr));
            publications.publish("cccccccccccccccccccccccccccccccc", ocrGeneration);
            status.setRollbackOnly();
        });
        assertFalse(index.hasChunks("a", null));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM ocr_index_publication", Integer.class));

        try {
            transactions.executeWithoutResult(status -> {
                vectors.add(List.of(selected, other, ocr));
                publications.publish("cccccccccccccccccccccccccccccccc", ocrGeneration);
            });
            assertTrue(index.hasChunks("a", "test"));
            assertFalse(index.hasChunks("a", "other"));
            assertEquals(List.of(selected.getId()), index.vectorIds("a"));
            var row = index.metadata("a", true).getFirst();
            assertEquals("stable-a", row.get("chunk_id"));
            assertEquals("设备巡检规范", row.get("content"));

            var cleaning = new CleaningProperties();
            cleaning.setEnabled(false);
            var retriever = new MilvusChunkRetriever(vectors, cleaning, new TextNormalizer(), publications);
            var filtered = retriever.search("设备巡检规范", new RetrievalOptions(3, 0.0,
                    Set.of("a", "cccccccccccccccccccccccccccccccc")));
            assertEquals(Set.of("a", "cccccccccccccccccccccccccccccccc"), filtered.stream()
                    .map(result -> result.documentId()).collect(java.util.stream.Collectors.toSet()));

            assertThrows(IllegalStateException.class,
                    () -> transactions.executeWithoutResult(status -> NativeDesktopVectorConfiguration.ensureVectorDimension(jdbc, 7)));
            transactions.executeWithoutResult(status -> {
                index.deleteDocument("a");
                status.setRollbackOnly();
            });
            assertTrue(index.hasChunks("a", null));
        } finally {
            index.deleteDocument("a");
            index.deleteDocument("b");
            index.deleteDocument("cccccccccccccccccccccccccccccccc");
            jdbc.update("DELETE FROM ocr_index_publication");
        }
    }

    @Test
    void switchesAnEmptyTableBetweenHnswAndExactSearchDimensions() {
        transactions.executeWithoutResult(status -> NativeDesktopVectorConfiguration.ensureVectorDimension(jdbc, 1024));
        assertEquals("vector(1024)", embeddingType());
        assertEquals("roch_document_vectors_hnsw", hnswIndex());

        transactions.executeWithoutResult(status -> NativeDesktopVectorConfiguration.ensureVectorDimension(jdbc, 3072));
        assertEquals("vector(3072)", embeddingType());
        assertNull(hnswIndex());
        transactions.executeWithoutResult(status -> {
            jdbc.update("""
                    INSERT INTO roch_document_vectors (id, content, metadata, embedding)
                    VALUES (gen_random_uuid(), 'wide vector', '{}'::jsonb, array_fill(1::real, ARRAY[3072])::vector)
                    """);
            assertEquals(0.0, jdbc.queryForObject("""
                    SELECT embedding <=> array_fill(1::real, ARRAY[3072])::vector FROM roch_document_vectors
                    """, Double.class));
            status.setRollbackOnly();
        });
        assertThrows(IllegalArgumentException.class,
                () -> transactions.executeWithoutResult(status -> NativeDesktopVectorConfiguration.ensureVectorDimension(jdbc, 16001)));
        assertEquals("vector(3072)", embeddingType());
    }

    private static String embeddingType() {
        return jdbc.queryForObject("""
                SELECT pg_catalog.format_type(atttypid, atttypmod)
                FROM pg_attribute WHERE attrelid = 'public.roch_document_vectors'::regclass AND attname = 'embedding'
                """, String.class);
    }

    private static String hnswIndex() {
        return jdbc.queryForObject("SELECT to_regclass('public.roch_document_vectors_hnsw')::text", String.class);
    }

    private static Document chunk(String docId, String chunkId) {
        return new Document("设备巡检规范", Map.of("doc_md5", docId, "chunk_id", chunkId,
                "chunk_pipeline_version", "test", "file_name", "巡检.txt", "chunk_index", 0));
    }
}
