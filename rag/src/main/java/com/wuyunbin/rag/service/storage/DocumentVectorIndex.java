package com.wuyunbin.rag.service.storage;

import java.util.List;
import java.util.Map;

/** Document operations not exposed by Spring AI's VectorStore interface. */
public interface DocumentVectorIndex {
    boolean hasChunks(String documentId, String version);

    List<String> vectorIds(String documentId);

    /** A null documentId selects metadata for every document. */
    List<Map<String, Object>> metadata(String documentId, boolean includeContent);

    void deleteDocument(String documentId);
}
