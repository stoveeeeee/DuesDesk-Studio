package com.fraternity.dues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The updater against a made-up release on this computer. The real installers are checked in the build workflows. */
class UpdateServiceTest {
    private static final byte[] INSTALLER = "a new version".getBytes();

    @TempDir Path home;
    private HttpServer server;
    private String root;
    private String release;
    private final AtomicInteger downloads = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        root = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/latest", exchange -> {
            exchange.sendResponseHeaders(release == null ? 500 : 200, 0);
            try (var out = exchange.getResponseBody()) { if (release != null) out.write(release.getBytes()); }
        });
        server.createContext("/file", exchange -> {
            downloads.incrementAndGet();
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) { out.write(INSTALLER); }
        });
        server.start();
        Files.createDirectories(home.resolve("DuesDesk"));
        release = release("1.3.0", "DuesDesk-1.3.0.exe", root + "/file", sha(INSTALLER));
    }

    @AfterEach
    void tearDown() { server.stop(0); }

    private static String sha(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    private static String release(String version, String name, String url, String sha) {
        return """
                {"tag_name":"v%s","assets":[{"name":"%s","browser_download_url":"%s","digest":"sha256:%s"}]}""".formatted(version, name, url, sha);
    }
    private Path folder() { return home.resolve("DuesDesk Data").resolve("updates"); }
    private UpdateService windows(String version, Path program) {
        return new UpdateService(version, root + "/latest", program.toString(), AppPaths.Os.WINDOWS, "amd64", folder());
    }
    private UpdateService installed() { return windows("1.2.0", home.resolve("DuesDesk").resolve("DuesDesk.exe")); }

    @Test
    void aNewReleaseIsDownloadedOnceAndInstalledAfterTheAppCloses() throws Exception {
        UpdateService updates = installed();
        updates.check();
        updates.check();
        installed().check();
        assertEquals(UpdateService.State.READY, updates.getStatus().state());
        assertEquals("1.3.0", updates.getStatus().version());
        assertEquals(1, downloads.get(), "a finished download is kept, also after DuesDesk is opened again");
        assertEquals("a new version", Files.readString(folder().resolve("DuesDesk-1.3.0.exe")));

        List<String> command = updates.command(42);
        assertEquals(List.of("42", folder().resolve("DuesDesk-1.3.0.exe").toString(), home.resolve("DuesDesk").resolve("DuesDesk.exe").toString(), "no"),
                command.subList(command.size() - 4, command.size()));
        assertTrue(Files.exists(folder().resolve("install.ps1")));

        assertFalse(updates.restartToUpdate(), "nothing can close the app outside the desktop window");
        AtomicInteger closed = new AtomicInteger();
        updates.setCloseApp(closed::incrementAndGet);
        assertTrue(updates.restartToUpdate());
        assertEquals(1, closed.get());
        assertEquals("yes", updates.command(42).getLast(), "the button opens the new version again");
    }

    @Test
    void aDownloadThatIsNotWhatTheReleaseListsIsNeverKept() throws Exception {
        release = release("1.3.0", "DuesDesk-1.3.0.exe", root + "/file", sha("something else".getBytes()));
        UpdateService updates = installed();
        updates.check();
        assertEquals(UpdateService.State.FAILED, updates.getStatus().state());
        try (var files = Files.list(folder())) { assertEquals(0, files.count()); }

        release = release("1.3.0", "DuesDesk-1.3.0.exe", "https://example.com/DuesDesk-1.3.0.exe", sha(INSTALLER));
        updates.check();
        assertEquals(UpdateService.State.FAILED, updates.getStatus().state(), "only DuesDesk's own releases are downloaded");
    }

    @Test
    void nothingHappensWithoutANewerInstallerForThisComputer() {
        for (String version : List.of("1.3.0", "1.10.0")) {
            UpdateService updates = windows(version, home.resolve("DuesDesk").resolve("DuesDesk.exe"));
            updates.check();
            assertEquals(UpdateService.State.CURRENT, updates.getStatus().state());
        }
        release = release("1.3.0", "DuesDesk-1.3.0-intel.dmg", root + "/file", "0");
        UpdateService updates = installed();
        updates.check();
        assertEquals(UpdateService.State.CURRENT, updates.getStatus().state());
        release = null;
        updates.check();
        assertEquals(UpdateService.State.FAILED, updates.getStatus().state());
        assertEquals(0, downloads.get());

        UpdateService source = new UpdateService("1.2.0", root + "/latest", "", AppPaths.Os.WINDOWS, "amd64", null);
        source.check();
        assertEquals(UpdateService.State.OFF, source.getStatus().state());
    }

    @Test
    void aCopyThatCannotReplaceItselfOffersTheDownload() throws Exception {
        UpdateService portable = windows("1.2.0", home.resolve("Desktop").resolve("DuesDesk.exe"));
        portable.check();
        assertEquals(UpdateService.State.MANUAL, portable.getStatus().state());

        Files.createDirectories(folder());
        Files.writeString(folder().resolve("attempts.txt"), "1.3.0 2");
        UpdateService stuck = installed();
        stuck.check();
        assertEquals(UpdateService.State.MANUAL, stuck.getStatus().state(), "two installs that changed nothing are enough");
        assertEquals(UpdateService.RELEASES, stuck.getStatus().link());
        assertEquals(0, downloads.get());
    }

    @Test
    void aMacReplacesTheWholeAppAndPicksItsOwnChip() throws Exception {
        Path app = Files.createDirectories(home.resolve("Applications").resolve("DuesDesk.app").resolve("Contents").resolve("MacOS")).resolve("DuesDesk");
        release = release("1.3.0", "DuesDesk-1.3.0-apple-silicon.dmg", root + "/file", sha(INSTALLER));
        UpdateService updates = new UpdateService("1.2.0", root + "/latest", app.toString(), AppPaths.Os.MAC, "aarch64", folder());
        updates.check();
        assertEquals(UpdateService.State.READY, updates.getStatus().state());
        assertEquals(home.resolve("Applications").resolve("DuesDesk.app").toString(), updates.command(1).get(4));
        assertEquals("DuesDesk-1.3.0-intel.dmg", UpdateService.assetName("1.3.0", AppPaths.Os.MAC, "x86_64"));
    }

    @Test
    void versionsCompareAsNumbers() {
        assertTrue(UpdateService.newer("1.10.0", "1.9.9"));
        assertTrue(UpdateService.newer("2", "1.9.9"));
        assertFalse(UpdateService.newer("1.2.0", "1.2"));
        assertFalse(UpdateService.newer("1.3.0-beta", "1.2.0"));
        assertFalse(UpdateService.newer("", "1.2.0"));
    }
}
