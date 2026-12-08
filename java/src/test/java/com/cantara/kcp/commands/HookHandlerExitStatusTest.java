package com.cantara.kcp.commands;

import com.cantara.kcp.commands.model.CommandManifest;
import com.cantara.kcp.commands.model.OutputSchema;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A command whose exit status the caller relies on is never piped through kcp-filter: in
 * "cmd | kcp-filter …" the shell reports the filter's status, so a failing build, test run or a grep
 * with no match would read as success.
 */
class HookHandlerExitStatusTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private int port;
    private HookHandler handler;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        port = server.getAddress().getPort();
        Path kcpDir = tempDir.resolve(".kcp");
        Files.createDirectories(kcpDir.resolve("commands"));
        handler = new HookHandler(new ManifestResolver(), new NoOpGenerator(), port,
                new SuppressionList(kcpDir), TestFilters.installed(kcpDir));
        server.createContext("/hook", handler);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void bundled_manifests_mark_builds_tests_and_searches() {
        var bundled = new ManifestResolver();
        for (String key : List.of("mvn", "npm", "grep", "rg", "diff", "pytest", "go-test", "cargo", "terraform", "make")) {
            var m = bundled.resolveBundled(key);
            assertNotNull(m, key + " has a bundled manifest");
            assertEquals(Boolean.TRUE, m.outputSchema().exitStatusMatters(), key + " is marked");
        }
        for (String key : List.of("ps", "find", "ls", "df", "git-log", "journalctl", "docker-ps")) {
            var m = bundled.resolveBundled(key);
            assertNotNull(m, key + " has a bundled manifest");
            assertTrue(m.outputSchema().enableFilter(), key + " still filters");
            assertNull(m.outputSchema().exitStatusMatters(), key + " does not say, so it is filtered");
        }
    }

    @Test
    void a_command_whose_status_matters_is_not_rewritten() throws Exception {
        for (String command : List.of("grep -rn TODO .", "mvn -q test", "npm test", "diff a b")) {
            var resp = post(command);
            var cmd = resp.body().isEmpty() ? ""
                    : mapper.readTree(resp.body()).path("hookSpecificOutput").path("updatedInput").path("command").asText("");
            assertFalse(cmd.contains("kcp-filter"), command + " must not be piped through kcp-filter, got: " + cmd);
        }
    }

    @Test
    void a_command_whose_status_does_not_matter_is_still_filtered() throws Exception {
        var resp = post("ps aux");
        assertEquals(200, resp.statusCode());
        var cmd = mapper.readTree(resp.body()).path("hookSpecificOutput").path("updatedInput").path("command").asText();
        assertTrue(cmd.contains("kcp-filter ps "), "ps is still filtered, got: " + cmd);
    }

    @Test
    void a_copy_that_does_not_say_falls_back_to_the_bundled_manifest() {
        // A user-level copy written before the field existed (e.g. by DeviationDetector) lacks it.
        assertTrue(handler.exitStatusMatters(manifest("mvn", null), "mvn"));
        assertFalse(handler.exitStatusMatters(manifest("ps", null), "ps"));
        assertFalse(handler.exitStatusMatters(manifest("no-such-command", null), "no-such-command"), "unsaid everywhere = false");
    }

    @Test
    void a_manifest_that_says_wins_either_way() {
        assertFalse(handler.exitStatusMatters(manifest("mvn", false), "mvn"), "a copy may opt back in to filtering");
        assertTrue(handler.exitStatusMatters(manifest("ps", true), "ps"), "a copy may opt out of filtering");
    }

    @Test
    void the_parser_keeps_absent_apart_from_false() throws Exception {
        var said = ManifestParser.parse(new java.io.ByteArrayInputStream(("command: x\ndescription: d\nsyntax: {key_flags: []}\n"
                + "output_schema:\n  enable_filter: true\n  exit_status_matters: false\n").getBytes()));
        assertEquals(Boolean.FALSE, said.outputSchema().exitStatusMatters());
        var unsaid = ManifestParser.parse(new java.io.ByteArrayInputStream(("command: x\ndescription: d\nsyntax: {key_flags: []}\n"
                + "output_schema:\n  enable_filter: true\n").getBytes()));
        assertNull(unsaid.outputSchema().exitStatusMatters());
    }

    private static CommandManifest manifest(String command, Boolean exitStatusMatters) {
        return new CommandManifest(command, null, "all", "d", null, List.of(), List.of(),
                new OutputSchema(true, List.of(), 0, null, exitStatusMatters), false);
    }

    private HttpResponse<String> post(String command) throws Exception {
        var input = mapper.createObjectNode();
        input.put("tool_name", "Bash");
        input.set("tool_input", mapper.createObjectNode().put("command", command));
        input.put("session_id", "test-exit-status");
        var req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/hook"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(input)))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static class NoOpGenerator extends ManifestGenerator {
        @Override
        public CommandManifest generate(String cmd, String subcommand) {
            return null;
        }
    }
}
