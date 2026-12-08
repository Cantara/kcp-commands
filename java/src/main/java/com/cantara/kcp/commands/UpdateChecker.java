package com.cantara.kcp.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.logging.Logger;

/**
 * Checks GitHub releases for kcp-commands and kcp-memory updates.
 * Rate-limited to once per 24h via ~/.kcp/last-update-check (shared with kcp-memory).
 */
public class UpdateChecker {

    private static final Logger   LOG      = Logger.getLogger(UpdateChecker.class.getName());
    static final         String   CMD_REPO = "Cantara/kcp-commands";
    static final         String   MEM_REPO = "Cantara/kcp-memory";
    static final         String   CMD_JAR  = "kcp-commands-daemon.jar";
    static final         String   MEM_JAR  = "kcp-memory-daemon.jar";
    private static final Path     KCP_DIR  = Path.of(System.getProperty("user.home"), ".kcp");
    private static final Duration INTERVAL = Duration.ofHours(24);
    /** After a check that could not reach GitHub for one of the repos: ask again this soon, not in 24h. */
    static final         Duration RETRY    = Duration.ofHours(1);

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient   http   = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private final Path CACHE;
    private final java.util.function.Function<String, String> fetch;

    public UpdateChecker() {
        this.CACHE = KCP_DIR.resolve("last-update-check");
        this.fetch = this::fetchLatestTag;
    }

    /** For tests: another cache file, and a fetch that returns a bare version or null (unreachable). */
    UpdateChecker(Path cache, java.util.function.Function<String, String> fetch) {
        this.CACHE = cache;
        this.fetch = fetch;
    }

    public record Versions(
        String currentCommands, String latestCommands,
        String currentMemory,   String latestMemory
    ) {
        boolean commandsOutdated() { return latestCommands != null && isNewer(latestCommands, currentCommands); }
        boolean memoryOutdated()   { return latestMemory   != null && isNewer(latestMemory,   currentMemory); }
        boolean anyOutdated()      { return commandsOutdated() || memoryOutdated(); }

        private static boolean isNewer(String latest, String current) {
            try {
                String[] l = latest.split("\\.");
                String[] c = current.split("\\.");
                for (int i = 0; i < Math.max(l.length, c.length); i++) {
                    int lv = i < l.length ? Integer.parseInt(l[i]) : 0;
                    int cv = i < c.length ? Integer.parseInt(c[i]) : 0;
                    if (lv != cv) return lv > cv;
                }
                return false;
            } catch (NumberFormatException e) {
                return !latest.equals(current);
            }
        }
    }

    /** Check with 24h rate limit. Uses cached values if within window. */
    public Versions checkIfDue(String currentCmd, String currentMem) {
        try {
            if (Files.exists(CACHE)) {
                JsonNode c = mapper.readTree(CACHE.toFile());
                String at = c.path("checkedAt").asText("");
                if (!at.isEmpty() && Instant.now().isBefore(Instant.parse(at).plus(INTERVAL))) {
                    return new Versions(
                        currentCmd, c.path("latestCommands").asText(currentCmd),
                        currentMem, c.path("latestMemory").asText(currentMem)
                    );
                }
            }
        } catch (Exception e) {
            LOG.fine("Cache read failed: " + e.getMessage());
        }
        return checkNow(currentCmd, currentMem);
    }

    /** Force fresh GitHub API check, ignoring the 24h rate limit. */
    public Versions checkNow(String currentCmd, String currentMem) {
        String latestCmd = fetch.apply(CMD_REPO);
        String latestMem = fetch.apply(MEM_REPO);
        // A fetch that failed (offline, GitHub's unauthenticated rate limit) must not read as "up to
        // date". It used to put the INSTALLED version in the cache as the latest, and the 24h window
        // then hid a real release for a day. Now it keeps what an earlier successful check found
        // (null when there is none: unknown), and the next check comes after RETRY, not INTERVAL.
        JsonNode old = readCache();
        String resolvedCmd = latestCmd != null ? latestCmd : cachedValue(old, "latestCommands");
        String resolvedMem = latestMem != null ? latestMem : cachedValue(old, "latestMemory");
        Instant now = Instant.now();
        Instant checkedAt = latestCmd != null && latestMem != null ? now : now.minus(INTERVAL).plus(RETRY);
        writeCache(resolvedCmd, resolvedMem, checkedAt);
        return new Versions(currentCmd, resolvedCmd, currentMem, resolvedMem);
    }

    private JsonNode readCache() {
        try {
            return Files.exists(CACHE) ? mapper.readTree(CACHE.toFile()) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String cachedValue(JsonNode cache, String field) {
        if (cache == null) return null;
        String v = cache.path(field).asText("");
        return v.isEmpty() ? null : v;
    }

    /** Download a JAR to ~/.kcp/ using .tmp staging and .bak for rollback. */
    public void downloadJar(String repo, String jarName) throws IOException, InterruptedException {
        String url  = "https://github.com/" + repo + "/releases/latest/download/" + jarName;
        Path target = KCP_DIR.resolve(jarName);
        Path tmp    = KCP_DIR.resolve(jarName + ".tmp");

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMinutes(5))
                .GET().build();
        HttpResponse<Path> resp = http.send(req, HttpResponse.BodyHandlers.ofFile(tmp,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING));

        if (resp.statusCode() != 200) {
            Files.deleteIfExists(tmp);
            throw new IOException("Download failed: HTTP " + resp.statusCode());
        }
        // Validate: must be a JAR/ZIP (magic bytes PK)
        try (InputStream is = Files.newInputStream(tmp)) {
            byte[] hdr = is.readNBytes(4);
            if (hdr.length < 4 || hdr[0] != 'P' || hdr[1] != 'K') {
                Files.deleteIfExists(tmp);
                throw new IOException("Downloaded file is not a valid JAR");
            }
        }
        // Backup + atomic swap
        Path bak = KCP_DIR.resolve(jarName + ".bak");
        if (Files.exists(target)) Files.move(target, bak, StandardCopyOption.REPLACE_EXISTING);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    /** Fetch latest release tag from GitHub. Returns bare version (no "v" prefix), or null on failure. */
    public String fetchLatestTag(String repo) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.github.com/repos/" + repo + "/releases/latest"))
                    .header("Accept", "application/vnd.github+json")
                    .timeout(Duration.ofSeconds(10))
                    .GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return null;
            String tag = mapper.readTree(resp.body()).path("tag_name").asText("");
            return tag.startsWith("v") ? tag.substring(1) : tag;
        } catch (Exception e) {
            LOG.fine("GitHub API unreachable for " + repo + ": " + e.getMessage());
            return null;
        }
    }

    /** An unknown latest (null) is left out of the file rather than written as a version. */
    private void writeCache(String latestCmd, String latestMem, Instant checkedAt) {
        try {
            if (CACHE.getParent() != null) Files.createDirectories(CACHE.getParent());
            ObjectNode n = mapper.createObjectNode();
            n.put("checkedAt",      checkedAt.toString());
            if (latestCmd != null) n.put("latestCommands", latestCmd);
            if (latestMem != null) n.put("latestMemory",   latestMem);
            mapper.writeValue(CACHE.toFile(), n);
        } catch (Exception e) {
            LOG.fine("Cache write failed: " + e.getMessage());
        }
    }
}
