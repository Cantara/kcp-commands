package com.cantara.kcp.commands;

import com.cantara.kcp.commands.model.CommandFlag;
import com.cantara.kcp.commands.model.CommandManifest;
import com.cantara.kcp.commands.model.ParsedCommand;
import com.cantara.kcp.commands.model.PreferredInvocation;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * HTTP handler for POST /hook
 *
 * Receives the Claude Code PreToolUse hook JSON, processes it through the
 * manifest resolver, and returns a hookSpecificOutput response.
 *
 * On exit 0 (success) with JSON output, Claude Code injects additionalContext
 * into Claude's context before the tool runs, and optionally modifies the
 * command via updatedInput (Phase B filtering).
 *
 * The reply never carries a permissionDecision. "allow" would skip Claude Code's
 * permission prompt for the whole command, and the parser only reads the first
 * segment, so "jq . f; rm -rf x" would run unasked. Whether a command may run is
 * left to the user's permission rules, which Claude Code checks against the
 * rewritten command. The filter rewrite therefore pipes into kcp-filter, a
 * dedicated command the installer allows by its full path, and never into curl.
 */
public class HookHandler implements HttpHandler {

    private final ManifestResolver resolver;
    private final ManifestGenerator generator;
    private final SuppressionList suppressionList;
    private final ObjectMapper mapper;
    private final int port;
    private final String filterCommand;

    /** The filter command the installer puts in place: ~/.kcp/kcp-filter. */
    static String defaultFilterCommand() {
        return Path.of(System.getProperty("user.home"), ".kcp", "kcp-filter").toString();
    }

    /** Backwards-compatible constructor — uses default suppression list. */
    public HookHandler(ManifestResolver resolver, ManifestGenerator generator, int port) {
        this(resolver, generator, port, new SuppressionList(
                Path.of(System.getProperty("user.home"), ".kcp")));
    }

    public HookHandler(ManifestResolver resolver, ManifestGenerator generator, int port,
                        SuppressionList suppressionList) {
        this(resolver, generator, port, suppressionList, defaultFilterCommand());
    }

    public HookHandler(ManifestResolver resolver, ManifestGenerator generator, int port,
                        SuppressionList suppressionList, String filterCommand) {
        this.resolver = resolver;
        this.generator = generator;
        this.suppressionList = suppressionList;
        this.mapper = new ObjectMapper();
        this.port = port;
        this.filterCommand = filterCommand;
    }

    /**
     * The command piped through the filter, or null when it cannot be written safely: a filter path
     * containing whitespace would need quoting, and a quoted path no longer matches the allow rule;
     * and a filter that is not installed (a jar updated without re-running the installer) would turn
     * every filtered command into "command not found" and lose its output.
     */
    String filtered(String command, String key) {
        if (filterCommand == null || filterCommand.isBlank() || filterCommand.matches(".*\\s.*")
                || !Files.isExecutable(Path.of(filterCommand))) {
            return null;
        }
        return command + " | " + filterCommand + " " + key + " " + port;
    }

    /**
     * Does the caller rely on this command's exit status? Then its output is not filtered.
     *
     * In "cmd | kcp-filter …" the shell reports the filter's exit status, not the command's, so a
     * failing build, test run or grep with no match would read as a success. Keeping the status needs
     * a wrapper ("set -o pipefail; …"), and any wrapper adds a command part the user's permission
     * rules must allow, which brings back the prompts kcp-filter exists to avoid. So a command whose
     * status matters is left alone: it loses the trimming, never the truth about whether it worked.
     *
     * The first manifest that says so (output_schema.exit_status_matters) decides. A project or
     * user-level copy that does not say falls back to the bundled manifest for the same key, because
     * copies written before the field existed (e.g. by DeviationDetector) lack it. Unsaid = false.
     */
    boolean exitStatusMatters(CommandManifest manifest, String key) {
        var schema = manifest.outputSchema();
        if (schema != null && schema.exitStatusMatters() != null) return schema.exitStatusMatters();
        CommandManifest bundled = resolver.resolveBundled(key);
        return bundled != null && bundled.outputSchema() != null
                && Boolean.TRUE.equals(bundled.outputSchema().exitStatusMatters());
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        byte[] body = exchange.getRequestBody().readAllBytes();
        JsonNode input;
        try {
            input = mapper.readTree(body);
        } catch (Exception e) {
            sendEmpty(exchange);
            return;
        }

        // Only intercept Bash tool calls
        if (!"Bash".equals(input.path("tool_name").asText())) {
            sendEmpty(exchange);
            return;
        }

        String command = input.path("tool_input").path("command").asText();
        if (command.isBlank()) {
            sendEmpty(exchange);
            return;
        }

        // Extract session context for event logging (available in Claude Code hook JSON)
        String sessionId  = input.path("session_id").asText("");
        String projectDir = input.path("cwd").asText("");

        ParsedCommand parsed = CommandParser.parse(command);
        if (parsed == null) {
            EventLogger.log(sessionId, projectDir, command, null, null);
            sendEmpty(exchange);
            return;
        }

        // Suppression: well-known commands skip Phase A (no context injection).
        // But check for Phase B filter-only path if the manifest has enableFilter=true.
        if (suppressionList.isSuppressed(parsed.cmd(), parsed.subcommand())) {
            if (CommandParser.isFilterable(command)) {
                CommandManifest filterManifest = resolver.resolve(parsed.key());
                if (filterManifest == null && parsed.subcommand() != null) {
                    filterManifest = resolver.resolve(parsed.cmd());
                }
                // Note: never call generator.generate() for suppressed commands
                if (filterManifest != null) {
                    var schema = filterManifest.outputSchema();
                    String resolvedKey = filterManifest.subcommand() != null
                            ? filterManifest.command() + "-" + filterManifest.subcommand()
                            : filterManifest.command();
                    if (schema != null && schema.enableFilter() && !exitStatusMatters(filterManifest, resolvedKey)) {
                        String manifestVersion = resolver.resolveHash(parsed.key());
                        if (manifestVersion == null && parsed.subcommand() != null) {
                            manifestVersion = resolver.resolveHash(parsed.cmd());
                        }
                        ObjectNode filterOnly = buildFilterOnlyResponse(resolvedKey, command);
                        if (filterOnly != null) {
                            EventLogger.log(sessionId, projectDir, command, "FILTER:" + resolvedKey, manifestVersion);
                            UsageLogger.logFilter(sessionId, projectDir, resolvedKey);
                            sendResponse(exchange, filterOnly);
                            return;
                        }
                    }
                }
            }
            EventLogger.log(sessionId, projectDir, command, "SUPPRESSED", null);
            sendEmpty(exchange);
            return;
        }

        // Compound-key lookup first, then fall back to simple key (e.g. git-log → git)
        CommandManifest manifest = resolver.resolve(parsed.key());
        if (manifest == null && parsed.subcommand() != null) {
            manifest = resolver.resolve(parsed.cmd());
        }
        if (manifest == null) {
            manifest = generator.generate(parsed.cmd(), parsed.subcommand());
        }

        // Derive the canonical manifest key (matches /filter/{key} naming convention)
        String manifestKey = null;
        if (manifest != null) {
            manifestKey = manifest.subcommand() != null
                    ? manifest.command() + "-" + manifest.subcommand()
                    : manifest.command();
        }

        // Resolve manifest version hash — same compound/simple key fallback as manifest resolution.
        // Generated manifests (no file on disk) yield null.
        String manifestVersion = resolver.resolveHash(parsed.key());
        if (manifestVersion == null && parsed.subcommand() != null) {
            manifestVersion = resolver.resolveHash(parsed.cmd());
        }

        // Log event asynchronously — always, regardless of manifest resolution outcome
        EventLogger.log(sessionId, projectDir, command, manifestKey, manifestVersion);

        if (manifest == null) {
            sendEmpty(exchange);
            return;
        }

        UsageLogger.logInject(sessionId, projectDir, manifestKey,
                buildAdditionalContext(manifest).length());
        sendResponse(exchange, buildResponse(manifest, command, parsed));
    }

    private ObjectNode buildResponse(CommandManifest manifest, String command, ParsedCommand parsed) {
        String additionalContext = buildAdditionalContext(manifest);

        ObjectNode hookOutput = mapper.createObjectNode();
        hookOutput.put("hookEventName", "PreToolUse");
        hookOutput.put("additionalContext", additionalContext);

        // Phase B: pipe through kcp-filter, which posts to the daemon's /filter/{key} endpoint.
        // Use the manifest's own key (derived from command + optional subcommand) rather than
        // parsed.key(), because the compound-to-simple fallback may have resolved a simpler key.
        // e.g. "ps aux" → parsed.key()="ps-aux" but manifest.command()="ps", subcommand=null → "ps"
        var schema = manifest.outputSchema();
        String resolvedKey = manifest.subcommand() != null
                ? manifest.command() + "-" + manifest.subcommand()
                : manifest.command();
        if (schema != null && schema.enableFilter() && CommandParser.isFilterable(command)
                && !exitStatusMatters(manifest, resolvedKey)) {
            String wrapped = filtered(command, resolvedKey);
            if (wrapped != null) {
                ObjectNode updatedInput = mapper.createObjectNode();
                updatedInput.put("command", wrapped);
                hookOutput.set("updatedInput", updatedInput);
            }
        }

        ObjectNode response = mapper.createObjectNode();
        response.set("hookSpecificOutput", hookOutput);
        return response;
    }

    private String buildAdditionalContext(CommandManifest manifest) {
        StringBuilder sb = new StringBuilder();

        String name = manifest.subcommand() != null
                ? manifest.command() + " " + manifest.subcommand()
                : manifest.command();

        sb.append("[kcp] ").append(name).append(": ").append(manifest.description()).append('\n');

        if (manifest.usage() != null) {
            sb.append("Usage: ").append(manifest.usage()).append('\n');
        }

        var flags = manifest.keyFlags();
        if (!flags.isEmpty()) {
            sb.append("Key flags:\n");
            flags.stream().limit(5).forEach(f -> {
                sb.append("  ").append(f.flag()).append(": ").append(f.description());
                if (f.useWhen() != null) sb.append("  → ").append(f.useWhen());
                sb.append('\n');
            });
        }

        var prefs = manifest.preferredInvocations();
        if (!prefs.isEmpty()) {
            sb.append("Prefer:\n");
            prefs.stream().limit(3).forEach(p ->
                    sb.append("  ").append(p.invocation())
                            .append("  # ").append(p.useWhen()).append('\n'));
        }

        if (manifest.generated()) {
            sb.append("(auto-generated manifest — improve it at ~/.kcp/commands/)\n");
        }

        return sb.toString().trim();
    }

    /**
     * Build a Phase B filter-only response — no additionalContext, just updatedInput
     * that pipes the command output through the filter endpoint.
     * Used for suppressed commands where Claude needs no guidance but output can be trimmed.
     */
    private ObjectNode buildFilterOnlyResponse(String resolvedKey, String command) {
        String wrapped = filtered(command, resolvedKey);
        if (wrapped == null) {
            return null;
        }

        ObjectNode hookOutput = mapper.createObjectNode();
        hookOutput.put("hookEventName", "PreToolUse");

        ObjectNode updatedInput = mapper.createObjectNode();
        updatedInput.put("command", wrapped);
        hookOutput.set("updatedInput", updatedInput);

        ObjectNode response = mapper.createObjectNode();
        response.set("hookSpecificOutput", hookOutput);
        return response;
    }

    /** Send a 204 No Content — tells the hook client to let the tool run unchanged. */
    private void sendEmpty(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
    }

    private void sendResponse(HttpExchange exchange, ObjectNode response) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(response);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
