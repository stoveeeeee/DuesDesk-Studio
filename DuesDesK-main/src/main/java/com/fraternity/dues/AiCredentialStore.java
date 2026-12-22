package com.fraternity.dues;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.function.Function;

/** Keeps the financial advisor's AI connection: the API key in an encrypted {@link SecretFile}, the address and model beside it. */
@Component
public class AiCredentialStore {
    private static final Logger log = LoggerFactory.getLogger(AiCredentialStore.class);
    static final String FILE_SUFFIX = ".ai-advisor.secret";

    /** The saved connection, without its key, which some services don't need. {@code off} keeps every answer on this computer. */
    public record Connection(String endpoint, String model, boolean hasKey, boolean off) {}

    private final SecretFile secret;
    private final String storeName;

    @Autowired
    public AiCredentialStore(SystemKeyStoreService keys, Store store) {
        this(keys::getOrCreateBackupPassword, store::companionFile, keys.storeName());
    }

    AiCredentialStore(SecretFile.RootSecret rootSecret, Function<String, Path> files, String storeName) {
        this.secret = new SecretFile(rootSecret, () -> files.apply(FILE_SUFFIX), "AI key", "DuesDesk ai advisor key v1", "DuesDesk-ai-advisor");
        this.storeName = storeName;
    }

    public String storeName() {
        return storeName;
    }

    /** The saved connection, or null. A damaged file counts as none, so it can never stop the app or a page. */
    public Connection connection() {
        try {
            ObjectNode saved = secret.read();
            if (saved == null) return null;
            Connection connection = new Connection(saved.path("endpoint").asText(""), saved.path("model").asText(""), saved.has("data"), saved.path("off").asBoolean(false));
            return connection.off() || AiAdvisorService.validEndpoint(connection.endpoint()) ? connection : null;
        } catch (Exception e) {
            log.warn("The saved AI connection could not be read: {}", e.getMessage());
            return null;
        }
    }

    /** Saves the connection. A null {@code apiKey} keeps the one already saved, or saves none when there is none. */
    public void save(char[] apiKey, String endpoint, String model) throws Exception {
        ObjectNode details = secret.details().put("endpoint", endpoint).put("model", model);
        Connection current = connection();
        if (apiKey == null && (current == null || !current.hasKey())) secret.saveWithoutSecret(details);
        else secret.save(apiKey, details);
    }

    /** Turns the AI off and forgets a saved key. */
    public void turnOff() throws Exception {
        secret.saveWithoutSecret(secret.details().put("off", true));
    }

    /** The API key, or null when none is saved. */
    public String apiKey() throws Exception {
        char[] key = secret.open();
        if (key == null) return null;
        String value = new String(key);
        java.util.Arrays.fill(key, '\0');
        return value;
    }

    /** Forgets the connection, which goes back to the one DuesDesk comes with. */
    public void clear() throws Exception {
        secret.clear();
    }
}
