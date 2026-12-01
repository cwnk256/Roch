package com.wuyunbin.rag.service.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

@Repository
@Profile("desktop & native-desktop")
public class PgVectorDocumentIndex implements DocumentVectorIndex {
    public static final String TABLE = "roch_document_vectors";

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
        RowMapper<Map<String, Object>> rowMapper = (row, rowNumber) -> {
            try {
                var metadata = mapper.readValue(row.getString("metadata"), new TypeReference<Map<String, Object>>() {});
                if (includeContent) {
                    metadata.put("content", row.getString("content"));
                }
                return metadata;
            } catch (JsonProcessingException exception) {
                throw new IllegalStateException("无法读取向量切片的元数据。", exception);
            }
        };
        return documentId == null ? jdbc.query(query + " <> ''", rowMapper)
                : jdbc.query(query + " = ?", rowMapper, documentId);
    }

    @Override
    public void deleteDocument(String documentId) {
        jdbc.update("DELETE FROM public.roch_document_vectors WHERE metadata ->> 'doc_md5' = ?", documentId);
    }
}
