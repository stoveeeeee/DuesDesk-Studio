package com.fraternity.dues;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Mobile Access: sends the chapter's {@link MobileSnapshot} to the sync service in {@code web/} and records what was
 * changed on a phone. It is off, and sends nothing, until the treasurer enables it.
 *
 * <p>One sync is always: read the phone's changes, save them here, send the new snapshot, and only then acknowledge the
 * changes. Cut short at any point, the next sync finishes the job, and {@code applied} stops a change being made twice.
 */
@Service
public class MobileSyncService {
    private static final Logger log = LoggerFactory.getLogger(MobileSyncService.class);
    static final String FILE_SUFFIX = ".mobile-sync.secret";
    static final String ACTIVITY = "DuesDesk Mobile";
    /** How often to look for changes from a phone, and to try again when offline. */
    private static final Duration CHECK_EVERY = Duration.ofSeconds(60);
    /** A change made here is sent once nothing else has been saved for this long, so an import goes out as one. */
    static final Duration QUIET = Duration.ofSeconds(3);
    /** Sent again even when nothing changed, so the phone can tell the figures are current. */
    private static final Duration RESEND_EVERY = Duration.ofMinutes(30);
    private static final Duration CODE_LASTS = Duration.ofMinutes(10);
    private static final int CHANGES_SHOWN = 5;
    private static final DateTimeFormatter SHOWN_TODAY = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final DateTimeFormatter SHOWN_TIME = DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US);

    /** One change made on a phone, as Settings lists it. */
    public record Change(String at, String text, boolean ok) {}

    /** For Settings. {@code leaving} means it is off here but the online copy still has to be deleted. */
    public record Status(boolean on, boolean leaving, int phones, String lastSynced, String problem, List<Change> changes, String storeName) {}

    /** A code for one phone. {@code phones} is how many were linked before it. */
    public record Link(String code, String url, String page, long expiresInSeconds, int phones) {}

    /** Something the treasurer should read. {@code status} is 0 when the service did not answer. */
    static class SyncException extends Exception {
        final int status;

        SyncException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private record Identity(String syncId, String secret) {}

    private final Store store;
    private final SecretFile secret;
    private final String storeName;
    private final String address;
    private final Duration timeout;
    private final Duration quiet;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();
    /** Held for a whole sync, so two can never cross. */
    private final ReentrantLock lock = new ReentrantLock();

    private volatile String problem = "";
    private volatile Instant lastSynced;
    /** Where the service answers: {@code address}, or its www. twin once it has sent us there. */
    private volatile String origin;
    /** The service's clock minus ours, so a laptop with the wrong time still counts a code down correctly. */
    private volatile Duration clockAhead = Duration.ZERO;
    private Instant nextCheck = Instant.EPOCH;
    private Instant lastSent = Instant.EPOCH;
    private String sentSnapshot = "";
    private long seenFileTime = -1;

    @Autowired
    public MobileSyncService(Store store, SystemKeyStoreService keys, @Value("${mobile.sync.url:}") String address) {
        this(store, keys::getOrCreateBackupPassword, store::companionFile, keys.storeName(), address, Duration.ofSeconds(15), QUIET);
    }

    MobileSyncService(Store store, SecretFile.RootSecret rootSecret, Function<String, Path> files, String storeName, String address, Duration timeout, Duration quiet) {
        this.store = store;
        this.secret = new SecretFile(rootSecret, () -> files.apply(FILE_SUFFIX), "Mobile Access key", "DuesDesk mobile sync key v1", "DuesDesk-mobile-sync");
        this.storeName = storeName;
        this.address = address.strip().replaceAll("/+$", "");
        this.origin = this.address;
        this.timeout = timeout;
        this.quiet = quiet;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    // ------------------------------------------------------------------ what Settings shows and does

    /** Never waits for the network or for a sync that is running. */
    public Status status() {
        try {
            ObjectNode saved = secret.read();
            if (saved == null) return new Status(false, false, 0, "", "", List.of(), storeName);
            List<Change> changes = new ArrayList<>();
            saved.path("changes").forEach(item -> changes.add(new Change(shownTime(item.path("at").asText()), item.path("text").asText(), item.path("ok").asBoolean())));
            boolean leaving = saved.path("leaving").asBoolean();
            return new Status(!leaving, leaving, saved.path("phones").asInt(), shownTime(lastSynced == null ? saved.path("lastSynced").asText() : lastSynced.toString()), problem, changes, storeName);
        } catch (Exception e) {
            log.warn("The Mobile Access file could not be read: {}", e.getMessage());
            return new Status(true, false, 0, "", "The key for Mobile Access can't be read. Turn Mobile Access off and on, then pair your phone again.", List.of(), storeName);
        }
    }

    /** Makes a key for this computer and sends the chapter. Stays off when the service can't be reached. */
    public void enable() throws SyncException {
        lock.lock();
        try {
            if (!AiAdvisorService.validEndpoint(address)) throw new SyncException(0, "Mobile Access isn't set up in this copy of DuesDesk.");
            if (details() != null && details().path("leaving").asBoolean()) forget();
            if (secret.exists()) return;
            create();
            try {
                sync(true, timeout);
            } catch (SyncException e) {
                // Nothing is online yet, unless the answer to the snapshot was lost on the way back.
                if (lastSent.equals(Instant.EPOCH)) clear();
                else leave();
                throw e;
            }
        } catch (SyncException e) {
            throw e;
        } catch (Exception e) {
            throw unreadable(e);
        } finally {
            lock.unlock();
        }
    }

    /** Sends the chapter's latest figures and gets a code for one phone. */
    public Link pair() throws SyncException {
        lock.lock();
        try {
            if (!status().on()) throw new SyncException(0, "Enable Mobile Access first.");
            sync(true, timeout);
            JsonNode pairing = call("POST", "pair/start", null, identity(), timeout);
            String code = pairing.path("code").asText();
            if (!code.matches("\\d{6}")) throw trouble();
            Duration left = Duration.between(Instant.now().plus(clockAhead), Instant.parse(pairing.path("expiresAt").asText()));
            return new Link(code, address + "/mobile?code=" + code, URI.create(address).getAuthority().replaceFirst("^www\\.", "") + "/mobile",
                    Math.clamp(left.toSeconds(), 0, CODE_LASTS.toSeconds()), countPhones());
        } catch (SyncException e) {
            throw e;
        } catch (Exception e) {
            throw unreadable(e);
        } finally {
            lock.unlock();
        }
    }

    /** How many phones are linked right now. */
    public int phones() throws SyncException {
        lock.lock();
        try {
            return secret.exists() ? countPhones() : 0;
        } catch (SyncException e) {
            throw e;
        } catch (Exception e) {
            throw unreadable(e);
        } finally {
            lock.unlock();
        }
    }

    public void syncNow() throws SyncException {
        lock.lock();
        try {
            if (status().on()) sync(true, timeout);
        } finally {
            lock.unlock();
        }
    }

    /** Every phone needs a new code after this. Returns how many were linked. */
    public int unlinkPhones() throws SyncException {
        lock.lock();
        try {
            int unlinked = call("POST", "pair/revoke", null, identity(), timeout).path("revoked").asInt();
            countPhones();
            return unlinked;
        } catch (SyncException e) {
            throw e;
        } catch (Exception e) {
            throw unreadable(e);
        } finally {
            lock.unlock();
        }
    }

    /** Stops sending at once and deletes the online copy, now or as soon as the service can be reached. Returns what happened. */
    public String turnOff() {
        lock.lock();
        try {
            if (!secret.exists()) return "Mobile Access is off.";
            try {
                identity();
            } catch (Exception e) {
                clear();
                return "Mobile Access is off. The online copy deletes itself 90 days after the last sync.";
            }
            leave();
            forget();
            return "Mobile Access is off and the online copy is deleted.";
        } catch (SyncException e) {
            return "Mobile Access is off. The online copy could not be deleted yet, so DuesDesk will keep trying.";
        } catch (Exception e) {
            log.error("Mobile Access could not be turned off", e);
            return "Mobile Access could not be turned off. Check the data folder and disk space.";
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ in the background

    /** Hands the work to its own thread, so a slow connection never holds up reminders or backups. */
    @Scheduled(initialDelay = 3, fixedDelay = 1, timeUnit = TimeUnit.SECONDS)
    public void tick() {
        if (secret.exists() && !lock.isLocked()) Thread.ofVirtual().name("duesdesk-mobile-sync").start(this::check);
    }

    /** Pulls and pushes when it is time, or when something was changed here and has settled. */
    void check() {
        if (!secret.exists() || !lock.tryLock()) return;
        try {
            if (!secret.exists()) return; // Turned off just now.
            boolean due = !Instant.now().isBefore(nextCheck);
            if (details().path("leaving").asBoolean()) {
                if (due) forget();
                return;
            }
            if (!due) {
                // Between checks, only a change made here is worth a request. After a problem, wait first.
                long fileTime = fileTime();
                if (!problem.isEmpty() || fileTime == seenFileTime || Math.abs(System.currentTimeMillis() - fileTime) < quiet.toMillis()) return;
                boolean same = comparable(snapshot()).equals(sentSnapshot);
                seenFileTime = fileTime;
                if (same) return;
            }
            sync(true, timeout);
        } catch (SyncException e) {
            // failed() has logged it, once, and the next cycle tries again.
        } catch (Exception e) {
            problem = "The key for Mobile Access can't be read. Turn Mobile Access off and on, then pair your phone again.";
            nextCheck = Instant.now().plus(CHECK_EVERY);
            log.error("Phone sync failed", e);
        } finally {
            lock.unlock();
        }
    }

    /** On quit: sends changes from the last few seconds, briefly, so closing the laptop doesn't leave the phone behind. */
    @PreDestroy
    public void sendLastChanges() {
        try {
            if (!secret.exists() || !problem.isEmpty() || sentSnapshot.isEmpty() || !lock.tryLock(1, TimeUnit.SECONDS)) return;
            try {
                if (status().on() && fileTime() != seenFileTime) sync(false, Duration.ofSeconds(3));
            } finally {
                lock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("The last changes were not sent to linked phones: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ one sync

    private void sync(boolean takeChanges, Duration wait) throws SyncException {
        try {
            Identity identity;
            try {
                identity = identity();
            } catch (IllegalStateException e) {
                throw unreadable(e);
            }
            List<String> finished = takeChanges ? takeChanges(identity, wait) : List.of();
            long fileTime = fileTime();
            ObjectNode snapshot = snapshot();
            String comparable = comparable(snapshot);
            if (!comparable.equals(sentSnapshot) || !finished.isEmpty() || Instant.now().isAfter(lastSent.plus(RESEND_EVERY))) {
                lastSent = Instant.now();
                call("PUT", "snapshot", snapshot, identity, wait);
                sentSnapshot = comparable;
                saveDetails(details().put("lastSynced", lastSent.toString()));
            }
            seenFileTime = fileTime;
            if (!finished.isEmpty()) {
                call("POST", "actions/ack", mapper.createObjectNode().set("actionIds", mapper.valueToTree(finished)), identity, wait);
                ObjectNode details = details();
                details.remove("applied");
                saveDetails(details);
            }
            if (!problem.isEmpty()) log.info("Mobile sync is working again");
            problem = "";
            lastSynced = Instant.now();
            nextCheck = lastSynced.plus(CHECK_EVERY);
        } catch (SyncException e) {
            failed(e);
            throw e;
        } catch (IllegalStateException e) {
            log.error("A change from a phone could not be saved", e);
            SyncException shown = new SyncException(0, "A change from your phone could not be saved, so nothing was changed. DuesDesk will try again.");
            failed(shown);
            throw shown;
        } catch (Exception e) {
            SyncException shown = unreadable(e);
            failed(shown);
            throw shown;
        }
    }

    private void failed(SyncException e) {
        if (!e.getMessage().equals(problem)) log.info("Mobile sync is waiting: {}", e.getMessage());
        problem = e.getMessage();
        sentSnapshot = "";
        nextCheck = Instant.now().plus(CHECK_EVERY);
    }

    /** Makes the changes waiting from phones and returns the ids to acknowledge. */
    private List<String> takeChanges(Identity identity, Duration wait) throws Exception {
        JsonNode state;
        try {
            state = call("GET", "actions", null, identity, wait);
        } catch (SyncException e) {
            if (e.status == 401) return List.of(); // Not registered yet: the snapshot that follows does it, or is refused too.
            throw e;
        }
        List<String> finished = new ArrayList<>();
        for (JsonNode action : state.path("actions")) {
            String id = action.path("id").asText();
            Set<String> applied = new HashSet<>();
            details().path("applied").forEach(item -> applied.add(item.asText()));
            if (!applied.contains(id)) {
                Store.ChangeResult result = Store.withActivitySource(ACTIVITY, () -> Store.asOneActivity(() -> apply(action)));
                if (result == null) continue; // Made by a newer phone page. It waits for a newer DuesDesk.
                ObjectNode details = details();
                details.withArray("applied").add(id);
                ArrayNode changes = mapper.createArrayNode();
                changes.addObject().put("at", Instant.now().toString()).put("text", result.message()).put("ok", result.ok());
                for (JsonNode older : details.path("changes")) if (changes.size() < CHANGES_SHOWN) changes.add(older);
                details.set("changes", changes);
                saveDetails(details);
            }
            finished.add(id);
        }
        return finished;
    }

    /** Null for a kind of change this version doesn't know. */
    private Store.ChangeResult apply(JsonNode action) {
        JsonNode payload = action.path("payload");
        String memberId = payload.path("memberId").asText();
        String name = store.findMemberById(memberId).map(Member::getName).orElse("someone who is no longer on the roster");
        switch (action.path("type").asText()) {
            case "MARK_PAYMENT_PAID" -> {
                LocalDate today = LocalDate.now(), paidOn;
                try {
                    paidOn = LocalDate.parse(payload.path("paidOn").asText());
                } catch (DateTimeParseException e) {
                    paidOn = today;
                }
                // A phone in a later time zone can already be on tomorrow.
                return named(name, "A payment for ", store.settleInstallment(memberId, payload.path("installmentId").asText(), paidOn.isAfter(today) ? today : paidOn, today));
            }
            case "UPDATE_MEMBER_STATUS" -> {
                return named(name, "A status change for ", store.changeMembershipStatus(memberId, payload.path("status").asText()));
            }
            case "ADD_MEMBER_NOTE" -> {
                return named(name, "A note about ", store.addMemberNote(memberId, payload.path("note").asText()));
            }
            default -> {
                return null;
            }
        }
    }

    /** The result as it reads in a list, away from the member's page: it always says who it is about. */
    private static Store.ChangeResult named(String name, String what, Store.ChangeResult result) {
        if (!result.ok()) return new Store.ChangeResult(false, what + name + " was skipped. " + result.message().replace(" Reload the page.", ""));
        return result.message().contains(name) ? result : new Store.ChangeResult(true, name + ": " + result.message());
    }

    private ObjectNode snapshot() {
        return mapper.valueToTree(MobileSnapshot.of(store, Instant.now(), LocalDate.now()));
    }

    /** The snapshot without its time, to see whether anything changed. */
    private static String comparable(ObjectNode snapshot) {
        ObjectNode copy = snapshot.deepCopy();
        copy.remove("updatedAt");
        return copy.toString();
    }

    private long fileTime() {
        try {
            return Files.getLastModifiedTime(store.companionFile("")).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ the saved key

    private void create() throws Exception {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        reset();
        secret.save(HexFormat.of().formatHex(bytes).toCharArray(), secret.details().put("syncId", UUID.randomUUID().toString()));
    }

    private Identity identity() throws Exception {
        ObjectNode details = details();
        char[] key = secret.open();
        if (details == null || key == null) throw new SyncException(0, "Enable Mobile Access first.");
        String value = new String(key);
        java.util.Arrays.fill(key, '\0');
        return new Identity(details.path("syncId").asText(), value);
    }

    /** What the file holds besides the key. */
    private ObjectNode details() throws Exception {
        ObjectNode saved = secret.read();
        if (saved != null) saved.remove(List.of("v", "iv", "data"));
        return saved;
    }

    private void saveDetails(ObjectNode details) throws Exception {
        secret.save(null, details);
    }

    private int countPhones() throws Exception {
        int phones = call("GET", "pair/status", null, identity(), timeout).path("phones").asInt();
        if (details().path("phones").asInt() != phones) saveDetails(details().put("phones", phones));
        return phones;
    }

    private void leave() throws Exception {
        saveDetails(details().put("leaving", true));
    }

    private void forget() throws Exception {
        nextCheck = Instant.now().plus(CHECK_EVERY);
        try {
            call("DELETE", "snapshot", null, identity(), timeout);
        } catch (SyncException e) {
            if (e.status != 401) throw e; // 401: there is nothing there any more.
        }
        clear();
    }

    private void clear() throws Exception {
        secret.clear();
        reset();
    }

    private void reset() {
        problem = "";
        lastSynced = null;
        sentSnapshot = "";
        lastSent = Instant.EPOCH;
        nextCheck = Instant.EPOCH;
        seenFileTime = -1;
    }

    private static String shownTime(String instant) {
        try {
            if (instant.isEmpty()) return "";
            java.time.ZonedDateTime time = Instant.parse(instant).atZone(ZoneId.systemDefault());
            return time.format(time.toLocalDate().equals(LocalDate.now()) ? SHOWN_TODAY : SHOWN_TIME);
        } catch (DateTimeParseException e) {
            return "";
        }
    }

    // ------------------------------------------------------------------ the service

    private JsonNode call(String method, String path, JsonNode body, Identity identity, Duration wait) throws SyncException {
        HttpResponse<String> response;
        try {
            response = send(method, path, body, identity, wait);
            String moved = twin(response);
            if (moved != null) {
                origin = moved;
                response = send(method, path, body, identity, wait);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SyncException(0, "The sync was stopped.");
        } catch (IOException e) {
            log.debug("The phone service did not answer {} {}", method, path, e);
            throw new SyncException(0, "The phone service did not answer. Check your internet connection.");
        }
        response.headers().firstValue("date").ifPresent(this::readClock);
        int status = response.statusCode();
        if (status == 200) {
            try {
                JsonNode answer = mapper.readTree(response.body());
                if (answer != null && answer.isObject()) return answer;
            } catch (IOException e) {
                // Not the sync service, for example a Wi-Fi sign-in page.
            }
            throw trouble();
        }
        // The service names the field that was wrong, never what was in it.
        if (status == 400) log.error("The phone service refused {} {}: {}", method, path, response.body().length() > 300 ? "" : response.body());
        throw switch (status) {
            case 401 -> new SyncException(status, "The phone service doesn't recognize this computer. Turn Mobile Access off and on, then pair your phone again.");
            case 404, 405 -> new SyncException(status, "Mobile Access isn't available yet. Try again later.");
            case 413 -> new SyncException(status, "The chapter is too large to send to a phone.");
            case 429 -> new SyncException(status, "Too many tries. Wait ten minutes, then try again.");
            default -> trouble();
        };
    }

    private HttpResponse<String> send(String method, String path, JsonNode body, Identity identity, Duration wait) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(origin + "/api/sync/" + path)).timeout(wait)
                .header("Authorization", "Bearer " + identity.secret()).header("X-DuesDesk-Sync-Id", identity.syncId());
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /**
     * duesdeskapp.com sends every request on to www.duesdeskapp.com. That one step, between a site and its own www. name
     * over HTTPS, is followed; the key never goes anywhere else. Null when the answer is not such a redirect.
     */
    private String twin(HttpResponse<?> response) {
        return response.statusCode() != 307 && response.statusCode() != 308 ? null
                : response.headers().firstValue("location").map(location -> twin(origin, location)).orElse(null);
    }

    static String twin(String origin, String location) {
        try {
            URI from = URI.create(origin), to = from.resolve(location);
            if (from.getHost() == null || to.getHost() == null || !"https".equals(from.getScheme()) || !"https".equals(to.getScheme()) || to.getPort() != from.getPort() || to.getUserInfo() != null) return null;
            return to.getHost().equals("www." + from.getHost()) || from.getHost().equals("www." + to.getHost()) ? "https://" + to.getAuthority() : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void readClock(String date) {
        try {
            clockAhead = Duration.between(Instant.now(), java.time.ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
        } catch (DateTimeParseException e) {
            clockAhead = Duration.ZERO;
        }
    }

    private static SyncException trouble() {
        return new SyncException(500, "The phone service is having trouble. Try again in a few minutes.");
    }

    private static SyncException unreadable(Exception e) {
        log.error("Mobile Access failed", e);
        return new SyncException(0, "The key for Mobile Access can't be read. Turn Mobile Access off and on, then pair your phone again.");
    }
}
