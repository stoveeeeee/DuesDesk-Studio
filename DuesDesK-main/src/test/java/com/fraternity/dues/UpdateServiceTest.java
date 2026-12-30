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
    private volatile java.util.concurrent.CountDownLatch hold;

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
            try (var out = exchange.getResponseBody()) {
                out.write(INSTALLER);
                out.flush();
                if (hold != null) hold.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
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
                {"tag_name":"v%s","assets":[{"name":"%s","browser_download_url":"%s","digest":"sha256:%s","size":26}]}""".formatted(version, name, url, sha);
    }
    private Path folder() { return home.resolve("DuesDesk Data").resolve("updates"); }
    private final List<List<String>> launched = new java.util.ArrayList<>();
    private boolean blocked;
    private UpdateService windows(String version, Path program) {
        return new UpdateService(version, root + "/latest", program.toString(), AppPaths.Os.WINDOWS, "amd64", folder()) {
            @Override void launch(List<String> command) throws java.io.IOException {
                if (blocked) throw new java.io.IOException("blocked");
                launched.add(command);
            }
        };
    }
    private UpdateService installed() { return windows("1.2.0", home.resolve("DuesDesk").resolve("DuesDesk.exe")); }

    @Test
    void aNewReleaseIsDownloadedOnceAndInstalledOnlyWhenThePersonSaysYes() throws Exception {
        UpdateService updates = installed();
        updates.check();
        updates.check();
        installed().check();
        assertEquals(UpdateService.State.READY, updates.getStatus().state());
        assertEquals("1.3.0", updates.getStatus().version());
        assertEquals(1, downloads.get(), "a finished download is kept, also after DuesDesk is opened again");
        assertEquals("a new version", Files.readString(folder().resolve("DuesDesk-1.3.0.exe")));

        assertFalse(updates.installNow(), "nothing can close the app outside the desktop window");
        AtomicInteger closed = new AtomicInteger();
        updates.setCloseApp(closed::incrementAndGet);
        assertEquals(List.of(), launched, "a finished download waits for a yes");

        blocked = true;
        assertFalse(updates.installNow());
        assertEquals(0, closed.get(), "DuesDesk stays open when the update can't start");
        blocked = false;
        assertTrue(updates.installNow());
        assertTrue(updates.installNow());
        assertEquals(1, launched.size(), "a second click starts nothing new");
        List<String> command = launched.getFirst();
        assertEquals(List.of(Long.toString(ProcessHandle.current().pid()), folder().resolve("DuesDesk-1.3.0.exe").toString(), home.resolve("DuesDesk").resolve("DuesDesk.exe").toString()),
                command.subList(command.size() - 3, command.size()));
        assertTrue(Files.exists(folder().resolve("install.ps1")));
    }

    @Test
    void aScanShowsItsProgressAndWhenItLastLooked() throws Exception {
        hold = new java.util.concurrent.CountDownLatch(1);
        UpdateService updates = installed();
        assertEquals("", updates.getStatus().checked());
        updates.checkInBackground();
        assertTrue(java.util.Set.of(UpdateService.State.CHECKING, UpdateService.State.DOWNLOADING).contains(updates.getStatus().state()), "the page sees the scan at once");
        for (int i = 0; i < 500 && updates.getStatus().percent() == 0; i++) Thread.sleep(10);
        assertEquals(UpdateService.State.DOWNLOADING, updates.getStatus().state());
        assertEquals(50, updates.getStatus().percent(), "13 of the 26 bytes the release lists");
        hold.countDown();
        for (int i = 0; i < 500 && !updates.getStatus().isReady(); i++) Thread.sleep(10);
        assertTrue(updates.getStatus().isReady());
        assertFalse(updates.getStatus().checked().isBlank());
        assertEquals(List.of(), launched);
    }

    @Test
    void aReadyUpdateWhoseFileIsGoneDoesNotCloseTheApp() throws Exception {
        UpdateService updates = installed();
        AtomicInteger closed = new AtomicInteger();
        updates.setCloseApp(closed::incrementAndGet);
        updates.check();
        Files.delete(folder().resolve("DuesDesk-1.3.0.exe"));
        assertFalse(updates.installNow());
        assertEquals(0, closed.get());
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
