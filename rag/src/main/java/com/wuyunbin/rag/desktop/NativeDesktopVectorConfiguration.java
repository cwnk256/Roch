package com.wuyunbin.rag.desktop;

import com.wuyunbin.rag.service.storage.PgVectorDocumentIndex;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@Profile("desktop & native-desktop")
class NativeDesktopVectorConfiguration {
    private static final int MAX_HNSW_DIMENSIONS = 2000;
    private static final int MAX_DIMENSIONS = 16000;

    @Bean
    VectorStore nativeVectorStore(JdbcTemplate jdbc, EmbeddingModel embeddingModel, DesktopSettingsStore settings) {
        return PgVectorStore.builder(jdbc, embeddingModel)
                .vectorTableName(PgVectorDocumentIndex.TABLE)
                .dimensions(settings.activeConnection().embeddingDimension())
                .distanceType(PgVectorStore.PgDistanceType.COSINE_DISTANCE)
                .initializeSchema(false)
                .build();
    }

    static void validateDimensions(int dimensions) {
        if (dimensions < 1 || dimensions > MAX_DIMENSIONS) {
            throw new IllegalArgumentException("原生 Windows 版支持 1 至 16000 维的嵌入模型。请选择兼容的嵌入模型。");
        }
    }

    // Caller keeps the table lock and the embedding connection binding in the same transaction.
    static void ensureVectorDimension(JdbcTemplate jdbc, int dimensions) {
        validateDimensions(dimensions);
        jdbc.execute("LOCK TABLE public.roch_document_vectors IN ACCESS EXCLUSIVE MODE");
        int currentDimensions = jdbc.queryForObject("""
                SELECT atttypmod FROM pg_catalog.pg_attribute
                WHERE attrelid = 'public.roch_document_vectors'::regclass AND attname = 'embedding'
                """, Integer.class);
        if (currentDimensions != dimensions) {
            if (hasVectors(jdbc)) {
                throw new IllegalStateException("现有向量维度与当前嵌入配置不一致，请恢复上一次有效配置。");
            }
            jdbc.execute("DROP INDEX IF EXISTS public.roch_document_vectors_hnsw");
            jdbc.execute("ALTER TABLE public.roch_document_vectors ALTER COLUMN embedding TYPE vector(" + dimensions + ")");
        }
        if (dimensions <= MAX_HNSW_DIMENSIONS) {
            jdbc.execute("""
                    CREATE INDEX IF NOT EXISTS roch_document_vectors_hnsw
                    ON public.roch_document_vectors USING hnsw (embedding vector_cosine_ops)
                    """);
        }
    }

    static boolean hasVectors(JdbcTemplate jdbc) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM public.roch_document_vectors)", Boolean.class));
    }
}
