package com.wuyunbin.rag.service;

import com.wuyunbin.rag.cleaning.ChunkingProperties;
import com.wuyunbin.rag.cleaning.CleaningTextSplitter;
import com.wuyunbin.rag.dto.DocumentResponse;
import com.wuyunbin.rag.persistence.chunk.DocumentChunkJpaRepository;
import com.wuyunbin.rag.service.DocumentService.ImportDecision;
import com.wuyunbin.rag.service.storage.DocumentVectorIndex;
import com.wuyunbin.rag.service.storage.LocalDocumentStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.util.DigestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class DocumentServiceTest {

    @TempDir
    Path storageRoot;

    private CleaningTextSplitter cleaningTextSplitter;
    private VectorStore vectorStore;
    private DocumentVectorIndex vectorIndex;
    private ChunkingProperties chunkingProperties;
    private WordDocumentParser wordDocumentParser;
    private PdfDocumentParser pdfDocumentParser;
    private ExcelDocumentParser excelDocumentParser;
    private DocumentChunkJpaRepository chunkRepository;
    private ChunkTokenizer chunkTokenizer;
    private VectorCleanupJournal cleanupJournal;

    @BeforeEach
    void setUp() {
        cleaningTextSplitter = mock(CleaningTextSplitter.class);
        vectorStore = mock(VectorStore.class);
        vectorIndex = mock(DocumentVectorIndex.class);
        chunkingProperties = new ChunkingProperties();
        chunkingProperties.setPipelineVersion("legacy-v1");
        wordDocumentParser = mock(WordDocumentParser.class);
        pdfDocumentParser = mock(PdfDocumentParser.class);
        excelDocumentParser = mock(ExcelDocumentParser.class);
        chunkRepository = mock(DocumentChunkJpaRepository.class);
        chunkTokenizer = mock(ChunkTokenizer.class);
        cleanupJournal = mock(VectorCleanupJournal.class);
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void clearSynchronization() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    private DocumentService serviceWithCounts(long sameVersionCount, long anyVersionCount) {
        when(vectorIndex.hasChunks(anyString(), nullable(String.class))).thenAnswer(invocation ->
                (invocation.getArgument(1) == null ? anyVersionCount : sameVersionCount) > 0);
        when(vectorIndex.vectorIds(anyString())).thenReturn(List.of("previous-vector"));
        return service(new LocalDocumentStorage(storageRoot.toString()), cleanupJournal);
    }

    private DocumentService service(LocalDocumentStorage storage, VectorCleanupJournal journal) {
        return new DocumentService(cleaningTextSplitter, vectorStore, vectorIndex, chunkingProperties, wordDocumentParser,
                pdfDocumentParser, excelDocumentParser, storage, chunkRepository, chunkTokenizer, journal, null, null);
    }

    private MockMultipartFile txtFile() {
        return new MockMultipartFile("file", "doc.txt", "text/plain",
                "正文内容，足够判定非空。".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void forcedReindexUsesStoredBytesEvenForCurrentVersion() throws Exception {
        var source = txtFile();
        var stored = new LocalDocumentStorage(storageRoot.toString());
        String id = DigestUtils.md5DigestAsHex(source.getBytes());
        stored.save(id, source.getOriginalFilename(), source.getBytes());
        DocumentService service = service(stored, cleanupJournal);
        when(vectorIndex.hasChunks(eq(id), nullable(String.class))).thenReturn(true);
        when(vectorIndex.vectorIds(id)).thenReturn(List.of("previous-vector"));
        when(cleaningTextSplitter.apply(anyList())).thenReturn(List.of(new Document("replacement")));
        var response = service.reindex(id, null);
        assertEquals(1, response.chunkCount());
        assertFalse(response.duplicated());
        verify(vectorStore).add(anyList());
    }

    @Test
    void malformedReplacementPreservesBothIndexes() throws Exception {
        var invalid = new MockMultipartFile("file", "invalid.pdf", "application/pdf", new byte[]{1, 2});
        DocumentService service = serviceWithCounts(1, 1);
        when(pdfDocumentParser.parsePages(any())).thenThrow(new IOException("malformed"));
        String id = DigestUtils.md5DigestAsHex(invalid.getBytes());
        assertThrows(RuntimeException.class, () -> service.reindex(id, invalid));
        verify(vectorIndex, never()).deleteDocument(anyString());
        verify(chunkRepository, never()).deleteByDocMd5(anyString());
    }

    @Test
    void sameMd5SameVersionSkips() {
        DocumentService service = serviceWithCounts(1, 1);
        assertEquals(ImportDecision.SKIP_CURRENT, service.resolveImportDecision("md5", "legacy-v1"));
    }

    @Test
    void sameMd5DifferentVersionRebuilds() {
        DocumentService service = serviceWithCounts(0, 1);
        assertEquals(ImportDecision.REBUILD_NEW_VERSION, service.resolveImportDecision("md5", "legacy-v2"));
    }

    @Test
    void unknownMd5ImportsAsNewDocument() {
        DocumentService service = serviceWithCounts(0, 0);
        assertEquals(ImportDecision.NEW_DOCUMENT, service.resolveImportDecision("md5", "legacy-v1"));
    }

    @Test
    void rebuildWritesNewVersionThenDeletesOld() {
        DocumentService service = serviceWithCounts(0, 1);
        when(cleaningTextSplitter.apply(anyList()))
                .thenReturn(List.of(new Document("块一", Map.of()), new Document("块二", Map.of())));

        DocumentResponse response = service.importTxt(txtFile());

        assertEquals(2, response.chunkCount());
        assertFalse(response.duplicated());
        verify(vectorStore).add(anyList());
        verify(cleanupJournal).prepare(anyString(), anyList(), eq(List.of("previous-vector")));
        verify(cleanupJournal, never()).clean(any());
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        verify(cleanupJournal).clean(any());
    }

    @Test
    void nativeReindexReplacesVectorsInsideTheCurrentTransactionWithoutTheMilvusJournal() throws Exception {
        var replacement = new Document("replacement");
        var source = txtFile();
        String id = DigestUtils.md5DigestAsHex(source.getBytes());
        var service = service(new LocalDocumentStorage(storageRoot.toString()), null);
        when(vectorIndex.hasChunks(eq(id), isNull())).thenReturn(true);
        when(vectorIndex.vectorIds(id)).thenReturn(List.of("previous-vector"));
        when(cleaningTextSplitter.apply(anyList())).thenReturn(List.of(replacement));

        assertEquals(1, service.reindex(id, source).chunkCount());

        var operations = inOrder(vectorStore);
        operations.verify(vectorStore).delete(List.of("previous-vector"));
        operations.verify(vectorStore).add(List.of(replacement));
        verifyNoInteractions(cleanupJournal);
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
    }

    @Test
    void cleanupFailureDoesNotTurnCommittedReindexIntoFailure() {
        DocumentService service = serviceWithCounts(0, 1);
        UUID batch = UUID.randomUUID();
        when(cleaningTextSplitter.apply(anyList())).thenReturn(List.of(new Document("replacement")));
        when(cleanupJournal.prepare(anyString(), anyList(), eq(List.of("previous-vector")))).thenReturn(batch);
        doThrow(new IllegalStateException("cleanup unavailable")).when(cleanupJournal).clean(batch);

        DocumentResponse response = service.importTxt(txtFile());
        assertDoesNotThrow(() -> TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit));

        assertEquals(1, response.chunkCount());
        assertFalse(response.duplicated());
        verify(cleanupJournal).clean(batch);
    }

    @Test
    void importingPdfWithThePreviousPageIndexVersionRebuildsIt() throws Exception {
        DocumentService service = serviceWithCounts(0, 1);
        when(vectorIndex.hasChunks(anyString(), nullable(String.class))).thenAnswer(call -> {
            String version = call.getArgument(1);
            return version == null || version.equals("legacy-v1-pdf2");
        });
        when(pdfDocumentParser.parsePages(any())).thenReturn(List.of(new PdfDocumentParser.PdfPage(1, "PDF body")));
        when(cleaningTextSplitter.splitPages(anyList(), anyString())).thenReturn(List.of(new Document("replacement")));
        var pdf = new MockMultipartFile("file", "doc.pdf", "application/pdf", new byte[]{1, 2});

        var response = service.importPdf(pdf);

        assertFalse(response.duplicated());
        assertEquals(1, response.chunkCount());
        verify(cleaningTextSplitter).splitPages(anyList(), eq("legacy-v1-pdf3"));
        verify(cleanupJournal).prepare(anyString(), anyList(), eq(List.of("previous-vector")));
    }

    @Test
    void postgresWriteFailurePreservesPreviousVectors() {
        DocumentService service = serviceWithCounts(0, 1);
        when(cleaningTextSplitter.apply(anyList())).thenReturn(List.of(new Document("replacement")));
        when(chunkRepository.saveAllAndFlush(anyList())).thenThrow(new IllegalStateException("database unavailable"));
        assertThrows(IllegalStateException.class, () -> service.importTxt(txtFile()));
        verifyNoInteractions(vectorStore);
    }

    @Test
    void partialVectorWriteOnlyCleansUpTheAttemptedBatch() {
        DocumentService service = serviceWithCounts(0, 1);
        var replacement = new Document("replacement");
        when(cleaningTextSplitter.apply(anyList())).thenReturn(List.of(replacement));
        UUID batch = UUID.randomUUID();
        when(cleanupJournal.prepare(anyString(), eq(List.of(replacement.getId())), eq(List.of("previous-vector")))).thenReturn(batch);
        doThrow(new IllegalStateException("vector write failed")).when(vectorStore).add(anyList());
        doThrow(new IllegalStateException("cleanup unavailable")).when(cleanupJournal).clean(batch);
        assertThrows(IllegalStateException.class, () -> service.importTxt(txtFile()));
        assertDoesNotThrow(() -> TransactionSynchronizationManager.getSynchronizations().forEach(
                synchronization -> synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK)));
        verify(cleanupJournal).clean(batch);
    }

    @Test
    void duplicateSkipsVectorStoreAdd() {
        DocumentService service = serviceWithCounts(1, 1);

        DocumentResponse response = service.importTxt(txtFile());

        assertEquals(0, response.chunkCount());
        assertTrue(response.duplicated());
        verify(vectorStore, never()).add(anyList());
        verify(cleaningTextSplitter, never()).apply(anyList());
    }

    @Test
    void newDocumentImportsWithoutDelete() {
        DocumentService service = serviceWithCounts(0, 0);
        when(cleaningTextSplitter.apply(anyList())).thenReturn(List.of(new Document("块", Map.of())));

        DocumentResponse response = service.importTxt(txtFile());

        assertEquals(1, response.chunkCount());
        assertFalse(response.duplicated());
        verify(vectorStore).add(anyList());
        verify(vectorIndex, never()).deleteDocument(anyString());
    }
}
