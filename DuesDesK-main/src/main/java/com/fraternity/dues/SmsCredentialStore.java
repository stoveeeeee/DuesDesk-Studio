package com.fraternity.dues;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Function;

/** Keeps the Automated Bulk SMS connection: the API key in an encrypted {@link SecretFile}, the rest beside it. */
@Component
public class SmsCredentialStore {
    private static final Logger log = LoggerFactory.getLogger(SmsCredentialStore.class);
    static final String FILE_SUFFIX = ".sms-api.secret";
    /** Older versions kept a Twilio Auth Token here in plain text. Nothing reads it any more. */
    static final String TWILIO_SUFFIX = ".twilio.json";

    /** The saved connection, without its key. */
    public record Connection(String fromNumber, boolean enabled) {}

    private final SecretFile secret;
    private final Function<String, Path> files;
    private final String storeName;

    @Autowired
    public SmsCredentialStore(SystemKeyStoreService keys, Store store) {
        this(keys::getOrCreateBackupPassword, store::companionFile, keys.storeName());
    }

    SmsCredentialStore(SecretFile.RootSecret rootSecret, Function<String, Path> files, String storeName) {
        this.secret = new SecretFile(rootSecret, () -> files.apply(FILE_SUFFIX), "API key", "DuesDesk sms api key v1", "DuesDesk-sms-api");
        this.files = files;
        this.storeName = storeName;
    }

    /** "macOS Keychain", "Windows Credential Protection (DPAPI)", ... for the Settings page. */
    public String storeName() {
        return storeName;
    }

    /** The saved connection, or null. A damaged file counts as none, so it can never stop the app or a page. */
    public Connection connection() {
        try {
            ObjectNode saved = secret.read();
            return saved == null ? null : new Connection(saved.path("from").asText(""), saved.path("enabled").asBoolean(false));
        } catch (Exception e) {
            log.warn("The saved SMS connection could not be read: {}", e.getMessage());
            return null;
        }
    }

    /** Saves the connection. A null {@code apiKey} keeps the one already saved. */
    public void save(char[] apiKey, String fromNumber, boolean enabled) throws Exception {
        secret.save(apiKey, secret.details().put("from", fromNumber).put("enabled", enabled));
    }

    /** The API key, or null when none is saved. */
    public String apiKey() throws Exception {
        char[] key = secret.open();
        if (key == null) return null;
        String value = new String(key);
        java.util.Arrays.fill(key, '\0');
        return value;
    }

    public void clear() throws Exception {
        secret.clear();
    }

    /** True while an old Twilio Auth Token is still on this computer in plain text. */
    public boolean hasOldTwilioFile() {
        return Files.isRegularFile(files.apply(TWILIO_SUFFIX));
    }

    public void removeOldTwilioFile() throws Exception {
        Files.deleteIfExists(files.apply(TWILIO_SUFFIX));
    }
}
