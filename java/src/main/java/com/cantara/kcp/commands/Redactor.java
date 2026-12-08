package com.cantara.kcp.commands;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Removes credential-shaped values from text before it is written to ~/.kcp/events.jsonl.
 *
 * Every Bash command an agent runs is logged there, and bin/post-hook.sh adds a preview of its
 * output. A command like {@code VARDE_TOKEN=vrd_… varde call …}, or a tool that prints a token once
 * ("Token (shown once): …"), would otherwise put a live secret in a plain file nobody reviews.
 *
 * bin/post-hook.sh applies the SAME rules in Python. Both are tested against one fixture
 * (src/test/resources/redaction-cases.json): a change to one that is not made in the other fails.
 */
public final class Redactor {

    private record Rule(Pattern pattern, String replacement) {}

    private static final List<Rule> RULES = List.of(
            // A PEM private key, through its END line (or the end of the text, if it was cut off).
            new Rule(Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?(?:-----END [A-Z ]*PRIVATE KEY-----|$)"),
                    "[REDACTED private key]"),
            // Tokens with a known prefix: Varde, GitHub, Anthropic, Slack, GitLab.
            new Rule(Pattern.compile("\\b(vrd_|github_pat_|gh[pousr]_|sk-ant-|xox[abprs]-|glpat-)[A-Za-z0-9_\\-]{8,}"),
                    "$1[REDACTED]"),
            // AWS access key ids.
            new Rule(Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b"), "AKIA[REDACTED]"),
            // Bearer tokens, in a header or on their own.
            new Rule(Pattern.compile("(?i)(\\bbearer\\s+)[A-Za-z0-9._~+/=\\-]{12,}"), "$1[REDACTED]"),
            // A password embedded in a URL: scheme://user:password@host
            new Rule(Pattern.compile("(://[^/\\s:@]+:)[^@\\s/]+@"), "$1[REDACTED]@"),
            // NAME=value or NAME: value where the name says it is a secret. A name ending in
            // _FILE, _PATH, _DIR or _URL holds where the secret is, not the secret: kept.
            new Rule(Pattern.compile("(?i)\\b([A-Z0-9_]*(?:TOKEN|SECRET|PASSWORD|PASSWD|API_?KEY)(?!_?(?:FILE|PATH|DIR|URL)\\b)[A-Z0-9_]*\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s\"']+)"),
                    "$1[REDACTED]")
    );

    private Redactor() {}

    /** The text with every credential-shaped value replaced; null stays null. */
    public static String redact(String text) {
        if (text == null || text.isEmpty()) return text;
        String out = text;
        for (Rule r : RULES) out = r.pattern().matcher(out).replaceAll(r.replacement());
        return out;
    }
}
