package com.wuyunbin.rag.service.storage;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import io.milvus.client.MilvusServiceClient;
import io.milvus.common.clientenum.ConsistencyLevelEnum;
import io.milvus.grpc.MutationResult;
import io.milvus.grpc.QueryResults;
import io.milvus.orm.iterator.QueryIterator;
import io.milvus.param.R;
import io.milvus.param.dml.DeleteParam;
import io.milvus.param.dml.QueryIteratorParam;
import io.milvus.param.dml.QueryParam;
import io.milvus.response.QueryResultsWrapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Repository
@Profile("!native-desktop")
public class MilvusDocumentIndex implements DocumentVectorIndex {
    private static final Gson GSON = new Gson();
    private final MilvusServiceClient client;
    private final String database;
    private final String collection;

    public MilvusDocumentIndex(MilvusServiceClient client,
                               @Value("${spring.ai.vectorstore.milvus.databaseName:default}") String database,
                               @Value("${spring.ai.vectorstore.milvus.collectionName:rag_docs}") String collection) {
        this.client = client;
        this.database = database;
        this.collection = collection;
    }

    @Override
    public boolean hasChunks(String documentId, String version) {
        String filter = documentFilter(documentId);
        if (version != null) {
            filter += " and metadata[\"chunk_pipeline_version\"] == " + new JsonPrimitive(version);
        }
        var query = QueryParam.newBuilder().withDatabaseName(database).withCollectionName(collection)
                .withConsistencyLevel(ConsistencyLevelEnum.STRONG)
                .withExpr(filter).addOutField("doc_id").withLimit(1L).build();
        R<QueryResults> response = client.query(query);
        if (response.getStatus() != R.Status.Success.getCode()) {
            throw new IllegalStateException("Milvus 查询失败: " + response.getMessage());
        }
        return new QueryResultsWrapper(response.getData()).getRowCount() > 0;
    }

    @Override
    public List<String> vectorIds(String documentId) {
        return scanRows(documentFilter(documentId), List.of("doc_id")).stream()
                .map(row -> row.get("doc_id").toString()).toList();
    }

    @Override
    public List<Map<String, Object>> metadata(String documentId, boolean includeContent) {
        String filter = documentId == null ? "metadata[\"doc_md5\"] != \"\"" : documentFilter(documentId);
        var fields = includeContent ? List.of("metadata", "content") : List.of("metadata");
        return scanRows(filter, fields).stream().map(row -> {
            Map<String, Object> typed = new HashMap<>(metadataMap(row.get("metadata")));
            if (includeContent && row.get("content") != null) {
                typed.put("content", row.get("content").toString());
            }
            return typed;
        }).toList();
    }

    @Override
    public void deleteDocument(String documentId) {
        R<MutationResult> response = client.delete(DeleteParam.newBuilder()
                .withDatabaseName(database).withCollectionName(collection)
                .withExpr(documentFilter(documentId)).build());
        if (response.getStatus() != R.Status.Success.getCode()) {
            throw new IllegalStateException("删除文档失败: " + response.getMessage());
        }
    }

    private List<QueryResultsWrapper.RowRecord> scanRows(String filter, List<String> fields) {
        var parameters = QueryIteratorParam.newBuilder()
                .withDatabaseName(database).withCollectionName(collection)
                .withExpr(filter).withOutFields(fields)
                .withConsistencyLevel(ConsistencyLevelEnum.STRONG).withBatchSize(1000L).build();
        R<QueryIterator> response = client.queryIterator(parameters);
        if (response.getStatus() != R.Status.Success.getCode()) {
            throw new IllegalStateException("读取向量记录失败: " + response.getMessage());
        }
        QueryIterator iterator = response.getData();
        List<QueryResultsWrapper.RowRecord> rows = new ArrayList<>();
        try {
            for (var batch = iterator.next(); !batch.isEmpty(); batch = iterator.next()) {
                rows.addAll(batch);
            }
            return rows;
        } finally {
            iterator.close();
        }
    }

    private static String documentFilter(String documentId) {
        return "metadata[\"doc_md5\"] == " + new JsonPrimitive(documentId);
    }

    static Map<String, Object> metadataMap(Object metadata) {
        if (metadata instanceof Map<?, ?> map) {
            Map<String, Object> result = new HashMap<>();
            map.forEach((key, value) -> result.put(String.valueOf(key), value));
            return result;
        }
        if (metadata instanceof JsonObject json) {
            return GSON.fromJson(json, new com.google.gson.reflect.TypeToken<Map<String, Object>>() {}.getType());
        }
        return Map.of();
    }
}
