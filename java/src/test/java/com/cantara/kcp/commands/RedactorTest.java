package com.cantara.kcp.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Credentials never reach ~/.kcp/events.jsonl. One fixture (redaction-cases.json) is run through
 * the Java Redactor AND through the real bin/post-hook.sh, which redacts with the same rules in
 * Python: a rule changed in one place only fails here.
 */
class RedactorTest {

    @TempDir
    Path home;

    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode cases() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/redaction-cases.json")) {
            return mapper.readTree(in);
        }
    }

    @TestFactory
    List<DynamicTest> java_redactor() throws Exception {
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode c : cases()) {
            tests.add(DynamicTest.dynamicTest(c.path("why").asText(),
                    () -> assertEquals(c.path("out").asText(), Redactor.redact(c.path("in").asText()))));
        }
        return tests;
    }

    @TestFactory
    List<DynamicTest> post_hook_sh_writes_the_same() throws Exception {
        Path script = Path.of("..", "bin", "post-hook.sh").toAbsolutePath().normalize();
        List<DynamicTest> tests = new ArrayList<>();
        int i = 0;
        for (JsonNode c : cases()) {
            int n = i++;
            tests.add(DynamicTest.dynamicTest("post-hook.sh: " + c.path("why").asText(), () -> {
                Assumptions.assumeTrue(Files.isRegularFile(script), "bin/post-hook.sh not found");
                Assumptions.assumeTrue(onPath("python3") && onPath("bash"), "needs bash and python3");
                Path h = home.resolve("h" + n);
                Files.createDirectories(h.resolve(".kcp"));
                var input = mapper.createObjectNode();
                input.put("session_id", "s");
                input.put("tool_name", "Bash");
                input.set("tool_input", mapper.createObjectNode().put("command", c.path("in").asText()));
                input.set("tool_response", mapper.createObjectNode().put("stdout", c.path("in").asText()));
                var pb = new ProcessBuilder("bash", script.toString());
                pb.environment().put("HOME", h.toString());
                pb.redirectErrorStream(true);
                Process p = pb.start();
                p.getOutputStream().write(mapper.writeValueAsBytes(input));
                p.getOutputStream().close();
                assertTrue(p.waitFor(20, TimeUnit.SECONDS), "post-hook.sh did not finish");
                List<String> lines = Files.readAllLines(h.resolve(".kcp/events.jsonl"), StandardCharsets.UTF_8);
                assertEquals(1, lines.size());
                JsonNode ev = mapper.readTree(lines.get(0));
                assertEquals(c.path("out").asText(), ev.path("command").asText(), "command");
                String preview = ev.path("output_preview").asText();
                String expected = c.path("out").asText();
                assertEquals(expected.length() > 200 ? expected.substring(0, 200) : expected,
                        preview.endsWith("...") ? preview.substring(0, preview.length() - 3) : preview, "output_preview");
                String debug = Files.readString(h.resolve(".kcp/post-hook-debug.log"));
                for (String secret : List.of("abcdefgh12345678", "zzzzzzzzzzzzzzzz", "hunter2", "AKIAIOSFODNN7EXAMPLE", "b3BlbnNz")) {
                    assertFalse(debug.contains(secret), "debug log leaks " + secret + ": " + debug);
                }
            }));
        }
        return tests;
    }

    private static boolean onPath(String exe) {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(java.io.File.pathSeparator)) {
            if (Files.isExecutable(Path.of(dir, exe))) return true;
        }
        return false;
    }
}
