package com.fraternity.dues;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.function.Supplier;

/** Keeps the chapter mailbox's app password in an encrypted {@link SecretFile}. */
@Component
public class MailCredentialStore {
    static final String FILE_SUFFIX = ".venmo-mail.secret";

    private final SecretFile secret;
    private final String storeName;

    @Autowired
    public MailCredentialStore(SystemKeyStoreService keys, Store store) {
        this(keys::getOrCreateBackupPassword, () -> store.companionFile(FILE_SUFFIX), keys.storeName());
    }

    MailCredentialStore(SecretFile.RootSecret rootSecret, Supplier<Path> file, String storeName) {
        this.secret = new SecretFile(rootSecret, file, "app password", "DuesDesk venmo mail password v1", "DuesDesk-venmo-mail");
        this.storeName = storeName;
    }

    /** "macOS Keychain", "Windows Credential Protection (DPAPI)", ... for the Settings page. */
    public String storeName() {
        return storeName;
    }

    public boolean hasPassword() {
        return secret.exists();
    }

    public void savePassword(char[] password) throws Exception {
        if (password == null || password.length == 0) throw new IllegalArgumentException("The password is empty.");
        secret.save(password, null);
    }

    /** The saved app password, or null when none is saved. The caller should wipe the returned array. */
    public char[] loadPassword() throws Exception {
        return secret.open();
    }

    public void clear() throws Exception {
        secret.clear();
    }
}
