package com.cantara.kcp.commands;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A check that cannot reach GitHub must not read as "up to date". It used to cache the INSTALLED
 * version as the latest, and the 24h window then hid a real release for a day.
 */
class UpdateCheckerTest {

    @TempDir
    Path dir;

    private final ObjectMapper mapper = new ObjectMapper();

    private UpdateChecker checker(Path cache, Map<String, String> answers) {
        return new UpdateChecker(cache, answers::get); // a repo missing from the map = unreachable
    }

    @Test
    void a_successful_check_caches_both_versions_and_waits_a_day() throws Exception {
        Path cache = dir.resolve("last-update-check");
        var v = checker(cache, Map.of(UpdateChecker.CMD_REPO, "0.30.2", UpdateChecker.MEM_REPO, "0.41.1"))
                .checkNow("0.30.1", "0.41.1");
        assertEquals("0.30.2", v.latestCommands());
        assertTrue(v.commandsOutdated());
        var c = mapper.readTree(cache.toFile());
        assertEquals("0.30.2", c.path("latestCommands").asText());
        assertTrue(Instant.parse(c.path("checkedAt").asText()).isAfter(Instant.now().minusSeconds(60)));
    }

    @Test
    void an_unreachable_github_never_caches_the_installed_version_as_the_latest() throws Exception {
        Path cache = dir.resolve("last-update-check");
        var v = checker(cache, Map.of()).checkNow("0.30.1", "0.41.1");
        assertNull(v.latestCommands(), "unknown, not the installed 0.30.1");
        assertNull(v.latestMemory());
        assertFalse(v.anyOutdated());
        var c = mapper.readTree(cache.toFile());
        assertTrue(c.path("latestCommands").isMissingNode(), "no version is written when none is known: " + c);
        assertTrue(c.path("latestMemory").isMissingNode());
    }

    @Test
    void a_failed_fetch_keeps_what_an_earlier_check_found() throws Exception {
        Path cache = dir.resolve("last-update-check");
        Files.writeString(cache, "{\"checkedAt\":\"2026-12-01T00:00:00Z\",\"latestCommands\":\"0.30.2\",\"latestMemory\":\"0.41.1\"}");
        var v = checker(cache, Map.of(UpdateChecker.MEM_REPO, "0.41.2")).checkNow("0.30.1", "0.41.1");
        assertEquals("0.30.2", v.latestCommands(), "kept from the earlier check");
        assertTrue(v.commandsOutdated(), "so the real update is still reported");
        assertEquals("0.41.2", v.latestMemory(), "the fetch that worked is used");
    }

    @Test
    void after_a_partial_failure_the_next_check_comes_within_the_retry_not_a_day() throws Exception {
        Path cache = dir.resolve("last-update-check");
        checker(cache, Map.of(UpdateChecker.MEM_REPO, "0.41.1")).checkNow("0.30.1", "0.41.1");
        Instant checkedAt = Instant.parse(mapper.readTree(cache.toFile()).path("checkedAt").asText());
        Instant nextDue = checkedAt.plus(Duration.ofHours(24));
        Instant now = Instant.now();
        assertTrue(nextDue.isAfter(now.plus(UpdateChecker.RETRY).minusSeconds(60))
                        && nextDue.isBefore(now.plus(UpdateChecker.RETRY).plusSeconds(60)),
                "due again after about " + UpdateChecker.RETRY + ", got " + Duration.between(now, nextDue));
        // And within that window checkIfDue uses the cache rather than asking again.
        var counted = new int[1];
        var v = new UpdateChecker(cache, r -> { counted[0]++; return null; }).checkIfDue("0.30.1", "0.41.1");
        assertEquals(0, counted[0]);
        assertFalse(v.anyOutdated());
    }
}
