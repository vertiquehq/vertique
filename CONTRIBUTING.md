<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# Contributing to Vertique

Thank you for contributing to Vertique.

## Local verification

The full build and its integration tests need:

- a JDK at `pom.xml`'s `<java.version>` (Java 21) or later (CI builds on JDK 25; the compiled
  bytecode still targets Java 21);
- Go at the version the MCP Go interop fixture's `go.mod` requires (1.25);
- Node.js 22 or later with npm, for the MCP TypeScript interop and conformance tests;
- a running Docker-compatible engine, for the Testcontainers-based integration tests.
  Testcontainers finds Docker Desktop and Docker Engine by itself; Podman, Colima,
  and similar engines need `DOCKER_HOST` set to their API socket (see
  [Testcontainers' supported environments](https://java.testcontainers.org/supported_docker_environment/)).

The MCP interop tests download their pinned Go modules and npm packages, so the
full build also needs network access. Check the tools with:

```bash
scripts/doctor.sh
```

It inspects the effective tools rather than any installer or version manager. It
also catches a `JAVA_HOME` that a Java version manager points at a missing JDK,
which otherwise fails only the nested Maven builds of the integration tests, and
an engine the `docker` CLI reaches only through a Docker context, which
Testcontainers does not use. CI runs the same check before every build, so a
failing "Verify build prerequisites" step reports what `scripts/doctor.sh` would
report locally.

Before submitting a change, run:

```bash
./mvnw -ntp clean verify
./mvnw -ntp spotless:check
```

Use `./mvnw -ntp spotless:apply` to apply the project formatter.

## Running integration suites

The Job PostgreSQL, Inbox Outbox PostgreSQL, Workflow PostgreSQL and Workflow
Kafka integration tests run in separate Maven modules. This lets Maven compile
downstream modules while those tests run. A full `clean verify` runs all four.
For a focused build, select the integration module with `-am` to include the
production module and its unit tests. For example, run

```bash
./mvnw -ntp -pl :vertique-workflow-postgresql-integration-tests -am verify
```

The other suite IDs are `vertique-job-postgresql-integration-tests`,
`vertique-inbox-outbox-postgresql-integration-tests` and
`vertique-workflow-kafka-integration-tests`. Selecting just the production
module with `-am` omits its downstream integration suite.

## Mutation testing (advisory)

Pull requests that change production Java get a non-required "Mutation
(advisory)" check. For classes in the pilot modules (listed in
`scripts/pit-pr-scope.mjs`) it runs [PIT](https://pitest.org) on added lines in
production classes and lists the mutants that no unit test detects. It never
blocks a merge. Each pilot
module the change touches runs as its own job with its own time limit and class
budget. For each listed
mutant, add an assertion that fails when the line changes as described, or say
in the review why the mutant cannot change behavior.

Run the same analysis locally before pushing:

```bash
bash scripts/pit-pr-scope.sh --sandbox
```

It compares against `origin/main`; from a fork, pass `--base upstream/main`.
Add `--module <module>` to mutate one pilot module only, as CI does.

The advisory job and Docker sandbox filter mutations before running tests.
Set `PIT_CHANGED_LINES=false` for a whole-class report including unchanged lines.

PIT executes mutated code for real, including code that deletes files. The
sandbox runs it in a throwaway Docker container against a snapshot of your
checkout. Without Docker, omit `--sandbox` to run whole classes only in a
disposable checkout, never as root.

## Change scope

- Keep module boundaries intact and dependencies explicit.
- Include tests for behavior changes and defect fixes.
- Update the owning module's `src/main/resources/META-INF/vertique/module.md` when
  public behavior, configuration, wiring, or constraints change.
- Keep unrelated refactoring out of the same change.

## Commits and pull requests

Use Conventional Commits:

```text
<type>(<scope>): <description>
```

Supported types are `feat`, `fix`, `refactor`, `test`, `docs`, `build`, `chore`,
`style`, `perf`, `ci`, and `revert`.

Open changes through a pull request. Maintainers may request focused tests,
documentation updates, or a clean full build before merging.

CI skips the full build only for pull requests whose every changed path is
non-executable prose (`CONTRIBUTING.md`, `SECURITY.md`, `LICENSES/`,
`NOTICE`). Everything else — including `README.md`, `docs/`, and packaged
`module.md` resources, which integration tests assert on — runs the full
build and test suite.

## Releases

Tags in this repository do not publish artifacts. Release orchestration and
publication credentials are maintainer-controlled outside this repository.

Attached test JARs (`-tests.jar`, `-test-sources.jar`, `-test-javadoc.jar`)
are not a published surface. A few modules attach one so sibling modules can
share test fixtures inside this reactor. The release staging never selects
them for deployment, and `node release/verify-publication.mjs --verify-staged`
fails on a staged repository that contains one. Keep that fixture code
unpublished; anything users should have belongs in a dedicated `*-test` module.
