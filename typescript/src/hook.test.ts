import { describe, it, expect, beforeEach } from 'vitest';
import { mkdirSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { buildHookOutput, exitStatusMatters } from './hook.js';
import { resolveBundled } from './resolver.js';
import type { CommandManifest } from './model.js';

// The hook must never make Claude Code's permission decision: "allow" skips the permission prompt
// for the whole command, and only the first segment is parsed, so "jq . f; rm -rf x" ran unasked.
// ps is the example: it is filtered, and its exit status does not matter (diff's does, so it was
// replaced here when exit_status_matters arrived).
const manifest = (enableFilter: boolean, command = 'ps', exitStatus?: boolean): CommandManifest =>
  ({
    command,
    description: 'report a snapshot of the current processes',
    syntax: { usage: `${command} [options]`, key_flags: [] },
    output_schema: enableFilter
      ? { enable_filter: true, ...(exitStatus === undefined ? {} : { exit_status_matters: exitStatus }) }
      : undefined,
  }) as unknown as CommandManifest;

// A stand-in for an installed ~/.kcp/kcp-filter.
const installFilter = (dir: string): string => {
  mkdirSync(dir, { recursive: true });
  const f = join(dir, 'kcp-filter');
  writeFileSync(f, '#!/bin/sh\ncat\n', { mode: 0o755 });
  return f;
};

describe('buildHookOutput', () => {
  let tmp: string;
  let filter: string;
  beforeEach(() => {
    tmp = mkdtempSync(join(tmpdir(), 'kcp-hook-'));
    filter = installFilter(join(tmp, '.kcp'));
  });

  it('adds context but makes no permission decision, even for a compound command', () => {
    const out = buildHookOutput('ps aux; rm -rf /tmp/x', 'ps', manifest(false), filter);
    expect(out.hookSpecificOutput).not.toHaveProperty('permissionDecision');
    expect(out.hookSpecificOutput.additionalContext).toContain('ps');
    expect(out.hookSpecificOutput).not.toHaveProperty('updatedInput');
  });

  it('pipes a filtered command into kcp-filter, not curl or node', () => {
    const out = buildHookOutput('ps aux', 'ps', manifest(true), filter);
    expect(out.hookSpecificOutput).not.toHaveProperty('permissionDecision');
    expect(out.hookSpecificOutput.updatedInput).toEqual({ command: `ps aux | ${filter} ps 7734` });
  });

  it('leaves the command unfiltered when the filter path would need quoting', () => {
    const spaced = installFilter(join(tmp, 'a user', '.kcp'));
    const out = buildHookOutput('ps aux', 'ps', manifest(true), spaced);
    expect(out.hookSpecificOutput).not.toHaveProperty('updatedInput');
  });

  it('leaves the command unfiltered when the filter is not installed', () => {
    const out = buildHookOutput('ps aux', 'ps', manifest(true), join(tmp, 'nowhere', 'kcp-filter'));
    expect(out.hookSpecificOutput).not.toHaveProperty('updatedInput');
  });

  it('never filters a command whose exit status matters: a failure must not read as success', () => {
    const out = buildHookOutput('mvn -q test', 'mvn', manifest(true, 'mvn', true), filter);
    expect(out.hookSpecificOutput).not.toHaveProperty('updatedInput');
    expect(out.hookSpecificOutput.additionalContext).toContain('mvn');
  });

  it('a copy that does not say falls back to the bundled manifest (copies made before the field lack it)', () => {
    const bundled = (k: string) => (k === 'mvn' ? manifest(true, 'mvn', true) : null);
    expect(exitStatusMatters(manifest(true, 'mvn'), 'mvn', bundled)).toBe(true);
    expect(exitStatusMatters(manifest(true, 'ps'), 'ps', bundled)).toBe(false);
    const out = buildHookOutput('mvn -q test', 'mvn', manifest(true, 'mvn'), filter, 7734, bundled);
    expect(out.hookSpecificOutput).not.toHaveProperty('updatedInput');
  });

  it('a manifest that says wins either way', () => {
    const bundledTrue = () => manifest(true, 'x', true);
    expect(exitStatusMatters(manifest(true, 'x', false), 'x', bundledTrue)).toBe(false);
    expect(exitStatusMatters(manifest(true, 'x', true), 'x', () => null)).toBe(true);
  });
});

describe('bundled manifests', () => {
  it('mark builds, tests and searches, and leave listings filtered', () => {
    for (const k of ['mvn', 'npm', 'grep', 'rg', 'diff', 'pytest', 'go-test', 'cargo', 'terraform', 'make']) {
      expect(resolveBundled(k)?.output_schema?.exit_status_matters, k).toBe(true);
    }
    for (const k of ['ps', 'find', 'ls', 'df', 'git-log', 'journalctl', 'docker-ps']) {
      const m = resolveBundled(k);
      expect(m?.output_schema?.enable_filter, k).toBe(true);
      expect(m?.output_schema?.exit_status_matters, k).toBeUndefined();
    }
  });
});
