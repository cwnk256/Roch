package com.wuyunbin.rag.service.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuyunbin.rag.controller.DocumentController;
import com.wuyunbin.rag.dto.ChunkView;
import com.wuyunbin.rag.dto.DocumentMetadata;
import com.wuyunbin.rag.dto.PageResult;
import com.wuyunbin.rag.service.DocumentService;
import com.wuyunbin.rag.service.ocr.OcrIndexPublication;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PgVectorDocumentPageIntegrationTest {
    @Test
    void returnsOnlyPublishedFilteredPagesAndReadsOnlyDeliveredBodies() throws Exception {
        String localUrl = System.getenv("ROCH_PAGING_TEST_JDBC_URL");
        if (localUrl != null) {
            verifyPages(localUrl, System.getenv("ROCH_PAGING_TEST_USER"), System.getenv("ROCH_PAGING_TEST_PASSWORD"));
            return;
        }
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "分页集成测试需要 PostgreSQL");
        try (var postgres = new PostgreSQLContainer<>("postgres:17-alpine")) {
            postgres.start();
            verifyPages(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        }
    }

    private void verifyPages(String jdbcUrl, String user, String password) throws Exception {
        try (var connection = DriverManager.getConnection(jdbcUrl, user, password)) {
            connection.setAutoCommit(false);
            try {
                var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                jdbc.execute("CREATE TABLE ocr_index_publication (document_id varchar(32) PRIMARY KEY, active_generation uuid, source_published boolean)");
                jdbc.execute("CREATE TABLE paging_fixture (id uuid PRIMARY KEY, metadata jsonb NOT NULL, body text NOT NULL)");
                // Accessing any body outside the requested window fails at the database boundary.
                jdbc.execute("""
                        CREATE VIEW public.roch_document_vectors AS SELECT id, metadata,
                        CASE WHEN metadata->>'chunk_id' <> 'chunk-b' THEN (1 / (length(body) - length(body)))::text
                             ELSE body END AS content FROM paging_fixture
                        """);
                var published = UUID.randomUUID();
                jdbc.update("INSERT INTO ocr_index_publication VALUES (?, ?, true)", "b", published);
                String ocrVersion = "o1" + "a".repeat(30);
                addRow(jdbc, "b", "Étude_100%.PDF", "chunk-z", "10", ocrVersion, published);
                addRow(jdbc, "b", "Étude_100%.PDF", "chunk-b", "2", ocrVersion, published);
                addRow(jdbc, "b", "Étude_100%.PDF", "chunk-a", "2", ocrVersion, published);
                addRow(jdbc, "b", "Étude_100%.PDF", "hidden-staged", "1", ocrVersion, UUID.randomUUID());
                addRow(jdbc, "b", "Étude_100%.PDF", "hidden-previous", "0", "v1", null);
                addRow(jdbc, "x", "Étude_100%.PDF", "hidden-unpublished", "1", ocrVersion, null);
                addRow(jdbc, "c", "Étude_100%.PDF", "legacy", null, "v1", null);
                addRow(jdbc, "a", "Étudex1007.PDF", "other", "invalid", "v1", null);

                var index = new PgVectorDocumentIndex(jdbc, new ObjectMapper());
                var publication = new OcrIndexPublication(new NamedParameterJdbcTemplate(jdbc));
                var service = new DocumentService(null, null, index, null, null, null, null, null, null, null, null, null, publication);
                var controller = new DocumentController(service, null, null, null, null, null);
                var filtered = controller.listDocuments(0, 1, "étUdE_100%", "pDf").getBody();
                var expected = new DocumentMetadata("b", "Étude_100%.PDF", "PDF", "b", 512L, 3,
                        ocrVersion, "READY", LocalDateTime.of(2024, 1, 2, 3, 4, 5));
                assertEquals(new PageResult<>(List.of(expected), 0, 1, 2), filtered);
                assertEquals("c", controller.listDocuments(1, 1, "étude_100%", "pdf").getBody().content().getFirst().documentId());
                assertEquals(new PageResult<>(List.of(), Integer.MAX_VALUE, 3, 3),
                        controller.listDocuments(Integer.MAX_VALUE, 3, null, null).getBody());
                assertEquals(new PageResult<>(List.of(), 0, 20, 0), controller.listDocuments(-1, 0, null, "other").getBody());

                var selected = assertDoesNotThrow(() -> controller.listChunks("b", 1, 1, "ÉTaPe_%").getBody());
                assertEquals(new PageResult<>(List.of(new ChunkView("chunk-b", "b", "Étude_100%.PDF", "full chunk-b",
                        6, 7, "étape_%", 2, 3, "table")), 1, 1, 3), selected);
                assertEquals(new PageResult<>(List.of(), 1000, 5, 3), controller.listChunks("b", 1000, 5, null).getBody());
                assertEquals(new PageResult<>(List.of(), 0, 20, 0), controller.listChunks("missing", -1, 0, null).getBody());
                assertEquals(new PageResult<>(List.of(), 0, 5, 0), controller.listChunks("b", 0, 5, "étapeX%").getBody());

                jdbc.execute("""
                        INSERT INTO paging_fixture VALUES
                        ('00000000-0000-0000-0000-000000000001',
                         '{"doc_md5":"d","file_name":"history.txt","chunk_id":"chunk-a","chunk_index":"1",
                           "file_size":" 42","created_at":"2024-01-02"}', 'a'),
                        ('00000000-0000-0000-0000-000000000002',
                         '{"doc_md5":"d","file_name":"history.txt","chunk_id":"chunk-b","chunk_index":2.8,
                           "file_size":542,"created_at":"2024-01-02T03:04:05"}', 'historical body'),
                        ('00000000-0000-0000-0000-000000000003',
                         '{"doc_md5":"d","file_name":"history.txt","chunk_id":"chunk-z","chunk_index":" 3"}', 'z')
                        """);
                var historical = controller.listDocuments(0, 1, "history", null).getBody().content().getFirst();
                assertEquals(542L, historical.fileSize());
                assertEquals(LocalDateTime.of(2024, 1, 2, 3, 4, 5), historical.createdAt());
                var last = (PageResult<?>) controller.listChunks("d", 2, 1, null).getBody();
                assertEquals("historical body", ((ChunkView) last.content().getFirst()).content());
            } finally {
                connection.rollback();
            }
        }
    }

    private static void addRow(JdbcTemplate jdbc, String document, String file, String chunkId, String index,
                               String version, UUID generation) {
        jdbc.update("""
                INSERT INTO paging_fixture VALUES (?, jsonb_build_object('doc_md5', ?::text, 'file_name', ?::text,
                    'chunk_id', ?::text, 'chunk_index', ?::text, 'chunk_pipeline_version', ?::text, 'ocr_generation', ?::text,
                    'section_path','étape_%','chunk_total',3,'page_start',6,'page_end',7,'block_type','table',
                    'file_size',512,'created_at','2024-01-02 03:04:05'), ?)
                """, UUID.randomUUID(), document, file, chunkId, index, version, generation, "full " + chunkId);
    }
}
