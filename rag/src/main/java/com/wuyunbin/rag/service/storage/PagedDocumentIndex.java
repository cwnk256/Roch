package com.wuyunbin.rag.service.storage;

import com.wuyunbin.rag.dto.PageResult;
import org.springframework.data.domain.Pageable;

import java.util.Map;

/** Storage-side pages use the same published generations and metadata fields as the full index. */
public interface PagedDocumentIndex extends DocumentVectorIndex {
    PageResult<Map<String, Object>> documentPage(String keyword, String fileType, Pageable page);

    PageResult<Map<String, Object>> chunkPage(String documentId, String section, Pageable page);
}
