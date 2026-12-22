package com.fraternity.dues;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.function.Supplier;

/**
 * One secret, encrypted (AES-256-GCM) in its own file beside the data file, never in the data file, exports or backups.
 * The encryption key is derived from the secret that {@link SystemKeyStoreService} keeps in the operating system's
 * credential store (macOS Keychain, Windows DPAPI), so the file is useless on another computer or to another user account.
 * The file can also hold details that are not secret, readable without unlocking it.
 */
class SecretFile {

    /** The OS-protected root secret; the caller wipes the returned array. */
    @FunctionalInterface
    interface RootSecret {
        char[] get() throws Exception;
    }

    private final RootSecret rootSecret;
    private final Supplier<Path> file;
    private final String label;
    private final byte[] keyContext;
    private final byte[] aad;
    private final ObjectMapper mapper = new ObjectMapper();
    private final SecureRandom random = new SecureRandom();
    private byte[] cachedKey;

    /** {@code label} is what the treasurer knows the secret as, e.g. "app password". The two others must never change. */
    SecretFile(RootSecret rootSecret, Supplier<Path> file, String label, String keyContext, String aad) {
        this.rootSecret = rootSecret;
        this.file = file;
        this.label = label;
        this.keyContext = keyContext.getBytes(StandardCharsets.UTF_8);
        this.aad = aad.getBytes(StandardCharsets.UTF_8);
    }

    synchronized boolean exists() {
        return Files.isRegularFile(file.get());
    }

    /** The saved file, with its details; null when there is none. */
    synchronized ObjectNode read() throws Exception {
        if (!exists()) return null;
        JsonNode saved = mapper.readTree(Files.readString(file.get(), StandardCharsets.UTF_8));
        if (!(saved instanceof ObjectNode node)) throw new IllegalStateException("The saved " + label + " file is damaged. Enter it again in Settings.");
        return node;
    }

    /** Encrypts and saves {@code secret} with {@code details}, or keeps the secret already saved when it is null. */
    synchronized void save(char[] secret, ObjectNode details) throws Exception {
        ObjectNode saved = mapper.createObjectNode().put("v", 1);
        if (secret == null) {
            ObjectNode current = read();
            if (current == null) throw new IllegalStateException("No " + label + " is saved.");
            saved.set("iv", current.get("iv"));
            saved.set("data", current.get("data"));
        } else {
            byte[] plain = toBytes(secret);
            try {
                byte[] iv = new byte[12];
                random.nextBytes(iv);
                saved.put("iv", Base64.getEncoder().encodeToString(iv));
                saved.put("data", Base64.getEncoder().encodeToString(cipher(Cipher.ENCRYPT_MODE, iv).doFinal(plain)));
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        }
        if (details != null) saved.setAll(details);
        writeOwnerOnly(file.get(), mapper.writeValueAsString(saved));
    }

    /** Saves only the details, for a service that needs no secret. Drops a secret saved earlier. */
    synchronized void saveWithoutSecret(ObjectNode details) throws Exception {
        ObjectNode saved = mapper.createObjectNode().put("v", 1);
        saved.setAll(details);
        writeOwnerOnly(file.get(), mapper.writeValueAsString(saved));
    }

    /** The saved secret, or null when none is saved. The caller should wipe the returned array. */
    synchronized char[] open() throws Exception {
        ObjectNode saved = read();
        if (saved == null || !saved.has("data")) return null;
        byte[] iv = Base64.getDecoder().decode(saved.path("iv").asText(""));
        byte[] sealed = Base64.getDecoder().decode(saved.path("data").asText(""));
        byte[] plain;
        try {
            plain = cipher(Cipher.DECRYPT_MODE, iv).doFinal(sealed);
        } catch (javax.crypto.AEADBadTagException e) {
            throw new IllegalStateException("The saved " + label + " can't be unlocked on this computer account. Enter it again in Settings.");
        }
        try {
            CharBuffer chars = StandardCharsets.UTF_8.decode(ByteBuffer.wrap(plain));
            char[] secret = Arrays.copyOf(chars.array(), chars.limit());
            Arrays.fill(chars.array(), '\0');
            return secret;
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    synchronized void clear() throws Exception {
        Files.deleteIfExists(file.get());
    }

    ObjectNode details() {
        return mapper.createObjectNode();
    }

    private Cipher cipher(int mode, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key(), "AES"), new GCMParameterSpec(128, iv));
        cipher.updateAAD(aad);
        return cipher;
    }

    private byte[] key() throws Exception {
        if (cachedKey != null) return cachedKey;
        char[] secret = rootSecret.get();
        byte[] secretBytes = toBytes(secret);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(keyContext);
            digest.update((byte) 0);
            digest.update(secretBytes);
            cachedKey = digest.digest();
            return cachedKey;
        } finally {
            Arrays.fill(secretBytes, (byte) 0);
            if (secret != null) Arrays.fill(secret, '\0');
        }
    }

    private static byte[] toBytes(char[] chars) {
        if (chars == null || chars.length == 0) throw new IllegalArgumentException("The password is empty.");
        ByteBuffer encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars));
        byte[] bytes = Arrays.copyOf(encoded.array(), encoded.limit());
        Arrays.fill(encoded.array(), (byte) 0);
        return bytes;
    }

    private static void writeOwnerOnly(Path target, String content) throws Exception {
        Path parent = target.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, ".duesdesk-secret-", ".tmp");
        try {
            try {
                Files.setPosixFilePermissions(temporary, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Windows: the file is in the user's own data folder and is useless without this user's DPAPI key.
            }
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
