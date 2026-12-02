package com.wuyunbin.rag.service.task;

import com.wuyunbin.rag.dto.RetrievedChunk;
import com.wuyunbin.rag.retrieval.RetrievalLogProperties;
import com.wuyunbin.rag.service.generation.ClaimVerifier;
import com.wuyunbin.rag.service.generation.model.Claim;
import com.wuyunbin.rag.service.generation.model.GeneratedSection;
import com.wuyunbin.rag.service.generation.model.SourceStatus;
import com.wuyunbin.rag.service.generation.model.SupportStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.concurrent.TimeUnit;

/** 仅记录检索身份与耗时，证据正文留在原报告中。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskEvidenceLog {
    private static final org.slf4j.Logger AUDIT = LoggerFactory.getLogger("rag.retrieval");
    private final JsonMapper mapper;
    private final RetrievalLogProperties properties;

    public void event(String taskId, int section, int batch, String phase, String outcome,
                      int candidateCount, List<RetrievedChunk> selected, long startNanos) {
        if (!properties.isLogEnabled()) return;
        write(taskId, section, batch, null, phase, outcome, candidateCount, passages(selected, null), startNanos);
    }

    public void questionChunks(String taskId, int section, int question, String phase,
                               List<RetrievedChunk> chunks, long startNanos) {
        if (!properties.isLogEnabled()) return;
        write(taskId, section, question, question, phase, chunks.isEmpty() ? "empty" : "available",
                chunks.size(), passages(chunks, question), startNanos);
    }

    public void questionEvidence(String taskId, int section, int question, GeneratedSection result, long startNanos) {
        if (!properties.isLogEnabled()) return;
        var supported = result.claims().stream().filter(claim -> claim.supportStatus() == SupportStatus.SUPPORTED)
                .map(Claim::evidenceIds).flatMap(List::stream).collect(java.util.stream.Collectors.toSet());
        var passages = result.evidences().stream().filter(evidence -> evidence.sourceStatus() == SourceStatus.MATCHED
                        && supported.contains(evidence.evidenceId()))
                .map(evidence -> new Passage(evidence.chunkId(), evidence.documentId(), evidence.pageStart(), evidence.pageEnd(),
                        evidence.quote().length(), null, question, evidence.evidenceId())).toList();
        write(taskId, section, question, question, "evidence", passages.isEmpty() ? "empty" : "verified",
                passages.size(), passages, startNanos);
    }

    private static List<Passage> passages(List<RetrievedChunk> chunks, Integer question) {
        return chunks.stream().map(chunk -> new Passage(chunk.chunkId(), chunk.documentId(),
                chunk.pageStart(), chunk.pageEnd(), chunk.content().length(), null, question, null)).toList();
    }

    public void anchors(String taskId, int section, int batch, List<ClaimVerifier.AnchorSpan> spans, long startNanos) {
        if (!properties.isLogEnabled()) return;
        var passages = spans.stream().map(span -> new Passage(span.chunkId(), span.documentId(),
                span.pageStart(), span.pageEnd(), span.characters(), span.start(), span.question(), null)).toList();
        write(taskId, section, batch, null, "anchors", spans.isEmpty() ? "empty" : "available", spans.size(), passages, startNanos);
    }

    private void write(String taskId, int section, int batch, Integer question, String phase, String outcome,
                       int candidateCount, List<Passage> passages, long startNanos) {
        try {
            AUDIT.info(mapper.writeValueAsString(new Event(taskId, section, batch, phase, outcome,
                    candidateCount, passages, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos), question)));
        } catch (RuntimeException ex) {
            log.warn("文档任务检索日志写入失败 taskId={}", taskId);
        }
    }

    private record Event(String taskId, int section, int batch, String phase, String outcome,
                         int candidateCount, List<Passage> selected, long elapsedMillis,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         Integer question) {}
    private record Passage(String chunkId, String documentId, Integer pageStart, Integer pageEnd, int characters,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           Integer start,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           Integer question,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           String evidenceId) {}
}
