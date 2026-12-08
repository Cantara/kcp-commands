package com.cantara.kcp.commands;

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
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for the filter-only path for suppressed commands.
 *
 * Suppressed commands with enableFilter=true get Phase B output filtering
 * (updatedInput wrapped with curl pipe) but NO Phase A context injection.
 * Suppressed commands with enableFilter=false (or no manifest) still get 204.
 */
class HookHandlerFilterOnlyTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private int port;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        port = server.getAddress().getPort();

        Path kcpDir = tempDir.resolve(".kcp");
        Files.createDirectories(kcpDir.resolve("commands"));

        var resolver = new ManifestResolver();
        var generator = new NoOpGenerator();
        var suppressionList = new SuppressionList(kcpDir);
        var handler = new HookHandler(resolver, generator, port, suppressionList, TestFilters.installed(kcpDir));

        server.createContext("/hook", handler);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void suppressed_find_with_filter_returns_200_with_pipe() throws Exception {
        // find has enableFilter: true
        var resp = post("find . -name '*.java'");
        assertEquals(200, resp.statusCode());
        var hookOut = mapper.readTree(resp.body()).path("hookSpecificOutput");
        assertTrue(hookOut.path("updatedInput").path("command").asText().contains("kcp-filter find "),
                "find should be piped through kcp-filter with its key");
        assertTrue(hookOut.path("additionalContext").isMissingNode() || hookOut.path("additionalContext").isNull(),
                "no context should be injected for filter-only path");
    }

    @Test
    void suppressed_command_with_redirect_skips_filter() throws Exception {
        // Commands with > redirect are not filterable — should stay 204
        int status = postStatus("find . -name '*.java' > output.txt");
        assertEquals(204, status, "redirect makes command non-filterable → 204");
    }

    @Test
    void suppressed_ssh_no_filter_returns_204() throws Exception {
        // ssh is suppressed and has no enableFilter manifest
        int status = postStatus("ssh user@host ls");
        assertEquals(204, status, "ssh has no filter manifest → pure suppression");
    }

    @Test
    void suppressed_curl_no_filter_returns_204() throws Exception {
        // curl is suppressed and its manifest has enableFilter: false
        int status = postStatus("curl -s https://example.com");
        assertEquals(204, status, "curl is suppressed with no filter → 204");
    }

    @Test
    void filter_only_response_leaves_permission_to_the_user() throws Exception {
        // find, not grep: grep's exit status matters, so it is no longer filtered (HookHandlerExitStatusTest).
        var resp = post("find . -name '*.java'");
        assertEquals(200, resp.statusCode());
        var hookOut = mapper.readTree(resp.body()).path("hookSpecificOutput");
        assertTrue(hookOut.path("permissionDecision").isMissingNode(),
                "filter-only response must not make a permission decision");
    }

    @Test
    void filter_path_with_whitespace_is_not_used() throws Exception {
        // A quoted path would no longer match the allow rule, so the command runs unfiltered instead.
        String spaced = TestFilters.installed(tempDir.resolve("a user").resolve(".kcp"));
        assertNull(handlerWith(spaced).filtered("find .", "find"));
        String plain = TestFilters.installed(tempDir.resolve("plain").resolve(".kcp"));
        assertEquals("find . | " + plain + " find " + port, handlerWith(plain).filtered("find .", "find"));
    }

    @Test
    void filter_that_is_not_installed_is_not_used() throws Exception {
        // A daemon updated without re-running the installer must not pipe into a missing command,
        // which would lose the output: the command then runs unfiltered.
        String missing = tempDir.resolve("nowhere").resolve(".kcp").resolve("kcp-filter").toString();
        assertNull(handlerWith(missing).filtered("find .", "find"));
    }

    private HookHandler handlerWith(String filterCommand) {
        return new HookHandler(new ManifestResolver(), new NoOpGenerator(), port,
                new SuppressionList(tempDir.resolve(".kcp")), filterCommand);
    }

    @Test
    void filter_only_pipe_uses_correct_port() throws Exception {
        var resp = post("find /src -name '*.go'");
        if (resp.statusCode() == 200) {
            var cmd = mapper.readTree(resp.body())
                    .path("hookSpecificOutput")
                    .path("updatedInput")
                    .path("command").asText();
            assertTrue(cmd.endsWith(" " + port),
                    "kcp-filter should be given the daemon's own port");
        }
    }

    private HttpResponse<String> post(String command) throws Exception {
        var input = mapper.createObjectNode();
        input.put("tool_name", "Bash");
        input.set("tool_input", mapper.createObjectNode().put("command", command));
        input.put("session_id", "test-filter-session");
        var req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/hook"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(input)))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private int postStatus(String command) throws Exception {
        return post(command).statusCode();
    }

    private static class NoOpGenerator extends ManifestGenerator {
        @Override
        public com.cantara.kcp.commands.model.CommandManifest generate(String cmd, String subcommand) {
            return null;
        }
    }
}
