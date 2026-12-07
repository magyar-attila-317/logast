# logast

**logast makes every Spring Boot service in a fleet observable in the same way, by writing the standard into the code,
and knows the fleet well enough, from the code and deployments alone, to prove it and to answer questions about it.**

[![build](https://github.com/magyar-attila-317/logast/actions/workflows/build.yml/badge.svg)](https://github.com/magyar-attila-317/logast/actions/workflows/build.yml)
[![license](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)
![Spring Boot 3 and 4](https://img.shields.io/badge/Spring%20Boot-3%20%7C%204-6db33f)
![Java 17+](https://img.shields.io/badge/Java-17%2B-orange)

| | what it does | you get |
|---|---|---|
| **Fix**<br>`logast apply .` | Brings a service up to one standard for logging, tracing, metrics, resilience, errors and audit, in the code itself. | A git diff to review. It compiles, and a second run changes nothing. |
| **Know**<br>`logast mcp`, `logast gap` | Reads the fleet's code and deployments: endpoints, calls, topics, tables, jobs and when they run, the servers each service connects to. | Answers for people and LLMs, each with the file and line it comes from. |
| **Keep**<br>`logast fleet` | Runs both across many repos: scores, the call that loses the trace, a CI gate on new problems, a governed rollout. | One page for the whole fleet, and no repo touched. |

logast reads repositories only: code, build files, configuration, Helm, Docker Compose, Terraform, workflows. It never connects to a
running system, never commits to a service, and lets an LLM write words, never decide what the code needs.
[What logast is and is not](docs/vision.md).

## Install

```bash
curl -fsSL https://raw.githubusercontent.com/magyar-attila-317/logast/main/install.sh | bash   # needs Java 21+
logast update                                                                                 # later releases
```

For Spring Boot 3 and 4 services on Java 17+, built with Gradle, with SLF4J + Logback and Micrometer Tracing or
OpenTelemetry. [Install options](docs/install.md).

## Quick start

### One service

```bash
cd ~/src/orders
logast apply .              # brings it to the standard (or ./gradlew logastApply)
git diff                    # review, commit
logast review . --open      # optional: the choices it left you (message texts, metrics, retries)
```

### A fleet

```bash
mkdir my-fleet && cd my-fleet && git init
logast fleet init my-fleet                  # repos.yaml, company.yaml, README, a GitHub workflow
```

Pull in your repos: list them in `repos.yaml`, by URL or local path.

```yaml
repos:
  - git@github.com:my-org/orders.git
  - url: /home/me/src/billing
```

```bash
logast fleet . --refresh --kb               # clone, scan read-only, export the knowledge base
# then open report/fleet.html: the services and servers, how they connect, what is left to fix
logast mcp config --kb "$PWD/kb" --install claude-code   # your MCP client (cursor, vscode, opencode, …)
git add . && git commit -m "my fleet" && git push        # to a GitHub repo: its workflow refreshes on push and weekday mornings
```

## Fix

<table>
<tr><th>Before</th><th>After <code>logast apply .</code></th></tr>
<tr>
<td>

```java
log.info("Pledge allotment started [pledgeId={}]",
        request.code());
sender.send(request.code());
log.info("Pledge allotment completed [pledgeId={}, tableId={}]",
        request.code(), request.tableId());
```

</td>
<td>

```java
try (var mdc = MdcScope.of("pledgeId", request.code())) {
    log.info("Pledge allotment started");
    sender.send(request.code());
    log.info("Pledge allotment completed [tableId={}]",
            request.tableId());
}
```

</td>
</tr>
</table>

Nothing has to be set up first: the first `apply` reads the classpath, writes a `logast.yaml`, and adds the few support
classes the new code needs. What it cannot decide alone (a message's wording, whether to count an outcome) gets a safe
default and waits in `logast review`. [More examples](docs/examples.md).

| pack | in one line |
|---|---|
| [logging](docs/packs/logging.md) | one message format and vocabulary; exceptions logged once; business ids in MDC from the entrypoint down |
| [tracing](docs/packs/tracing.md) | the trace survives `@Async`, executors, HTTP, messaging and launched jobs |
| [metrics](docs/packs/metrics.md) | business outcomes are counted; meter names and tags stay bounded |
| [resilience](docs/packs/resilience.md) | timeouts on every outgoing call, bounded pools, retries that actually run |
| [errors](docs/packs/errors.md) | error responses that don't leak internals, the right status codes |
| [audit](docs/packs/audit.md) | an audit record for every action that needs one, written after commit |

[Every rule](docs/rules.md) · [Commands](docs/commands.md) · [An LLM writes the messages](docs/llm-workflow.md).

## Know

Questions no single repo answers, asked in any MCP client:

- *Which jobs write to `billing.invoice`, and which of them run on Mondays in prod?*
- *Who reads the `order-events` topic, and what stops if the `ledger` service is down?*
- *Which database, Kafka cluster and SFTP server does each service use in prod?*

Where logast cannot follow the code, it says "not known" instead of guessing, and `logast gap` turns the miss into an
anonymised report to send where logast is worked on. [The MCP server](docs/mcp.md) · [What the facts are](docs/facts.md).

<img src="docs/img/mcp-query.gif" alt="Over the knowledge base of four services, an assistant asks what runs on Monday and which other services read what it writes, then what is affected downstream if the order-events topic stops, with the file and line of every step" width="100%">

## Keep

The report shows scores per service and pack, the calls that lose the trace and which side has to fix them, how the
services connect and to which servers, and what to do next. In CI, `logast scan . --since origin/main --fail-on high`
fails only on new problems. A governed rollout versions the company policy and opens a pull request per repo.
[Fleets](docs/fleet.md) · [CI and the Gradle plugin](docs/gradle-plugin.md) · [For platform teams](docs/platform.md).

## Documentation

| page | what is in it |
|---|---|
| [vision](docs/vision.md) | what logast is for, its boundaries, and the test new work has to pass |
| [commands](docs/commands.md) | every command, its options, example output, exit codes |
| [rules](docs/rules.md) · [configuration](docs/configuration.md) | every rule; every `logast.yaml` setting |
| [vocabulary](docs/vocabulary.md) | vocabulary, policy layers, phrasing, levels |
| [fleet](docs/fleet.md) · [platform](docs/platform.md) | many services: the report, the fleet repo, company policy, the rollout |
| [mcp](docs/mcp.md) · [facts](docs/facts.md) | the knowledge base: setup, questions, what the facts are |
| [architecture](docs/architecture.md) | discover, derive, map: what logast reads, infers, and what your mappings add |
| [starter](docs/starter.md) · [gradle-plugin](docs/gradle-plugin.md) | the runtime library; `logastApply`, `logastCheck`, SARIF |
| [troubleshooting](docs/troubleshooting.md) | symptoms, fixes, known limitations |

Contributing: [AGENTS.md](AGENTS.md) and [building from source](docs/install.md#development).

## License

[Apache License 2.0](LICENSE): use, fork, change and redistribute it, also commercially. Copies and derivative works
keep the license and the [NOTICE](NOTICE) file, and say what they changed.
