# Asking an LLM about many repos (`logast mcp`)

`logast mcp` is an [MCP](https://modelcontextprotocol.io) server: any MCP client (an IDE assistant, a chat client, an
agent) can ask it questions over the [facts](facts.md) of many repos, and every answer cites the file and line it
comes from (#156).

## What you can ask

Questions about the system as a whole, which no single repo answers:

| question | answered from |
|---|---|
| *Who writes `billing.invoice`, and who reads it?* | the tables each endpoint, listener and job touches (JPA, JDBC), across repos |
| *What runs on Monday in prod, at what time, and what runs after it?* | `@Scheduled` and Quartz crons per environment (the base configuration, then `application-<profile>`, as Spring cascades it), CronJobs, a scheduler's pipeline rows |
| *If `ledger` is down, what stops downstream?* | calls, topics and queues, tables, pipeline steps, followed as a tree with sources |
| *Which service publishes to `order-events`, and who consumes it?* | Kafka, RabbitMQ and JMS listeners and the code that sends to them, placeholders resolved |
| *Where is this secret used, and when does it expire?* | Terraform and Helm (Key Vault), the workloads that mount it, the services running there |
| *Which deployments run the `billing` image, with how many replicas?* | Helm releases and Terraform resources joined to the code's build image |
| *What does `ord_inv_ref` mean?* | the glossary in `knowledge.yml`, abbreviations and aliases |

Each answer cites `repo/file:line@commit`, and says what it does not know (a job whose schedule is nowhere in the facts
is "not known", never "never runs"). The [facts](facts.md) are what logast reads from the code and the deployment files,
not what anyone wrote down; what people know goes in [`knowledge.yml`](#what-people-know-knowledgeyml).

## 1. Facts for every repo

`logast export` writes a repo's facts (read-only, as `scan` reads):

```bash
logast export path/to/shipping --out kb/shipping.jsonl
logast export path/to/billing --out kb/billing.jsonl
```

For a team, the fleet repo's workflow is the place: it already clones every repo of `repos.yaml` nightly, so it can
export each one into a folder of the fleet repo, and a developer's clone of that repo is their knowledge base.

## 2. Tell the server where they are

The first of these that is set wins:

1. `--kb <file or folder>` (repeatable) on `logast mcp`;
2. `LOGAST_KB`: paths separated like `PATH`;
3. `kb.paths` in the user config (`~/.config/logast/config.yaml`):

   ```yaml
   kb:
     paths:
       - ~/src/my-company-logast/kb
   ```

Every `*.jsonl` file below a folder is read. A file that changes (a `git pull` of the fleet repo) is read again on the
next question: no restart.

**Without a clone** (#358): an entry `github:<owner>/<repo>[/<path>][@<ref>]` reads the `<path>` folder (default `kb`)
of that branch, tag or commit (default: the repo's default branch), e.g. `--kb github:my-org/my-company-logast@kb`:

- the server downloads it (the GitHub API's zipball, only that folder kept) into `~/.cache/logast/kb/<owner>/<repo>/…`
  (`$XDG_CACHE_HOME` when set) and reads it like a local folder;
- the token is `GH_TOKEN`, else `GITHUB_TOKEN`, else what `gh auth token` prints, so a private repo works for whoever
  can read it;
- at start, and then when a question comes and the last check is older than 30 minutes (`--refresh <minutes>`, #361;
  `0`: on every question), one conditional request asks for the branch's commit: unchanged costs nothing and logs
  nothing; a new commit is downloaded and read on that question. Nothing runs between questions, and nothing runs once
  the client closes the server. `logast mcp refresh [--kb …]` brings the copies up to date now (it prints the commit of
  each, exit 1 when one failed); a running server answers from them on its next question;
- offline, or when GitHub fails, the last copy is used; `summary` (and code mode's `api`) end with the commit loaded,
  when it was checked, and the failure, if any;
- `knowledge.proposed.yml` and `knowledge.decisions.yml` the server writes there stay on this machine across updates
  (move what you approve into the fleet repo's `knowledge.yml`).

**GitHub Enterprise** (#360): put the host first, `github:git.example.org/my-org/my-company-logast@kb`. An Enterprise
Server is asked at `https://<host>/api/v3`, a data-residency `*.ghe.com` at `https://api.<host>`; the token is
`GH_ENTERPRISE_TOKEN`, else `GITHUB_ENTERPRISE_TOKEN`, else `gh auth token --hostname <host>`.

**Over SSH (or any git server)** (#360): a git URL instead, `<url>[#<ref>][:<path>]`, e.g.
`--kb git@git.example.org:my-org/my-company-logast.git#kb` (`….git@kb` works too; a folder other than `kb/`: `#kb:<path>`). logast keeps a shallow clone of only that folder in its cache
(`~/.cache/logast/kb/git/…`; you never touch it), asks `git ls-remote` on the same schedule, and fetches when the commit
moved. It uses your SSH key, agent and `~/.ssh/config`; git runs without prompts (a key with a passphrase must be in the
agent: on a Mac `ssh-add --apple-use-keychain ~/.ssh/<key>` once). `ssh://`, `https://….git` (git's stored credentials)
and `file://` URLs work the same way.

**Behind a company proxy or TLS gateway** (#361): logast uses `https_proxy`/`HTTPS_PROXY` (and `http_proxy`,
`ALL_PROXY`, `NO_PROXY`) as curl reads them, else the OS proxy settings (an HTTP proxy; a PAC file is not read). A server
the JDK's certificates do not vouch for is checked again against the OS certificates (the macOS keychains, Windows' root
store, the Linux system bundle) and the PEM files `SSL_CERT_FILE`, `NODE_EXTRA_CA_CERTS`, `REQUESTS_CA_BUNDLE`,
`CURL_CA_BUNDLE` or `LOGAST_CA_CERTS` name: a company root your browser and git trust works without importing it into
Java. A proxy that wants a login is not supported: use the git URL form (git has its own proxy settings).

**Facts from a newer logast** (#361): when the fleet's workflow runs a newer logast than yours, `summary` says so: kinds
and attributes your version does not know are missing from the answers. `logast update`, then restart the client.

## 3. Add it to your MCP client

```bash
logast mcp config --kb ~/src/my-company-logast/kb
logast mcp config --kb github:my-org/my-company-logast@kb    # or: no clone (#358)
```

prints the server entry in the `mcpServers` shape most clients read (`command` + `args`, stdio); paste it into your
client's MCP configuration. `logast` must be on the `PATH` the client starts it with (else use its full path; a client
started from the Dock or an IDE does not have your shell's `PATH`).
OpenCode reads a different shape and does not start an `mcpServers` entry: `--client opencode` prints it for
`opencode.json` (`"type": "local"`, the executable and its arguments in one `command` array). OpenCode 1 reads servers
directly under `mcp` (with `"enabled": true`), OpenCode 2 under `mcp.servers`, and each rejects the other's (#362): the
installed `opencode --version` decides; without OpenCode, a file whose `mcp.servers` already holds servers is taken as
OpenCode 2's, else OpenCode 1. `--client opencode1` / `opencode2` (and `--install opencode1` / `opencode2`) choose.

**Or let it write the entry** (#359): `--install <client>` adds it to the client's configuration, `--scope global`
(default: your user's) or `--scope local` (the project in the current folder):

| `--install` | global | local |
|---|---|---|
| `opencode` | `~/.config/opencode/opencode.json` (`mcp`, or `mcp.servers` for OpenCode 2) | `./opencode.json` |
| `claude-code` | `claude mcp add-json --scope user` | `./.mcp.json` |
| `claude-desktop` | `claude_desktop_config.json` in Claude's app folder | – |
| `cursor` | `~/.cursor/mcp.json` | `./.cursor/mcp.json` |
| `vscode` | `code --add-mcp` (your profile) | `./.vscode/mcp.json` (`servers`) |
| `windsurf` | `~/.codeium/windsurf/mcp_config.json` | – |
| `gemini` | `~/.gemini/settings.json` | `./.gemini/settings.json` |
| `codex` | `codex mcp add` | – |
| a `.json` path | its `mcpServers` | |

```bash
logast mcp config --kb github:my-org/my-company-logast@kb --install opencode
```

With `--scope global` the entry names this install's launcher by its full path (#361), so a client started from the
Dock or an IDE finds it; a project's file (`--scope local`) keeps `logast`, as teammates' installs differ. The launcher
finds Java without `JAVA_HOME` or a `java` on that `PATH` (`/usr/libexec/java_home`, Homebrew, SDKMAN), and the server
finds `gh` and `git` in the Homebrew and `~/.local/bin` folders.

Only that entry (`--name`, default `logast-kb`) is added or replaced; every other server and setting stays, and the old
file is kept as `<file>.bak`. Run again, it says the entry is unchanged. A file with comments is not rewritten (they would
be lost): the entry is printed to add by hand. Where the client owns its file (Claude Code, Codex, VS Code's profile),
its own command writes it. Restart the client (or reload its MCP servers) afterwards.

To see what the server does (the facts it loaded, the questions and answers, `query <ms>` timings, errors), add `--log` (#210): the entry then has
the server append its stderr and every message in (`> `) and out (`< `) to `logast-mcp-code.log` in the temp folder (`logast-mcp.log` with `--tools`), or to
`--log <file>`. Clients start the server without a shell, so a `2>>file` written into `args` does not redirect: it
becomes part of the argument before it. At startup the server names any `--kb` path that does not exist.

## Code mode (`--code-mode`)

`logast mcp --code-mode` offers two tools instead of twenty (#201), plus `logast_docs`. `logast mcp config` writes
this entry by default since 0.7.3 (code mode answered better on a real fleet); `logast mcp config --tools` writes one
with the twenty tools. `logast mcp` itself keeps the twenty tools without the flag, so an entry written before stays as
it was:

- **`api`**: the facts API as a TypeScript declaration (`nodes(kind, where?)`, `node(id)`, `out(id, kind?)`,
  `into(id, kind?)`, `find(text, kind?)`, `runs(jobId, day, env?, zone?)`, `schedule(jobId, env?)` (how a job is
  scheduled, what runs it, or "not known: …": an empty `runs()` is not "never", #218), `lineage(id, direction?, depth?)`), what is
  loaded (repos, counts per kind, environments, edge kinds, attributes per kind) and worked examples;
- **`query`**: a read-only JavaScript program over the facts; its `return` value comes back as JSON (at most 20,000
  characters; a larger result comes back as an error that says its shape, e.g. the list's length and the fields that
  take the most room, #229). A question that takes many lookups is one program: filter, follow edges, join and count
  in it. After the JSON, a **Not known** list names what the functions the program called could not know: jobs whose
  schedule is not in the facts (so their empty `runs()` is not "never"), ids not in the facts (#228).

**When to use it.** The twenty tools are one question each: fine for *who writes this table?*. A question that joins
several (*which Monday jobs in prod write a table another service reads?*) takes the LLM a dozen tool calls and a lot of
context that way; in code mode it is one program, and only the answer comes back. Models that write code well (most
current ones) do better with code mode; a small model may do better with the plain tools.

For example, *which jobs run on Monday in prod and write a table another service reads?* is one `query`:

```js
const svc = id => id.split(":")[1];
return nodes("job")
  .filter(j => runs(j.id, "monday", "prod").length)
  .flatMap(j => out(j.id, "writes").map(w => ({
    job: j.id, table: w.to, source: w.source,
    readBy: into(w.to, "reads").map(r => r.from).filter(f => svc(f) !== svc(j.id)) })))
  .filter(x => x.readBy.length);
```

With facts from `export --code-level`, `api` adds examples over the code's structure (#255): deep inheritance through
library types, large interfaces with what they inherit, what a call site dispatches to, and outgoing calls without a
timeout ranked by how many entrypoints reach the class that makes them; each runs as shown (CodeModeTest).

Every node and edge carries its `source` (repo/file:line) to cite. A mistake comes back as an error with a hint (an
unknown kind lists the kinds). The program runs in GraalJS with no host access, no I/O, no output (stdout is MCP's), a
fresh context per call, at most 5 s and 50M steps. Without the flag the server is as before. Code mode adds about
60 MB to the installation (the JavaScript engine).

## Protocol versions

`logast mcp` speaks both eras of MCP over stdio in one process (#202): a client of the 2026-07-28 revision (stateless:
it probes with `server/discover` and sends its version and capabilities in `_meta` with every request) gets results with
`resultType`, the tool list with `ttlMs`/`cacheScope` (`private`: the facts are the team's), and an unsupported version
the `-32022` error naming `2026-07-28`; an older client (`initialize` first, no `_meta`) is answered as before.

## What the client is told first

Clients put a server's instructions into the model's prompt, so they say first **when to use it** (#244): for any
question that reaches beyond the repo the assistant works in (another service, an endpoint and its callers, a table
and who reads or writes it, a topic, a job and when it runs, a deployment, a secret, a workflow, a business term),
asked here before searching the working copy. Then the loaded repos by name, and the `about:` of `knowledge.yml`:
what your team wants every assistant to know first (*our services are …; jobs run from the scheduler's tables*).

For a client that ignores server instructions, one line in the developer's own agent file (`~/.claude/CLAUDE.md`,
`AGENTS.md`, `GEMINI.md`) does the same: *for anything another repo owns (services, tables, topics, jobs, deployments),
ask the logast-kb MCP server first.*

`initialize` also tells the client what is loaded and where to look (#200): the repos, the facts by kind, the
environments, and per kind of fact the tools that answer about it (Helm releases and deployments, Terraform
resources, jobs, tables, endpoints, topics, workflows), so a first question about deployments goes to them instead of
a guess.

## About logast itself: `logast_docs`

Beside the facts tools (both sets, code mode too), one tool answers about logast, not the fleet (#330):
`logast_docs(name)` returns one thing by name, from the install the server runs from, so it matches the version:

- a docs page (`configuration`, `fleet`, `facts`, `packs/metrics`, …: the release ships `docs/`);
- a rule (`LOG_IN_LOOP`): its packs and every line of the pages that names it;
- a setting of logast.yaml (`metrics.amounts`): its description, type, default and values, from the schema;
- `mappings` (#352): how to write a `kb/mappings` file (the reference in facts.md) and the stub
  `logast facts new-mapping` writes, so "how do I map our scheduler's tables?" gets the same answer as the CLI.

The tool's description lists the page names; an unknown name lists every name. It needs no facts.

## What it can answer

**What the export could not read** (#354): when a repo's export had problems (a helmfile that did not render, a root
not declared), `summary` says so per repo, and any answer that touches them ends with a note saying the facts may be
missing, not absent, so an assistant does not read a failed render as "nothing deployed".

Every tool takes at least one parameter (`summary` and `runners` an optional `text` filter) and no tool lists an empty
`required`, as some model APIs refuse those schemas.

**Too many tools**: OpenAI's API refuses a request with more than 128 tools, and a client counts its own tools and every
MCP server's together. When adding `logast mcp` makes every prompt fail (an agent CLI showed only *An unknown error
occurred*), the session is over the limit (#186): leave out tools you don't use, e.g. a server's debugger tools, with
the client's per-server `excludeTools`/`includeTools` (Gemini CLI and clients built on it), or keep logast's core tools:
`"includeTools": ["summary", "find", "describe", "lineage", "writers_of", "readers_of", "runs_on"]`.

| tool | asks |
|---|---|
| `summary` | what is loaded: files, repos (with what each is, from its `repo:` node, #356), nodes and edges by kind |
| `find` | nodes whose id or attributes contain a text, optionally of one kind (`job`, `table`, `endpoint`, …) |
| `describe` | one node: attributes, evidence, edges in and out |
| `neighbors` | a node's edges by direction (out: what it does, in: what points at it) and kind (`calls`, `reads`, `writes`, `runs`, …) |
| `path` | the shortest chain from one node to another, e.g. from a profile to the job that runs it |
| `runs_on` | which jobs run on a day (a weekday, `today`, an ISO date), in an environment and time zone, at which times; the jobs that run after them in a pipeline; jobs whose schedule is not known, and why |
| `next_runs` | when a job runs next |
| `lineage` | what follows from a node (downstream: calls, messages and tables it writes to, who consumes and reads them, the next pipeline steps) or what leads to it (upstream), across services, as a tree with sources |
| `risks` | database handoffs between scheduled jobs of different services with no pipeline step between them (the reader relies on timing), tables several services write, reads of another service's schema |
| `secrets` | Key Vault secrets (Terraform, Helm) and who uses them: the workloads that mount or read them, and the services whose code runs there; `expiringDays` for those about to expire |
| `workflow_refs` | per reusable GitHub Actions workflow, the refs its callers use: who is still on an old one |
| `flows` | business flows: approved (knowledge.yml) and proposed, with their nodes; stale ones marked |
| `propose_flow`, `propose_summary` | the LLM proposes a flow (a name for a chain of nodes) or a node's summary, with sources; a person approves |
| `unknown_terms` | words in the names of tables, columns, topics and properties the glossary does not know yet, most frequent first |
| `runners` | self-hosted runner hosts (Ansible): groups, labels, count, the workflows that run on them, and self-hosted workflows no runner fits |
| `term` | a glossary term (or an alias, or an abbreviation): its definition and source |
| `read_name` | a technical name (`ord_inv_ref`, `ordInvRef`) as business words |
| `writers_of`, `readers_of` | every entrypoint that writes or reads a table (`schema.name`, or a name in any schema) |

For example: *who writes `audit.event`?* → every endpoint, listener and job that does, each with `repo/file:line@commit`.
*What runs on Monday in prod?* → computed from the jobs' cron schedules (#159): Unix five-field crons (a
mapping's jobs, CronJobs; when day-of-month and day-of-week are both set, either day fires) and Spring's six fields
(`@Scheduled`, seconds first; both must match), with names, ranges, steps and the `@daily` macros. A `@Scheduled`
cron with a `${…}` is resolved from the service's config, else the placeholder's default, and per environment as Spring cascades it (the base, `application-<profile>.*`, documents activated for the profile, #242); Quartz's `L`, `W` and `#`
are named as not supported.

**Code and deployments joined** (#161): when the facts are loaded, a service (`service:<name>`, with the image its
build pushes when Jib's `to.image` or `bootBuildImage`'s `imageName` say it) is linked to the workloads that run it
(`deployment:<name>`, a CronJob's `job:…`) by an inferred `deployed-as` edge, per environment, by the strongest rule
that holds: the same image repository (confidence 0.95), the same name (0.8), the image's last path segment equal to
the service's name (0.7). A workload two services claim by the same rule is not linked; `summary` lists it.

**Across services** (#164): when the facts load, an HTTP call `reaches` the endpoints with its method and path (a
path variable matches any segment); its host decides between services that have the path: the service's name or
application name, a Kubernetes Service that routes its workload, or another name of it in `knowledge.yml` (0.9).
Without a host, one candidate is 0.6, several are 0.3 each; a host that names no service of the facts gives no link.
A table named without a schema in code is the `same-as` the one schema in the migrations that has it. `lineage`
follows these, Kafka topics and database tables, and an orchestrator's job through the profile to the code it runs.

**Risks** (#165): a handoff is a table, or a file (#172), one service's scheduled job writes and another's reads; without a
pipeline step (`after`) from the writer's job to the reader's, the reader relies on timing. A job's schedule is its own
(`@Scheduled`, a CronJob) or that of the orchestrator's job that starts it (job → profile → bean → the entrypoint).
A service's own schemas are those where it writes tables no other service writes; reading another one is listed.

## What people know: `knowledge.yml`

Facts say what code and deployments contain. What no file proves (what *ord* stands for, that *order-service* is
what others call *orders*, whether an inferred link is right) goes into a `knowledge.yml` (or `.yaml`) anywhere under
the kb paths, written by people and applied when the facts load (#163). It is named so it is not confused with
logast's `company.yaml` policy in the same fleet repo.

```yaml
about: |                                          # told to every assistant that connects, before its first question
  Our services are orders, billing, ledger and reporting. Jobs run from the scheduler's tables, not from cron.
glossary:
  order:
    definition: A customer's request to buy, from checkout to delivery.
    source: https://wiki.example.com/glossary#order
    aliases: [purchase]
  invoice: The bill sent for an order.            # a definition alone
abbreviations:
  ord: order
  inv: invoice
services:
  orders: [order-service, ord-svc]                # other names of a service: linked to workloads of those names
  billing:                                        # or an entry with what people know of it (#388)
    aliases: [billing-svc]
    name: Billing
    owner: team-payments
    description: Bills orders at month end.
    links:
      design: https://wiki.example.com/billing-design
      business: https://wiki.example.com/billing
servers:                                          # by host (or host:port): any server whose address names it
  kafka-1.example.net:
    name: Shared Kafka
    external: true                                # run by another team or a vendor
    owner: platform team
    links: {console: https://kafka-ui.example.net}
decisions:
  - link: "service:billing -deployed-as-> deployment:billing-worker"
    env: prod                                     # optional: every environment when left out
    decision: reject                              # or approve
    by: jane
    evidence: deploy/charts/billing/templates/deployment.yaml   # what it was decided on (optional)
```

- **`services`**: a workload named like another name of a service is linked to it (`identity:alias`, 0.9). An entry
  may carry a `name`, `owner`, `description` and `links` (label → URL): `describe` of the service shows them, and so
  does the fleet report (#388).
- **`servers`**: names the databases, Kafka clusters and SFTP servers the services connect to, by host (any broker of a
  cluster) or `host:port`. `logast fleet … --kb` adds every server not named yet, with a comment saying what it is and
  who uses it and its fields commented out: uncomment and fill them in. Only lines are added; what you wrote stays.
- **`decisions`**: a rejected link is dropped, an approved one is marked (`decision=approved by …`). When the link's
  evidence no longer starts with the `evidence` it was decided on, the decision is **stale**: the link stays inferred,
  marked, and `summary` lists it to decide again, rather than applying an old decision to new facts.
- **Names as business words**: `describe` shows how a name reads (`table:billing.ord_inv_ref` → *order invoice
  reference*), through the abbreviations and the glossary's aliases; tools `term` and `read_name` ask directly.

## What the LLM adds: proposals

Facts give chains; what they mean for the business (*month-end settlement*) and what a shell script does are an
LLM's work. logast holds no LLM: the team's client does it with `propose_flow` (a name, a description, the node ids in
order, the sources it rests on) and `propose_summary` (a node, a text, sources) (#168). They are written to
`knowledge.proposed.yml` next to the first `knowledge.yml` under the kb paths (else in the first kb folder): a file
logast manages, so `knowledge.yml` stays the people's.

- Every proposal records `by: llm`, when, its sources, and the evidence of its nodes then; when that evidence changes,
  `flows` and `describe` mark it **stale**. A node the facts do not have, or a proposal without sources, is refused.
- **Approving** is moving the entry to `knowledge.yml`'s `flows:` or `summaries:` (same shape); an approved entry wins
  over a proposal of the same name.
- `flows` lists both kinds; `describe` shows a node's summary and the flows it belongs to; `lineage` accepts a flow's
  name and starts from each of its nodes.
- Started without a kb path (or from a client that cannot write there), the server is read-only and says so.

## Deciding on a page: `logast mcp review`

`logast mcp review [--kb …] [--by <name>] [--open]` serves a local page (loopback only) with what waits for a person
(#169): inferred links with no decision or a stale one (the rule, confidence and evidence), workloads two services
claim, and the LLM's proposals. Approve or reject each:

- Decisions go to `knowledge.decisions.yml` next to `knowledge.yml`: a file logast manages and loads like
  `knowledge.yml`, so the people's file keeps its comments and layout. Each records who (`--by`, else the user name),
  when, and the evidence it was decided on, so it goes stale like any other.
- Approving a proposal copies it there as approved and removes it from `knowledge.proposed.yml`; rejecting removes it.

## One vocabulary for logs and the knowledge base

`knowledge.yml`'s glossary and logast's `company.yaml` `vocabulary:` say the same thing: a business word and the
other words for it (#170).

- `logast mcp vocabulary [--company <company.yaml>]` prints the glossary as a `vocabulary:` block for logast's
  company.yaml: each term with its aliases, the words logs must not use. With `--company`, only the terms and aliases
  that file does not have yet, ready to paste.
- `unknown_terms` lists the words in the names of tables, columns, topics and properties that neither the glossary,
  its aliases nor the abbreviations know, most frequent first, with examples: what to define next.

The server speaks MCP's stdio transport (JSON-RPC 2.0, one message per line: `initialize`, `tools/list`,
`tools/call`, `ping`); it writes diagnostics to stderr only.
