package com.ai.daily.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

public final class IngestTokens {

    private IngestTokens() {
    }

    public static boolean invalid(String expected, String provided) {
        if (expected == null || expected.isBlank() || provided == null) {
            return true;
        }
        return !MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }
}
