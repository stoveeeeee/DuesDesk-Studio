package com.fraternity.dues;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps the installed desktop app up to date from its GitHub releases. A newer installer is downloaded in the background
 * and checked against the fingerprint GitHub lists for it. Then a bar on every page says so, and nothing is installed until
 * the person chooses Update Now. Nothing about the chapter is sent. Off for a copy run from source.
 */
@Service
public class UpdateService {
    private static final Logger log = LoggerFactory.getLogger(UpdateService.class);
    static final String RELEASES = "https://github.com/stoveeeeee/DuesDesk-Studio/releases";
    /** After this many installs that changed nothing, the person is asked to download it instead. */
    private static final int MAX_ATTEMPTS = 2;

    public enum State { OFF, IDLE, CHECKING, CURRENT, DOWNLOADING, READY, MANUAL, FAILED }

    /**
     * {@code version} is the newer version, or blank. {@code link} is where to download it by hand, or blank. {@code percent}
     * is how much of it is downloaded. {@code checked} is when the releases were last looked at, or blank.
     */
    public record Status(State state, String version, String message, String link, int percent, String checked) {
        public boolean isReady() { return state == State.READY; }
    }

    private final String current;
    private final URI feed;
    private final Path app;
    private final AppPaths.Os os;
    private final String arch;
    private final Path folder;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15)).build();
    private final AtomicBoolean checking = new AtomicBoolean();
    private volatile Status status;
    private volatile String checked = "";
    private volatile Path installer;
    private boolean installing;
    private volatile Runnable closeApp;

    /** {@code appPath} is the program jpackage started, and is blank when DuesDesk runs any other way. */
    @Autowired
    public UpdateService(@Value("${app.version:}") String current, @Value("${update.feed-url:}") String feed,
                         @Value("${update.app-path:}") String appPath) {
        this(current, feed, appPath, AppPaths.currentOs(), System.getProperty("os.arch", ""),
                appPath.isBlank() ? null : AppPaths.appDataDir().resolve("updates"));
    }

    UpdateService(String current, String feed, String appPath, AppPaths.Os os, String arch, Path folder) {
        this.current = current;
        this.feed = feed.isBlank() ? null : URI.create(feed);
        this.app = appPath.isBlank() ? null : Path.of(appPath).toAbsolutePath();
        this.os = os;
        this.arch = arch;
        this.folder = folder;
        this.status = app == null || this.feed == null || os == AppPaths.Os.OTHER
                ? status(State.OFF, "", "This copy of DuesDesk does not update itself.", RELEASES)
                : status(State.IDLE, "", "DuesDesk checks for updates shortly after it opens, then every hour.", "");
    }

    public String getCurrentVersion() { return current; }
    public Status getStatus() { return status; }
    private Status status(State state, String version, String message, String link) {
        return new Status(state, version, message, link, state == State.READY ? 100 : 0, checked);
    }
    /** The desktop window says how to close it, so an update can start right away. */
    public void setCloseApp(Runnable closeApp) { this.closeApp = closeApp; }

    @Scheduled(initialDelay = 15, fixedDelay = 60 * 60, timeUnit = java.util.concurrent.TimeUnit.SECONDS)
    public void checkInBackground() {
        if (!begin()) return;
        // On its own thread: a slow download must not hold up reminders, backups and email imports.
        Thread thread = new Thread(this::finish, "duesdesk-update");
        thread.setDaemon(true);
        thread.start();
    }

    /** Looks for a newer release and downloads it. Does nothing while another check is running. */
    public void check() {
        if (begin()) finish();
    }

    private boolean begin() {
        if (status.state() == State.OFF || !checking.compareAndSet(false, true)) return false;
        if (!status.isReady()) status = status(State.CHECKING, "", "Checking for updates…", "");
        return true;
    }

    private void finish() {
        try {
            status = look();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException | java.security.NoSuchAlgorithmException e) {
            log.warn("Unable to check for updates: {}", e.toString());
            // An update that is already downloaded and checked can still be installed.
            if (!status.isReady()) status = status(State.FAILED, "", "Couldn't check for updates. Make sure you're online, then try again.", "");
        } finally {
            checking.set(false);
        }
    }

    private Status look() throws IOException, InterruptedException, java.security.NoSuchAlgorithmException {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(feed).timeout(Duration.ofSeconds(30))
                .header("Accept", "application/vnd.github+json").header("User-Agent", "DuesDesk").build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("The release list answered " + response.statusCode());
        JsonNode release = new ObjectMapper().readTree(response.body());
        checked = java.time.Instant.now().toString();
        String version = release.path("tag_name").asText("").replaceFirst("^v", "");
        if (!newer(version, current)) return status(State.CURRENT, "", "You're up to date.", "");

        String name = assetName(version, os, arch);
        JsonNode asset = null;
        for (JsonNode each : release.path("assets")) if (name.equals(each.path("name").asText())) asset = each;
        // A release can be missing one computer's installer, for example when that build failed.
        if (asset == null) return status(State.CURRENT, "", "You're up to date.", "");
        if (!canReplaceItself()) {
            return status(State.MANUAL, version, os == AppPaths.Os.MAC
                    ? "DuesDesk can't update itself from where it is now. Move it to your Applications folder and open it from there, or download the new version."
                    : "This portable copy can't update itself. Download the new version to replace it.", RELEASES);
        }
        if (attempts(version) >= MAX_ATTEMPTS) {
            return status(State.MANUAL, version, "Version " + version + " didn't install by itself. Download it and open the installer. Your data stays where it is.", RELEASES);
        }

        URI url = URI.create(asset.path("browser_download_url").asText());
        String digest = asset.path("digest").asText("");
        if (!trusted(url) || !digest.matches("sha256:[0-9a-f]{64}")) throw new IOException("The release has no download that can be checked");
        Path file = folder.resolve(name);
        if (installer == null || !installer.equals(file) || !Files.exists(file)) {
            download(url, digest.substring(7), file, version, asset.path("size").asLong());
            installer = file;
        }
        return status(State.READY, version, "Version " + version + " is ready to install.", "");
    }

    /** Only DuesDesk's own releases, or this computer while the updater itself is being tested. */
    private boolean trusted(URI url) {
        return url.toString().startsWith(RELEASES + "/download/") || "127.0.0.1".equals(feed.getHost()) && "127.0.0.1".equals(url.getHost());
    }

    private void download(URI url, String expected, Path file, String version, long size) throws IOException, InterruptedException, java.security.NoSuchAlgorithmException {
        Files.createDirectories(folder);
        if (Files.exists(file) && expected.equals(fingerprint(Files.newInputStream(file), OutputStream.nullOutputStream()))) return;
        try (var files = Files.list(folder)) {
            for (Path old : files.filter(path -> path.getFileName().toString().startsWith("DuesDesk-")).toList()) Files.deleteIfExists(old);
        }
        Path partial = file.resolveSibling(file.getFileName() + ".part");
        HttpResponse<InputStream> response = http.send(HttpRequest.newBuilder(url).timeout(Duration.ofMinutes(5)).header("User-Agent", "DuesDesk").build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) throw new IOException("The download answered " + response.statusCode());
            String actual;
            try (OutputStream out = progress(Files.newOutputStream(partial), version, size)) {
                actual = fingerprint(body, out);
            }
            if (!expected.equals(actual)) throw new IOException("The download does not match its fingerprint");
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(partial);
        }
    }

    /** Shows how much has been written as a percentage, for the progress bar in Settings. */
    private OutputStream progress(OutputStream out, String version, long size) {
        boolean quiet = status.isReady(); // An older update stays on offer until this one is complete.
        return new java.io.FilterOutputStream(out) {
            private long written;
            private int shown = -1;

            @Override public void write(byte[] bytes, int from, int count) throws IOException {
                out.write(bytes, from, count);
                written += count;
                int percent = size > 0 ? (int) Math.min(99, written * 100 / size) : 0;
                if (quiet || percent == shown) return;
                shown = percent;
                status = new Status(State.DOWNLOADING, version, "Downloading version " + version + "…", "", percent, checked);
            }
        };
    }

    private static String fingerprint(InputStream in, OutputStream copy) throws IOException, java.security.NoSuchAlgorithmException {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (DigestInputStream reading = new DigestInputStream(in, sha)) {
            reading.transferTo(copy);
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    static String assetName(String version, AppPaths.Os os, String arch) {
        if (os == AppPaths.Os.WINDOWS) return "DuesDesk-" + version + ".exe";
        return "DuesDesk-" + version + "-" + (arch.equals("aarch64") || arch.equals("arm64") ? "apple-silicon" : "intel") + ".dmg";
    }

    /** True when {@code version} is a plain number like 1.3.0 that is higher than {@code than}. */
    static boolean newer(String version, String than) {
        if (!version.matches("\\d{1,5}(\\.\\d{1,5}){0,3}") || !than.matches("\\d{1,5}(\\.\\d{1,5}){0,3}")) return false;
        String[] a = version.split("\\."), b = than.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int left = i < a.length ? Integer.parseInt(a[i]) : 0, right = i < b.length ? Integer.parseInt(b[i]) : 0;
            if (left != right) return left > right;
        }
        return false;
    }

    /** DuesDesk.app on a Mac, or the folder with DuesDesk.exe on Windows. Null when it is not laid out like an installed app. */
    private Path installed() {
        if (os != AppPaths.Os.MAC) return app.getParent();
        for (Path path = app; path != null; path = path.getParent()) {
            if (path.getFileName() != null && path.getFileName().toString().endsWith(".app")) return path;
        }
        return null;
    }

    private boolean canReplaceItself() {
        Path target = installed();
        if (target == null) return false;
        // The Windows installer always writes to its own folder, so a portable copy elsewhere would stay old. The data has
        // to live outside that folder, because the installer empties it.
        Path data = folder.getParent();
        if (os == AppPaths.Os.WINDOWS) return target.equals(data.resolveSibling("DuesDesk")) && !target.equals(data);
        // macOS runs an app opened straight from Downloads or the disk image from a read-only place.
        return !target.toString().contains("/AppTranslocation/") && !target.startsWith("/Volumes")
                && Files.isWritable(target.getParent()) && Files.isWritable(target);
    }

    private Path attemptsFile() { return folder.resolve("attempts.txt"); }

    private int attempts(String version) {
        try {
            String[] saved = Files.readString(attemptsFile()).trim().split(" ");
            return saved[0].equals(version) ? Integer.parseInt(saved[1]) : 0;
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    /**
     * The person said yes: starts the helper that installs the update and opens the new version, then closes DuesDesk. This
     * is the only way an update is ever installed. False, with DuesDesk still open, when it could not start.
     */
    public synchronized boolean installNow() {
        // A newer download replaces an older one, and may not have finished.
        if (!status.isReady() || closeApp == null || !Files.exists(installer)) return false;
        if (!installing) {
            try {
                launch(command(ProcessHandle.current().pid()));
                Files.writeString(attemptsFile(), status.version() + " " + (attempts(status.version()) + 1));
            } catch (IOException | RuntimeException e) {
                log.error("Unable to start the update. This version stays installed.", e);
                return false;
            }
            installing = true;
        }
        closeApp.run();
        return true;
    }

    /** Runs the helper, which waits for this process to end before it changes anything. */
    void launch(List<String> command) throws IOException {
        new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true)
                .redirectOutput(folder.resolve("install.log").toFile()).start();
    }

    List<String> command(long pid) throws IOException {
        boolean windows = os == AppPaths.Os.WINDOWS;
        Path script = folder.resolve(windows ? "install.ps1" : "install.sh");
        try (InputStream in = UpdateService.class.getResourceAsStream("/updates/" + script.getFileName())) {
            Files.copy(in, script, StandardCopyOption.REPLACE_EXISTING);
        }
        List<String> command = new ArrayList<>(windows
                ? List.of("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-File") : List.of("/bin/sh"));
        command.addAll(List.of(script.toString(), Long.toString(pid), installer.toString(),
                (windows ? app : installed()).toString()));
        return command;
    }
}
