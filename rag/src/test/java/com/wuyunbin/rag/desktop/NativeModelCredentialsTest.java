package com.wuyunbin.rag.desktop;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class NativeModelCredentialsTest {
    @Test
    void tokenIsSentOnlyToItsNormalizedOriginAndCanBeRemoved() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var captured = new AtomicReference<String>();
        server.createContext("/api/v1/models", request -> {
            try (request) {
                captured.set(request.getRequestHeaders().getFirst("Authorization"));
                byte[] response = "{\"models\":[]}".getBytes(StandardCharsets.UTF_8);
                request.sendResponseHeaders(200, response.length);
                request.getResponseBody().write(response);
            }
        });
        server.start();
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        var credentials = new NativeModelCredentials();
        var studio = new LmStudioClient(new ObjectMapper());
        try {
            credentials.update(new NativeModelCredentials.Credential(origin.replace("127.0.0.1", "localhost"), "fixture-token"));
            assertEquals("fixture-token", NativeModelCredentials.apiKey(origin));
            assertNull(NativeModelCredentials.token("http://127.0.0.1:1"));
            assertTrue(studio.models(origin).isEmpty());
            assertEquals("Bearer fixture-token", captured.get());
            assertThrows(IllegalArgumentException.class, () -> credentials.update(
                    new NativeModelCredentials.Credential(origin, "not\na-token")));
            credentials.update(new NativeModelCredentials.Credential(origin, ""));
            assertTrue(studio.models(origin).isEmpty());
            assertNull(captured.get());
        } finally {
            credentials.update(new NativeModelCredentials.Credential(origin, ""));
            server.stop(0);
        }
    }
}
