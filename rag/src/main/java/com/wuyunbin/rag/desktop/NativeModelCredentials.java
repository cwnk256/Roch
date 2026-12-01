package com.wuyunbin.rag.desktop;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@Profile("native-desktop")
final class NativeModelCredentials {
    private static final Map<String, String> TOKENS = initialTokens();

    record Credential(String modelOrigin, String token) {}

    @PostMapping("/api/desktop/settings/model-token")
    void update(@RequestBody Credential credential) {
        put(TOKENS, credential.modelOrigin(), credential.token());
    }

    static String token(String origin) {
        return TOKENS.get(DesktopSettings.normalizeOrigin(origin));
    }

    static String apiKey(String origin) {
        String token = token(origin);
        return token == null ? "lm-studio" : token;
    }

    static boolean enabled() {
        return System.getenv("ROCH_NATIVE_MODEL_TOKENS") != null;
    }

    private static Map<String, String> initialTokens() {
        Map<String, String> tokens = new ConcurrentHashMap<>();
        String serialized = System.getenv("ROCH_NATIVE_MODEL_TOKENS");
        if (serialized == null || serialized.isBlank()) return tokens;
        try {
            Map<String, String> input = new ObjectMapper().readValue(serialized, new TypeReference<>() {});
            input.forEach((origin, token) -> put(tokens, origin, token));
        } catch (IOException | IllegalArgumentException error) {
            throw new IllegalStateException("无法读取本机模型服务令牌。");
        }
        return tokens;
    }

    private static void put(Map<String, String> tokens, String address, String token) {
        String origin = DesktopSettings.normalizeOrigin(address);
        if (token == null || token.length() > 4096 || token.chars().anyMatch(c -> c < '!' || c > '~')) {
            throw new IllegalArgumentException("模型服务令牌格式无效。");
        }
        if (token.isEmpty()) tokens.remove(origin);
        else tokens.put(origin, token);
    }
}
