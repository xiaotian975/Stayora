package com.stayora.common.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

public final class SharedSecrets {
    private SharedSecrets() {
    }

    public static byte[] requireKey(String value, String name) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalArgumentException(name + " must contain at least 32 bytes");
        }
        return bytes;
    }

    public static boolean matches(byte[] expected, String presented) {
        return presented != null && MessageDigest.isEqual(expected, presented.getBytes(StandardCharsets.UTF_8));
    }
}
