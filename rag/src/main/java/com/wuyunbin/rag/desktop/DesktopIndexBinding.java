package com.wuyunbin.rag.desktop;

import com.wuyunbin.rag.persistence.chunk.DocumentChunkJpaRepository;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Component;

@Component
@Profile("desktop")
final class DesktopIndexBinding implements SmartInitializingSingleton {
    private final JdbcTemplate jdbc;
    private final DesktopSettingsStore store;
    private final DocumentChunkJpaRepository chunks;
    private final DesktopActivity activity;
    private final TransactionTemplate transactions;
    private final boolean nativeDesktop;

    DesktopIndexBinding(JdbcTemplate jdbc, DesktopSettingsStore store, DocumentChunkJpaRepository chunks,
                        DesktopActivity activity, PlatformTransactionManager transactions, Environment environment) {
        this.jdbc = jdbc;
        this.store = store;
        this.chunks = chunks;
        this.activity = activity;
        this.transactions = new TransactionTemplate(transactions);
        this.nativeDesktop = environment.matchesProfiles("native-desktop");
    }

    boolean locked() {
        return chunks.count() != 0 || (nativeDesktop && NativeDesktopVectorConfiguration.hasVectors(jdbc))
                || activity.ocrJobsActive() || Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM document_vector_cleanup)", Boolean.class));
    }

    @Override
    public void afterSingletonsInstantiated() {
        transactions.executeWithoutResult(status -> bindActiveConnection());
    }

    private void bindActiveConnection() {
        var connection = store.activeConnection();
        String collection = nativeDesktop ? "pgvector_" + connection.collectionName() : connection.collectionName();
        var existing = jdbc.queryForList("SELECT collection_name FROM desktop_index_connection WHERE singleton_id = 1",
                String.class);
        if (locked() && (existing.isEmpty() || !existing.getFirst().equals(collection))) {
            throw new IllegalStateException("现有索引与新的嵌入模型配置不一致。请恢复上一次连接配置后重试。");
        }
        if (nativeDesktop) NativeDesktopVectorConfiguration.ensureVectorDimension(jdbc, connection.embeddingDimension());
        jdbc.update("""
                INSERT INTO desktop_index_connection (singleton_id, collection_name) VALUES (1, ?)
                ON CONFLICT (singleton_id) DO UPDATE SET collection_name = EXCLUDED.collection_name
                """, collection);
    }
}
