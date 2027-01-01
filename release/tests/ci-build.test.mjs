// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { spawnSync } from 'node:child_process';

const script = resolve('scripts/ci-build.sh');
function run(token, optional) {
  const dir = mkdtempSync(join(tmpdir(), 'ci-build-'));
  try {
    writeFileSync(join(dir, 'mvnw'), '#!/usr/bin/env bash\nprintf "%s\\n" "$@" "JAVA_TOOL_OPTIONS=$JAVA_TOOL_OPTIONS" "MAVEN_OPTS=$MAVEN_OPTS"\n', { mode: 0o755 });
    return spawnSync('bash', [script], {
      cwd: dir, encoding: 'utf8',
      env: {
        ...process.env, SONAR_OPTIONAL: optional, SONAR_TOKEN: token,
        JAVA_TOOL_OPTIONS: '-Dfile.encoding=UTF-8', MAVEN_OPTS: '-Xmx2g',
      },
    });
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test('builds with four threads and appends distinct JVM compilation limits for forks and Maven', () => {
  const result = run('', 'true');
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /^-T4$/m);
  assert.match(result.stdout, /^JAVA_TOOL_OPTIONS=-Dfile\.encoding=UTF-8 -XX:TieredStopAtLevel=1$/m);
  assert.match(result.stdout, /^MAVEN_OPTS=-Xmx2g -XX:TieredStopAtLevel=4$/m);
});

test('fork and Dependabot pull requests run verification without analysis when the token is unavailable', () => {
  const result = run('', 'true');
  assert.equal(result.status, 0);
  assert.match(result.stdout, /clean\nverify\n/);
  assert.doesNotMatch(result.stdout, /sonar/);
});

test('main and trusted pull requests analyze in the same invocation after verification', () => {
  const result = run('test-token', 'false');
  assert.equal(result.status, 0);
  assert.match(result.stdout, /clean\nverify\norg\.sonarsource\.scanner\.maven:sonar-maven-plugin:5\.5\.0\.6356:sonar\n/);
  assert.match(result.stdout, /-Dsonar\.projectKey=vertiquehq_vertique/);
  assert.match(result.stdout, /-Dsonar\.organization=vertiquehq/);
  assert.match(result.stdout, /-Dsonar\.coverage\.jacoco\.xmlReportPaths=.*\/vertique-coverage-report\/target\/site\/jacoco-aggregate\/jacoco\.xml/);
  assert.doesNotMatch(result.stdout, /test-token/);
});

test('main and trusted pull requests fail when the token is missing', () => {
  const result = run('', 'false');
  assert.notEqual(result.status, 0);
  assert.match(result.stderr, /SONAR_TOKEN is required/);
});
