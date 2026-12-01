package com.wuyunbin.rag.service.ocr;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OcrEngineClientTest {
    @Test
    void restrictsDocumentImagesToLocalHttp() {
        for (String endpoint : List.of("http://127.0.0.1:18765", "http://localhost:18765/", "http://[::1]:18765")) {
            assertDoesNotThrow(() -> new OcrEngineClient(endpoint, 180, ""));
        }
        for (String endpoint : List.of("https://127.0.0.1:18765", "http://192.168.1.10:18765",
                "http://localhost.example.com:18765", "http://127.0.0.1@192.168.1.10:18765")) {
            assertThrows(IllegalArgumentException.class, () -> new OcrEngineClient(endpoint, 180, ""));
        }
    }

    @Test
    void suppliesTokenToBothNativeRoutesAndOmitsItForDocker() throws IOException {
        var authHeaders = new ArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getRequestBody().readAllBytes();
            String body = exchange.getRequestURI().getPath().equals("/health")
                    ? "{\"status\":\"ready\"}" : "{\"engineVersion\":\"fixture\",\"blocks\":[],\"tables\":[]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            String token = "A0".repeat(32);
            var nativeClient = new OcrEngineClient(endpoint, 180, token);
            nativeClient.requireReady();
            assertEquals("fixture", nativeClient.recognize(new byte[]{1}).engineVersion());
            new OcrEngineClient(endpoint, 180, "").requireReady();
            assertEquals(Arrays.asList("Bearer " + token, "Bearer " + token, null), authHeaders);
            assertThrows(IllegalArgumentException.class, () -> new OcrEngineClient(endpoint, 180, "invalid"));
        } finally {
            server.stop(0);
        }
    }
}
