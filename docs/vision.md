# Product vision: what logast is, and what it is not

This page is the boundary for new work. Before an issue becomes code, it should pass the [test at the end](#the-test-for-new-work).
If it does not, it is out of scope, or this page changes first, on purpose.

## In one sentence

**logast makes every Spring Boot service in a fleet observable in the same way, by writing the standard into the code,
and it knows the fleet well enough, from the code and deployments alone, to prove it and to answer questions about it.**

## Who it is for

- **A service team** that wants its service to log, trace, count, fail and audit the company way without a week of
  hand edits: `logast apply .`, review the diff, merge.
- **A platform team** that owns the standard for many services: one policy, one overview, a CI gate, a governed rollout.
- **Whoever is on call, and their LLM**: questions about the running system (who writes this table, what runs Monday in
  prod, what stops if this is down) answered with the file and line that says so.

## The three things it does

| | does | the result |
|---|---|---|
| **Fix** (`apply`) | the six packs: logging, tracing, metrics, resilience, errors, audit | code that compiles, a second run changes nothing, a diff a person reviews |
| **Keep** (`fleet`, `check`) | the standard across many services: scores, the call that loses the trace, the CI gate, the rollout | the fleet stays at the standard without a person checking each repo |
| **Know** (`export`, `kb`, `mcp`, `gap`) | facts from code and deployments: entrypoints, calls, topics, tables, jobs and crons, servers (databases, brokers, SFTP), deployments; `gap` reports what it could not discover | answers with sources, for people and LLMs |

**Fix and Know are the two products; Keep runs both across many services.** Know started as what Fix needed (every
entrypoint, every path, the trace across services) and is now a product of its own: the fleet's picture, for people and
LLMs. A fact still earns its place by one of: it decides what Fix writes, it shows where the fleet breaks the standard
(a lost trace, an untimed call, a server nobody's metrics cover), or it answers an operational question about how the
services connect and run.

## Principles (not up for trade)

1. **The tool decides, the LLM writes words.** What to change and where comes from analysis. An LLM fills in message
   text and answers questions over facts; it never decides what the code needs.
2. **Follow the code, never guess from names.** logast resolves what the application resolves, the way Spring does it.
   A library whose source is in the fleet (a shared starter, a module of entities) is code to follow too. Where the
   code cannot be followed, the facts say "not known" instead of guessing ([architecture](architecture.md)), and
   `logast gap` turns the miss into a report.
3. **Generic in logast, one team's setup in mappings.** A convention only one team has belongs in that team's
   `kb/mappings`, never in an extractor or rule.
4. **Every change compiles and settles.** One pass, a second apply changes nothing, the result builds. A rule that
   cannot promise that reports instead of editing.
5. **Every fact cites its source.** File and line, or the deployment that set it. No source, no fact.
6. **The person reviews a git diff.** logast never commits to a service, deploys, or changes a running system.
7. **Static only.** logast reads repositories: code, build files, configuration, charts, infrastructure code. It does
   not connect to clusters, databases, brokers or observability backends: it writes the queries (PromQL, NRQL, SPL),
   the team runs them (decided 2026-12-07; #114 closed).

## In scope

- Spring Boot 3 and 4 services on Java 17+, built with Gradle.
- The six packs, made deeper and each working on its own (`--pack X` alone gives a compiling, settled result).
- Reading what deploys and configures those services, to the depth the facts need: Helm (ConfigMaps, Secrets,
  Rollouts), Docker Compose, Terraform/Terragrunt, GitHub Actions, Ansible inventories, migrations (Flyway, TypeORM) for table names.
- Turning the instrumentation into operations: queries for the backends teams already use (PromQL, NRQL, SPL), a
  vocabulary that becomes an index template.
- The fleet page and the knowledge base over MCP, as views of the facts above.
- Know reads the non-JVM services of a fleet as far as the picture needs: their tables (TypeORM migrations) and where
  they connect (decided 2026-12-07), so a JVM service's partner is no blank box. Fix never edits them.

## Out of scope

| not this | why | use instead |
|---|---|---|
| A runtime agent, collector or sidecar | principle 7; the OpenTelemetry agent and starter already exist | OpenTelemetry |
| Dashboards, alerting, log search | logast writes the queries; the backend shows them | Grafana, New Relic, Splunk |
| A service catalog or CMDB people edit | facts come from code, not from forms; ownership is a mapping | Backstage, the team's catalog |
| Live topology from traffic | static facts only; the trace backend already has the live map | the trace backend's service map |
| General refactoring, code style, security scanning, dependency upgrades | not observability; other tools do it better | IDEs, linters, Sonar, Renovate |
| Fixing (`apply`) Maven builds, Kotlin-first code, non-JVM services, non-Spring frameworks (Micronaut, Quarkus) | decided 2026-11-18: no new frameworks or languages for Fix for now; Know may read them (above) | parked as `later` (#15, #67) |
| An LLM doing the analysis | principle 1: the POC this replaced failed exactly there | — |

Reading a non-JVM file is fine when it states something about the fleet (a chart, a Terraform module, a TypeORM
migration naming a shared table, a Node service's database). Fixing it is not.

## The test for new work

An issue is in scope when the answer to each question is yes:

1. **Does it make a service, or the fleet, more observable or more operable,** does Fix need it to decide what to write,
   or does it answer a question about how the fleet connects and runs?
2. **Can it come from the repositories alone**, without connecting to anything that runs?
3. **Would it read any team's repo the same way** (a documented framework convention), or is it a mapping capability
   rather than one team's layout?
4. **Does it cite a source for every fact it adds,** and say "not known" where the code cannot be followed?
5. **Is it the smallest step** that answers the real case that prompted it?

Two warnings that something is drifting:

- **A feature that only shows facts and never feeds a rule, a gate or a question someone asked.** Ask which of the
  three reasons in [The three things it does](#the-three-things-it-does) it serves.
- **Following code past the point where it pays off.** An extractor that needs another special case for each team's
  in-house wrapper should stop at "not known" and let a mapping say the rest.
