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
 * and checked against the fingerprint GitHub lists for it. It is installed when DuesDesk closes, or at once from the
 * header button, which also opens the new version. Nothing about the chapter is sent. Off for a copy run from source.
 */
@Service
public class UpdateService {
    private static final Logger log = LoggerFactory.getLogger(UpdateService.class);
    static final String RELEASES = "https://github.com/stoveeeeee/DuesDesk-Studio/releases";
    /** After this many installs that changed nothing, the person is asked to download it instead. */
    private static final int MAX_ATTEMPTS = 2;

    public enum State { OFF, CURRENT, DOWNLOADING, READY, MANUAL, FAILED }

    /** {@code version} is the newer version, or blank. {@code link} is where to download it by hand, or blank. */
    public record Status(State state, String version, String message, String link) {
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
    private volatile Path installer;
    private volatile boolean reopen;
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
                ? new Status(State.OFF, "", "This copy of DuesDesk does not update itself.", RELEASES)
                : new Status(State.CURRENT, "", "Checks for updates shortly after it opens, then every few hours.", "");
    }

    public String getCurrentVersion() { return current; }
    public Status getStatus() { return status; }
    /** The desktop window says how to close it, so an update can start right away. */
    public void setCloseApp(Runnable closeApp) { this.closeApp = closeApp; }

    @Scheduled(initialDelay = 15, fixedDelay = 4 * 60 * 60, timeUnit = java.util.concurrent.TimeUnit.SECONDS)
    public void checkInBackground() {
        if (status.state() == State.OFF) return;
        // On its own thread: a slow download must not hold up reminders, backups and email imports.
        Thread thread = new Thread(this::check, "duesdesk-update");
        thread.setDaemon(true);
        thread.start();
    }

    /** Looks for a newer release and downloads it. Does nothing while another check is running. */
    public void check() {
        if (status.state() == State.OFF || !checking.compareAndSet(false, true)) return;
        try {
            status = look();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException | java.security.NoSuchAlgorithmException e) {
            log.warn("Unable to check for updates: {}", e.toString());
            // An update that is already downloaded and checked can still be installed.
            if (!status.isReady()) status = new Status(State.FAILED, "", "Couldn't check for updates. DuesDesk will try again by itself.", "");
        } finally {
            checking.set(false);
        }
    }

    private Status look() throws IOException, InterruptedException, java.security.NoSuchAlgorithmException {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(feed).timeout(Duration.ofSeconds(30))
                .header("Accept", "application/vnd.github+json").header("User-Agent", "DuesDesk").build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("The release list answered " + response.statusCode());
        JsonNode release = new ObjectMapper().readTree(response.body());
        String version = release.path("tag_name").asText("").replaceFirst("^v", "");
        if (!newer(version, current)) return new Status(State.CURRENT, "", "You have the latest version.", "");

        String name = assetName(version, os, arch);
        JsonNode asset = null;
        for (JsonNode each : release.path("assets")) if (name.equals(each.path("name").asText())) asset = each;
        // A release can be missing one computer's installer, for example when that build failed.
        if (asset == null) return new Status(State.CURRENT, "", "You have the latest version for this computer.", "");
        if (!canReplaceItself()) {
            return new Status(State.MANUAL, version, os == AppPaths.Os.MAC
                    ? "DuesDesk can't update itself from where it is now. Move it to your Applications folder and open it from there, or download the new version."
                    : "This portable copy can't update itself. Download the new version to replace it.", RELEASES);
        }
        if (attempts(version) >= MAX_ATTEMPTS) {
            return new Status(State.MANUAL, version, "Version " + version + " didn't install by itself. Download it and open the installer. Your data stays where it is.", RELEASES);
        }

        URI url = URI.create(asset.path("browser_download_url").asText());
        String digest = asset.path("digest").asText("");
        if (!trusted(url) || !digest.matches("sha256:[0-9a-f]{64}")) throw new IOException("The release has no download that can be checked");
        Path file = folder.resolve(name);
        if (installer == null || !installer.equals(file) || !Files.exists(file)) {
            if (!status.isReady()) status = new Status(State.DOWNLOADING, version, "Downloading version " + version + ".", "");
            download(url, digest.substring(7), file);
            installer = file;
        }
        return new Status(State.READY, version, "Version " + version + " is ready. It installs the next time you close DuesDesk.", "");
    }

    /** Only DuesDesk's own releases, or this computer while the updater itself is being tested. */
    private boolean trusted(URI url) {
        return url.toString().startsWith(RELEASES + "/download/") || "127.0.0.1".equals(feed.getHost()) && "127.0.0.1".equals(url.getHost());
    }

    private void download(URI url, String expected, Path file) throws IOException, InterruptedException, java.security.NoSuchAlgorithmException {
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
            try (OutputStream out = Files.newOutputStream(partial)) {
                actual = fingerprint(body, out);
            }
            if (!expected.equals(actual)) throw new IOException("The download does not match its fingerprint");
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(partial);
        }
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

    /** Closes DuesDesk, installs the update and opens the new version. False when there is nothing to install. */
    public boolean restartToUpdate() {
        if (!status.isReady() || closeApp == null) return false;
        reopen = true;
        closeApp.run();
        return true;
    }

    /** Called while the desktop app closes. Hands a finished download to a helper that waits for this process to end. */
    public void installOnClose() {
        // A newer download replaces an older one, and may not have finished.
        if (!status.isReady() || !Files.exists(installer)) return;
        try {
            Files.writeString(attemptsFile(), status.version() + " " + (attempts(status.version()) + 1));
            List<String> command = command(ProcessHandle.current().pid());
            new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true)
                    .redirectOutput(folder.resolve("install.log").toFile()).start();
        } catch (IOException | RuntimeException e) {
            log.error("Unable to start the update. This version stays installed.", e);
        }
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
                (windows ? app : installed()).toString(), reopen ? "yes" : "no"));
        return command;
    }
}
