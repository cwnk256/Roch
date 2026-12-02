package com.wuyunbin.rag.service.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuyunbin.rag.dto.PageResult;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.ColumnMapRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Repository
@Profile("desktop & native-desktop")
public class PgVectorDocumentIndex implements PagedDocumentIndex {
    public static final String TABLE = "roch_document_vectors";

    // Keep this predicate in sync with OcrIndexPublication.visible, including unmarked legacy OCR versions.
    private static final String PUBLISHED_VECTORS = """
            FROM public.roch_document_vectors v
            LEFT JOIN ocr_index_publication publication ON publication.document_id = v.metadata->>'doc_md5'
            WHERE ((publication.active_generation IS NOT NULL
                    AND v.metadata->>'ocr_generation' = publication.active_generation::text)
                OR (publication.active_generation IS NULL AND v.metadata->>'ocr_generation' IS NULL
                    AND COALESCE(v.metadata->>'chunk_pipeline_version', '') !~ '^o1[0-9a-f]{30}$'))
            """;
    private static final TypeReference<Map<String, Object>> METADATA_TYPE = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public PgVectorDocumentIndex(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Override
    public boolean hasChunks(String documentId, String version) {
        String sql = "SELECT EXISTS (SELECT 1 FROM public.roch_document_vectors WHERE metadata ->> 'doc_md5' = ?";
        return Boolean.TRUE.equals(version == null
                ? jdbc.queryForObject(sql + ")", Boolean.class, documentId)
                : jdbc.queryForObject(sql + " AND metadata ->> 'chunk_pipeline_version' = ?)", Boolean.class,
                        documentId, version));
    }

    @Override
    public List<String> vectorIds(String documentId) {
        return jdbc.queryForList("""
                SELECT id::text FROM public.roch_document_vectors WHERE metadata ->> 'doc_md5' = ?
                """, String.class, documentId);
    }

    @Override
    public List<Map<String, Object>> metadata(String documentId, boolean includeContent) {
        String columns = includeContent ? "metadata, content" : "metadata";
        String query = "SELECT " + columns + " FROM public.roch_document_vectors WHERE metadata ->> 'doc_md5'";
        RowMapper<Map<String, Object>> rowMapper = (row, rowNumber) -> metadataRow(row, includeContent);
        return documentId == null ? jdbc.query(query + " <> ''", rowMapper)
                : jdbc.query(query + " = ?", rowMapper, documentId);
    }

    private Map<String, Object> metadataRow(ResultSet row, boolean includeContent) throws SQLException {
        try {
            var metadata = mapper.readValue(row.getString("metadata"), METADATA_TYPE);
            if (includeContent) metadata.put("content", row.getString("content"));
            return metadata;
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法读取向量切片的元数据。", exception);
        }
    }

    @Override
    public PageResult<Map<String, Object>> documentPage(String keyword, String fileType, Pageable page) {
        var parameters = new ArrayList<Object>();
        String filters = " AND v.metadata->>'doc_md5' <> '' "
                + substringFilter("file_name", keyword, parameters);
        if (fileType != null) {
            filters += " AND lower(v.metadata->>'file_name') LIKE ('%.' || lower(?)) ";
            parameters.add(fileType);
        }
        // Count matching chunks before choosing the documents. Only their metadata is needed for the summaries.
        String sql = """
                WITH matching AS NOT MATERIALIZED (
                    SELECT v.id, v.metadata, v.metadata->>'doc_md5' AS doc_md5
                """ + PUBLISHED_VECTORS + filters + """
                ), documents AS (
                    SELECT doc_md5, count(*) AS chunk_count FROM matching GROUP BY doc_md5
                ), page AS (
                    SELECT * FROM documents ORDER BY doc_md5 COLLATE "C" LIMIT ? OFFSET ?
                )
                SELECT totals.total, page.doc_md5 AS page_key, page.doc_md5, page.chunk_count, summary.*
                FROM (SELECT count(*) AS total FROM documents) totals
                LEFT JOIN page ON true
                LEFT JOIN LATERAL (
                    SELECT (array_agg(metadata->>'file_name' ORDER BY id))[1] AS file_name,
                           (array_agg(metadata->>'chunk_pipeline_version' ORDER BY id))[1] AS chunk_pipeline_version,
                           (array_agg(metadata->>'file_size' ORDER BY id)
                               FILTER (WHERE metadata->>'file_size' ~ '^[+-]?[0-9]+$'
                                       AND pg_input_is_valid(metadata->>'file_size', 'bigint')))[1] AS file_size,
                           (array_agg(metadata->>'created_at' ORDER BY id)
                               FILTER (WHERE metadata->>'created_at' ~
                                   '^[+-]?[0-9]{4,9}-[0-9]{2}-[0-9]{2}[Tt ]([01][0-9]|2[0-3]):[0-5][0-9](:[0-5][0-9]([.][0-9]{0,9})?)?$'
                                   AND pg_input_is_valid(metadata->>'created_at', 'timestamp')))[1] AS created_at
                    FROM matching WHERE doc_md5 = page.doc_md5
                ) summary ON true
                ORDER BY page.doc_md5 COLLATE "C"
                """;
        return readPage(sql, parameters, page, new ColumnMapRowMapper());
    }

    @Override
    public PageResult<Map<String, Object>> chunkPage(String documentId, String section, Pageable page) {
        var parameters = new ArrayList<Object>();
        parameters.add(documentId);
        String filters = " AND v.metadata->>'doc_md5' = ? " + substringFilter("section_path", section, parameters);
        // The count and window share an MVCC snapshot. The join to the body runs after selecting physical IDs.
        String sql = """
                WITH matching AS (
                    SELECT v.id, v.metadata->>'chunk_id' AS chunk_id,
                           CASE WHEN jsonb_typeof(v.metadata->'chunk_index') = 'number'
                                THEN trunc((v.metadata->>'chunk_index')::numeric)
                                WHEN v.metadata->>'chunk_index' ~ '^[+-]?[0-9]+$'
                                     AND pg_input_is_valid(v.metadata->>'chunk_index', 'integer')
                                THEN (v.metadata->>'chunk_index')::integer ELSE 0 END AS chunk_index
                """ + PUBLISHED_VECTORS + filters + """
                ), page AS (
                    SELECT * FROM matching ORDER BY chunk_index, chunk_id COLLATE "C" NULLS FIRST, id LIMIT ? OFFSET ?
                )
                SELECT totals.total, page.id AS page_key, v.metadata, v.content
                FROM (SELECT count(*) AS total FROM matching) totals
                LEFT JOIN page ON true
                LEFT JOIN public.roch_document_vectors v ON v.id = page.id
                ORDER BY page.chunk_index, page.chunk_id COLLATE "C" NULLS FIRST, page.id
                """;
        return readPage(sql, parameters, page, (row, number) -> metadataRow(row, true));
    }

    // strpos treats '%' and '_' literally, as does Java's String.contains. The native cluster uses locale C.
    private static String substringFilter(String field, String keyword, List<Object> parameters) {
        if (keyword == null || keyword.isBlank()) return "";
        parameters.add(keyword);
        return " AND strpos(lower((v.metadata->>'" + field + "') COLLATE pg_catalog.pg_c_utf8),"
                + " lower(? COLLATE pg_catalog.pg_c_utf8)) > 0 ";
    }

    private PageResult<Map<String, Object>> readPage(String sql, List<Object> parameters, Pageable page,
                                                     RowMapper<Map<String, Object>> rowMapper) {
        parameters.add(page.getPageSize());
        parameters.add(page.getOffset());
        return jdbc.query(sql, rows -> {
            var content = new ArrayList<Map<String, Object>>();
            long total = 0;
            while (rows.next()) {
                total = rows.getLong("total");
                if (rows.getObject("page_key") != null) content.add(rowMapper.mapRow(rows, content.size()));
            }
            return new PageResult<>(content, page.getPageNumber(), page.getPageSize(), total);
        }, parameters.toArray());
    }

    @Override
    public void deleteDocument(String documentId) {
        jdbc.update("DELETE FROM public.roch_document_vectors WHERE metadata ->> 'doc_md5' = ?", documentId);
    }
}
