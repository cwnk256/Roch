package com.wuyunbin.rag.service;

import com.wuyunbin.rag.controller.DocumentController;
import com.wuyunbin.rag.dto.ChunkView;
import com.wuyunbin.rag.dto.PageResult;
import com.wuyunbin.rag.service.storage.DocumentVectorIndex;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DocumentPageTest {
    private final DocumentVectorIndex index = mock(DocumentVectorIndex.class);
    private final DocumentService service = new DocumentService(null, null, index, null, null, null, null,
            null, null, null, null, null, null);
    private final DocumentController documents = new DocumentController(service, null, null, null, null, null);

    @Test
    void pagesFallbackDocumentsInStableOrderAndHandlesLargeOffsets() {
        when(index.metadata(null, false)).thenReturn(List.of(
                Map.of("doc_md5", "p", "file_name", "Example.txt"),
                Map.of("doc_md5", "a", "file_name", "example.TXT")));
        var first = documents.listDocuments(-1, 1, "EXAMPLE", "txt").getBody();
        assertEquals("a", first.content().getFirst().documentId());
        assertEquals(2, first.total());
        assertEquals(new PageResult<>(List.of(), Integer.MAX_VALUE, 2, 2),
                documents.listDocuments(Integer.MAX_VALUE, 2, null, null).getBody());
    }

    @Test
    void ordersTiedChunkIndexesByStableChunkIdAndPreservesPreviewFields() {
        Map<String, Object> later = Map.of("chunk_index", 2, "chunk_id", "z", "section_path", "Head_%", "content", "last");
        Map<String, Object> earlier = Map.of("chunk_index", "2", "chunk_id", "a", "section_path", "Head_%", "content", "first");
        when(index.metadata("a", true)).thenReturn(List.of(later, earlier));
        assertEquals(new PageResult<>(List.of(ChunkView.from(earlier)), 0, 1, 2),
                documents.listChunks("a", -1, 1, "HEAD_%").getBody());
        assertEquals(new PageResult<>(List.of(), Integer.MAX_VALUE, 3, 2),
                documents.listChunks("a", Integer.MAX_VALUE, 3, null).getBody());
    }
}
