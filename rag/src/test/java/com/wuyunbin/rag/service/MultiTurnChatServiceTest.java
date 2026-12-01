package com.wuyunbin.rag.service;

import com.wuyunbin.rag.dto.MultiTurnChatRequest;
import com.wuyunbin.rag.dto.StreamChunk;
import com.wuyunbin.rag.retrieval.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MultiTurnChatServiceTest {
    @Test
    void firstTurnWithRetrievalFailureStillReturnsTheConversationForFollowUp() {
        var chat = mock(ChatClient.class);
        var prompt = mock(ChatClient.ChatClientRequestSpec.class);
        var reply = mock(ChatClient.StreamResponseSpec.class);
        when(chat.prompt()).thenReturn(prompt);
        when(prompt.messages(anyList())).thenReturn(prompt);
        when(prompt.stream()).thenReturn(reply);
        when(reply.content()).thenReturn(Flux.just("回复"));

        var memory = mock(ConversationMemoryService.class);
        when(memory.resolveId(null)).thenReturn("new-conversation");
        when(memory.resolveId("new-conversation")).thenReturn("new-conversation");
        var catalog = mock(ConversationCatalogService.class);
        var retrieval = mock(RagRetriever.class);
        when(retrieval.retrieve(eq("第一问"), anyInt(), anyDouble())).thenThrow(new IllegalStateException("offline"));
        var service = new MultiTurnChatService(chat, memory, catalog, retrieval,
                mock(RetrievalLogWriter.class), new RetrievalLogProperties());

        var first = service.streamChat(new MultiTurnChatRequest(null, "第一问", true, 3, 0.4)).collectList().block();
        assertEquals(List.of(new StreamChunk("conversation", "new-conversation"), new StreamChunk("rag", "false"),
                new StreamChunk("content", "回复")), first);
        var followUp = service.streamChat(new MultiTurnChatRequest(first.getFirst().data(), "追问", true, 3, 0.4))
                .collectList().block();
        assertEquals(first.getFirst(), followUp.getFirst());
        verify(catalog).recordMessage("new-conversation", "追问");
    }
}
