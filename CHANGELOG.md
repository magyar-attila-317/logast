# Changelog

What changes in the code logast writes, per release (#294). Rule behaviour, defaults and generated text come first;
CLI changes after them. Unreleased entries move under the version when it is released (scripts/release.sh checks).

## Unreleased

- Export (#400): a helmfile no workflow deploys is listed as not read also when the workflows deploy other
  helmfiles of the repo (a `helmfile-dev.yaml` next to the deployed `helmfile-prod.yaml`), naming what they deploy.

- Workflows (#399): which container images a workflow builds, pushes or copies (`docker build`/`push`, `buildx`,
  `docker/build-push-action` with `docker/metadata-action`, `skopeo copy`, `crane copy`, `regctl image copy`,
  `az acr import`), with the registry resolved from the step's env, so an image a chart deploys leads back to the
  workflow that published it.

## 0.10.0

- Fleet report (#396): the State view starts with a table by team, from the `owner` of each service in
  `knowledge.yml`: services, high findings, trace breaks and lowest score per team.
- Fleet report (#395): a service's and a server's panel say what is affected if it is down, step by step (callers,
  consumers of what it publishes; a server's users first), with a button that lights them up on the map.
- Fleet report (#394): a Changes view against the last earlier day: services, links between services, trace breaks,
  the servers each member connects to (now kept in the daily history file) and scores that moved.
- Fleet report (#393): a Gaps view lists what logast could not discover about the members (tables but no database,
  topics but no broker) with why, and the command that reports each; the header counts them, a service's panel shows its own.
- Connections (#386): a Node service's TypeORM connection (`new DataSource`, `TypeOrmModule.forRoot`/`forRootAsync`)
  names its database, from env vars or config keys resolved per deployment; `postgres://`-style URLs name servers too.
- Deployments (#392): Docker Compose files are read as deployments, one environment per file (`compose.prod.yaml` →
  prod), with their env vars, images and build context; a Compose service is linked to the service built from its
  build context. A deployment linked to one service of a repo no longer counts for the repo's other services.
- Connections (#391): a datasource the code builds itself names its server: the URL handed to `HikariConfig.setJdbcUrl`
  (or `HikariDataSource`) or `DataSourceBuilder.url` is followed to its configuration key.

## 0.9.0

- `logast gap` (#390): a missing database or broker says why: the keys the service reads and what its configuration
  gives them (no value, only a local default), and per environment whether a deployment sets them, or that none is known.

- Fleet report (#389): the page leads with what the fleet is: views for Fleet (a card per service and per server, with
  their notes, build stack and connections), Map, State (what is left to fix, in words), Packs (a score per pack and
  service, opening the service at that pack) and Trace; a search over every view; a side panel per service and per
  server.
- `knowledge.yml` (#388): a `services:` entry may carry a `name`, `owner`, `description` and `links`; a new `servers:`
  section names databases, Kafka clusters and SFTP servers by host, `external: true` for those another team runs.
  The report and the MCP's `describe` show them. `logast fleet … --kb` adds the servers not named yet, to fill in.

## 0.8.1

- `logast gap … --issue`: opens a new logast issue in the browser, its "Discovery gap" form filled in with the
  anonymised bundle (or the bundle on the clipboard when it is too long for a link); you read it and submit.
- Fleet overview (#385): a build in a member's subfolder (`<repo>/<folder>`) is no longer marked "(not a member any
  more)".

## 0.8.0

- Connections (#383): a service connects to **every** datasource it binds, not only the first; Micronaut's
  `datasources.<name>.url`, a `spring.datasource.<name>.url` the configuration gives a JDBC URL (bound by a starter
  library the repo does not hold), and Kafka properties bound under the code's own prefix
  (`@ConfigurationProperties("kafka.x")` on a `KafkaProperties`) name their servers, resolved per environment.
- Connections (#383): **SFTP servers**: the host the code gives Spring Integration's `DefaultSftpSessionFactory`, JSch,
  sshj or Apache MINA, followed to its property (an `@Value` key stays a template the deployment fills). An SFTP server
  is no database for gaps.
- Tables (#383): a repository of an entity that a library repo of the fleet maps uses that entity's table
  (`entity-class:` edges, joined in the knowledge base).
- Libraries (#383): a repo whose code has no entry point (no `static void main`, no `@SpringBootApplication`) is a
  library or a test suite: `library: true` on its service, no servers, no gaps.
- `kb/knowledge.yml` (#383): a `services:` entry may name a service by its repo (one service in it).
- Fleet page: the Connections diagram shows servers as **tags** on each service's box (`postgres · kafka ×2 · sftp`) and
  in a list beside it, instead of a box per server with a line from every service; clicking a tag or a listed server
  lights up its services; a box's × hides it until "show all". The service panel shows Java, Spring Boot,
  Gradle/Maven and Kotlin versions from its build files.
- Fleet (#385): a repo with no build at its root whose Gradle builds sit in subfolders is scanned build by build, each
  with its own Gradle's classpath, as services `<repo>/<folder>`; it was scanned whole, without a classpath. The run
  header says "1 repo".

- Fleet page (#370): "Links between services" is now **Connections**: with the fleet's knowledge base it also draws
  the servers the members connect to (databases by host and port, Kafka clusters by brokers), one diagram per
  environment as its deployments set them (a switcher, prod first); the lines say the database and tables, or the
  topics published and consumed. The Java facts' service has `serverConfig`.
- Fleet links (#371): a producer and a listener that name their topic by the same property, whose value is known
  nowhere (no application*.yml value, no deployment env var), are a **likely** link (dashed); an empty default
  (`${topic:}`) names no topic.
- Connections (#372): a server the deployment sets from a secret (or whose value the facts redact) is a box of its own,
  "kafka (address hidden: <service>)", instead of the redacted text or application.yml's default; env vars in
  Spring's other form (`SPRING_KAFKA_BOOTSTRAP_SERVERS` for `spring.kafka.bootstrap-servers`) are read too.
- Facts (#373): a host[:port] list (Kafka brokers) is no longer redacted as a random-looking secret; the Connections
  box of a server whose address is really hidden reads "address hidden: <service>".
- Kafka producers a service builds itself (#374): a send's topic is followed through locals, overrides of the called
  method, fields set in constructors, and accessor chains of `@ConfigurationProperties` beans
  (`props.dispatch().topics().mainInbound()` → `streams.dispatch.topics.mainInbound`); brokers put into a producer's
  config (`BOOTSTRAP_SERVERS_CONFIG`) are the service's `kafkaBootstrap`, a Kafka box in Connections. Following stops
  at an expression already followed and on a step budget.
- Connections (#375): a local host (localhost, 127.x, `host.docker.internal`) in a JDBC URL or broker list is no
  server of an environment and is not drawn.
- Connections (#376): brokers the code configures whose value no fact gives (a Secret read through `envFrom`, or set
  elsewhere) still connect the service, to "kafka (address hidden: <service>)" or "kafka (address not known: <service>)".
- Helm facts (#377): each rendered document is read on its own; one that cannot be read (a SecretProviderClass's
  objects, a document that is no YAML) is named on the fleet line and left out, instead of dropping every workload.
- Helm facts (#378): a release whose render has no workload is a problem on the fleet line, with the kinds it rendered,
  its values files and namespace (the fleet renders its clone of the repo, with `--namespace`).
- Helm facts (#379): every YAML document of the render is read, also several in one piece (a separator such as
  `--- # comment` that the split did not see); only the first was read.
- Helm facts (#380): an Argo `Rollout` is a workload, read as a Deployment is (`workload: Rollout`): its images, env
  vars and secrets; a service a shared chart runs as a Rollout had no deployment in the facts.
- Connections (#381): every server box is drawn in one last column, right of every service; services get their columns
  from the calls between them only.
- `logast fleet <name> --report-only` (#382): writes the report page from the stored snapshots and knowledge base,
  nothing fetched, rescanned or exported (after an upgrade a plain run rescans every member first).
- `logast gap --qr` (#384): the bundle as QR codes to photograph, and `logast gap unpack <photos>` reads them back
  (compressed, Base45; parts in any order; missing ones named). For a machine that cannot paste text anywhere.
- `logast gap` (#383): reports what logast cannot discover. `logast gap <fleet>` lists the contradictions in the
  facts (tables but no database server, Kafka topics but no broker); `logast gap <fleet> <id>`, or `--service s
  --expect database|kafka [--at File.java:42]`, writes one anonymised bundle of text (`report.md`) with where logast
  looked, a self-check and the slice of code, configuration and deployment env, to paste where logast is worked on;
  `logast gap unpack <file>` rebuilds the slice there and checks it shows the same gap. `logast shape` keeps
  `localhost` and the words of database and broker addresses (postgresql, jdbc, bootstrap, …) as they are.

## 0.7.10

- Fleet (#367): a member's knowledge base exported by another logast version is exported again, though its commit is
  the same; until now an upgrade kept the old facts (what the new version reads, such as ConfigMaps, needed
  `--kb-full`).
- `@KafkaListener(topics = "#{'${topics}'.split(',')}")` (#368): a property split into several topics by SpEL is read,
  also when the deployment sets it (resolved per environment, then split); such a listener was left out.
- A Kafka send whose topic is a parameter (#369): followed to the callers, through `switch` arms, ternaries and the
  returns of project methods, to constants, `@Value` keys and accessors of `@ConfigurationProperties` classes
  (`topics.shipped()` → `${orders.events.shipped}`); each topic it can send to is a link. Such a send was left out.

## 0.7.9

- Helm facts read ConfigMaps (#365): a ConfigMap in the render gives its keys as the workload's env vars (`envFrom`
  with its `prefix`, `configMapKeyRef`; the container's own `env:` wins), instead of only `configmap:<name>`.
- A `@Scheduled` cron with `${…}` is resolved per environment as the deployment runs it (#365): its env vars (also from
  a ConfigMap; the key as written or in Spring's relaxed form), then the profiles its `SPRING_PROFILES_ACTIVE` names
  (later wins), then application.yml and the placeholder's default, also through a key's value
  (`x.cron: ${X_CRON:0 0 1 * * *}`). The Java facts carry `cronConfig`, the job `cronByDeployment`; `runs_on` and
  `next_runs` in an environment use it.
- Fleet links over Kafka, RabbitMQ and JMS (#366): a topic or queue named by an env var the deployment sets (often from
  a ConfigMap) is resolved with each service's deployments in the fleet's knowledge base, so producer and listener are
  linked; such a name was dropped before, and `${TOPIC:default}` matched on its default only.
- `init` and the first `apply`: every vocabulary term logast writes into logast.yml has an empty `aliases: []`, so the
  place for other words of the term is there to fill in.

## 0.7.8

- `deploy:` in repos.yaml (#364): `helm: {repo: <member>, path: <chart>}` renders a chart that lives in another fleet
  repo (a shared chart) with this repo's values files; `release:` and `namespace:` (with `{repo}`, `{env}`) name the
  release (default: this repo's name) and its namespace. Works in `defaults:`, so one block covers every service on the
  shared chart. A chart's dependencies are fetched in a copy (`helm dependency build|update`), the clone stays as it is;
  a new commit of the chart's repo exports the services again. Outside a fleet: `logast export --deploy … --chart-repo
  <name>=<folder>`.

## 0.7.7

- `mcp config --client opencode` / `--install opencode` (#362): OpenCode 1 gets the server directly under `mcp` (with
  `enabled: true`), OpenCode 2 under `mcp.servers`, as `opencode --version` says; 0.7.5–0.7.6 wrote OpenCode 2's shape
  only, which OpenCode 1 rejects. Installing again moves the entry (and drops an emptied `mcp.servers`).
  `opencode1` / `opencode2` choose the version by hand.
- Remote knowledge base over SSH (#363): `git@host:org/repo.git#<ref>` was cut at its colon (git was asked for
  `git@host`); `….git@<ref>` is read as the ref too.

## 0.7.6

- `logast mcp` on a company machine (#361): every HTTPS request (remote knowledge base, repo descriptions, remote policy,
  the starter's repository) goes through `HTTPS_PROXY`/`NO_PROXY` or the OS proxy settings, and trusts the company root
  certificate in the OS store (macOS keychains, Windows, the Linux bundle) or in `SSL_CERT_FILE`/`NODE_EXTRA_CA_CERTS`/
  `LOGAST_CA_CERTS` when the JDK's own certificates reject a server.
- `mcp config --install` with global scope writes the launcher's full path; the launcher finds Java without
  `JAVA_HOME` or a `java` on PATH; the server finds Homebrew's `gh` and `git`: clients started from the Dock work.
- `logast mcp --refresh <minutes>` (0: on every question) and `logast mcp refresh` (bring the copies up to date now).
- `summary` says when the facts were written by a newer logast than the server.
- Remote knowledge base (#360): `github:<host>/<owner>/<repo>@<ref>` reaches a GitHub Enterprise host (its own API,
  `GH_ENTERPRISE_TOKEN` or `gh auth token --hostname`); before, the host was read as the owner and the request went to
  github.com. A git URL (`git@host:org/repo.git#<ref>[:<path>]`, `ssh://`, `https://….git`, `file://`) reads the
  folder over plain git (SSH), as a shallow sparse clone in logast's cache. The fleet's repo nodes ask an Enterprise
  host for their description too, with `GH_ENTERPRISE_TOKEN` (which the fleet workflow now sets).

## 0.7.5

- `logast mcp config --install <client|file> [--scope global|local]` (#359): writes the server entry into the client's
  configuration: opencode, claude-code, claude-desktop, cursor, vscode, windsurf, gemini, codex, or any `mcpServers`
  JSON file. Only that entry changes, the old file is kept as `.bak`, a file with comments is left alone.

- `logast mcp` (#358): `--kb github:<owner>/<repo>[/<path>][@<ref>]` (also in `LOGAST_KB` and `kb.paths`) reads a
  knowledge base from a GitHub branch without a clone: downloaded into `~/.cache/logast/kb/`, checked at start and then
  at most every 30 minutes when a question comes (a conditional request; nothing in between), the last copy used
  offline; `summary` says which commit is loaded. Token: `GH_TOKEN`, `GITHUB_TOKEN` or `gh auth token`.

## 0.7.4

- Fleet knowledge base (#356): every member of repos.yaml gets a `repo:<name>` node with what describes it: a new
  `title:` (a name for people, spaces allowed) and `description:` in its repos.yaml entry, its README's first paragraph, and GitHub's description, topics and `archived`
  flag (with a token). `summary` lists what each repo is. The workflow `fleet init` writes passes the token.
  A repos.yaml `name` must be an id (letters, digits, `.`, `-`, `_`): it is a folder under `.cache/repos/` and `kb/`;
  an entry with another name is left out with a suggestion (`../x` no longer reaches outside `.cache/repos/`).
- `logast fleet sync` (#357): brings a fleet repo in step with this logast after `logast update`: every schema its
  files use (`schemas/`, `kb/schemas/`, now with knowledge and mapping), the schema lines on those files, and the
  workflow's `LOGAST_REF` (a release's tag). `fleet init` writes all of them too, also onto files it kept.

## 0.7.3

- `logast mcp config` (#201): writes a code-mode entry by default (`api`, `query`, `logast_docs`); `--tools` writes the
  twenty-tool entry. `logast mcp` without a flag is unchanged, so existing client entries keep working as they were.

## 0.7.2

- `logast facts map` (#355): `each:` takes `where:`, walking only the list items that meet it, so `prev` is the previous
  item walked (a job step's `after` past the wait steps between two jobs).

## 0.7.1

- Helm (#353): a declared helmfile per environment whose `environments:` come from its `bases:` gets its `-e` again;
  before, it was rendered as the `default` environment (values files such as `values-default.yaml` not found).
- Knowledge base (#354): what an export could not read is written as `export-problem` facts (`export-problems.jsonl`);
  over MCP, `summary` lists them per repo and an answer that touches one ends with a note that facts there may be
  missing, not absent.
- `logast facts map`: a placeholder whose lookup found nothing now says so ("nothing is named job.… (a lookup or each:
  as job that found nothing?)") instead of an empty "there are:".

## 0.7.0

**Facts (logast export)**
- A Quartz job whose trigger is a simple one (`SimpleTriggerFactoryBean`, `TriggerBuilder` with a `SimpleScheduleBuilder`) has a schedule: `once at startup (after 5s)`, `every 30s`, `every 1m, 3 more times after the first` (`simpleSchedule`), and `schedule()`/`runs()` answer with it (#342).

**CLI**
- `logast mcp`: a `logast_docs(name)` tool answers about logast itself, from the installed version's docs: a page, a rule, a logast.yaml setting (description, default, values), or `mappings` (how to write one, with a stub); in code mode too, and without facts (#330).
- `logast facts new-mapping <name> [--from <kind|id|prefix>]`: a mapping file to start from, explained, filled from the facts it starts from (attributes, lookups to the nodes a value names) (#352).
- `repos.yaml` `defaults:` declare one `deploy:`/`ignore:` for many repos, by repo-name pattern or `tags:`; a repo's own declaration of a family wins (#351).

## 0.6.0

**Facts (logast export)**
- A Flyway migration left out with an error is an edge of kind `left-out` (was `leftOut`, which every reader dropped with a warning) (#343).
- A long name made of words (a pipeline, a class) is no longer redacted as a secret; random tokens still are (#344).
- `schedule()`/`runs()`: a job run by a job with its own schedule gets that schedule even when another, unscheduled job also starts the runner (was "no schedule of its own") (#345).
- `schedule()`/`runs()`/`next_runs`: a job of no environment run by a pipeline with a time per environment gets every environment's time, labelled, not the first one's (#346).
- What a repo deploys, and to which environment, comes from evidence, not file names: a repo entry of `repos.yaml` declares it (`deploy:` with `helmfile`, `helm` (a standalone chart, values cascading in order), `terraform` (var files in order) or `terragrunt`; wildcards and `{env}`; `ignore:`), else what its GitHub workflows run (`helmfile`, `helm upgrade|install`, `terraform`, `terragrunt`, over their matrix and choice inputs). Anything else that only looks like it (`helmfile-prod.yaml`, a folder with a `provider` block) is listed on the fleet line, not read. Facts say where they came from (`source`, `via`); `logast export --out-dir --deploy <file>` takes the same declaration (#350, replaces the name-based reading of #349).
- Plain Terraform root modules (no Terragrunt), when declared or deployed, are read, local modules three levels deep; a Splunk saved search is an `alert` (schedule, search, the fields its search filters on, actions), and the KB links it to the service its search names (`watches`) (#348).
- `schedule()` of an endpoint or listener says what it is instead of "not known" (no "Not known" note), `runs()` skips it; a Quartz job's own entrypoint no longer gets a second `runs` edge next to the job's (#347).
- Profile jobs whose subclasses are each a startup listener: each job's `handler` is its own listener, and it no longer `runs` its sibling jobs' beans or reaches their tables (#339).
- A Quartz job with no trigger of its own `runs` from what starts it: another job (directly, or through a "finished" event and its listener, also published through a wrapper of Spring's publisher), an endpoint; `schedule()` names the starter instead of "not known" (#341).
- Quartz triggers whose job comes from an enum constant built by a constructor that calls `this(…)` of Lombok's `@AllArgsConstructor` get their job (and the chain after it): the trigger was dropped and its jobs had no schedule (#340).
- A Quartz trigger whose job logast cannot resolve is kept as a `trigger` fact (cron, where it came from, why), and `schedule()` names such triggers for a job it knows no schedule of; the trace names the class whose field was not set (#340).

**CLI**
- `logast mcp config --client opencode` prints the server entry in OpenCode's shape (`mcp.servers`, `"type": "local"`, one `command` array): the `mcpServers` entry did not start in OpenCode (#338).

## 0.5.9

**What logast writes**
- A `@Scheduled` job that runs more often than hourly gets its started / completed lines at DEBUG (`levels.jobInfoMaxPerDay`, 24): every 10 minutes was 288 INFO lines a day. A method or class whose comment asks for no logging ("No logging by owner rule.") gets none; the count a delete returns is `deleted`, not the repository method's name (#334).
- A ternary with the exception's message is a `reason` (`e instanceof X ? e.getMessage() : "…"` was `eInstanceofXEGetMessage…`); a helper that presents a value is named after it (`describeHost(url)` → `host`) (#335).
- A failure logged in a lambda that only runs in one case (`ifPresentOrElse`'s else, `orElseGet`, `doOnError`) is not counted after the whole statement: 0.5.8 counted every recovered unique-key race as `registration.insert{outcome=failed}`; the line now waits in metrics.yaml to be counted inside the lambda (#337).
- A failure line that starts with the reaction is named after what failed: "Refusing pledge admission: session lookup failed" counts `session.lookup{outcome=failed}`, not `refusing.pledge.admission` (#336).
- A bean method or constructor that gets the injected client builder keeps its direct callers compiling: a test calling `new ThingClient().thingRestClient(url, key, connect, read)` gets `RestClient.builder()` as the new argument (#333).

## 0.5.8

**CLI**
- `logast support publish` shows each upload as it goes (a GitHub Packages publish takes about a minute), the versions now in the repository, and the next steps: the policy block, the apply, the token every build needs to read a GitHub package (with the Gradle property names apply writes), a `curl` that checks the POM resolves, and upgrading (#332).

## 0.5.7

**What logast writes**
- An id logast adds to a log line through an accessor is read null-safe (`actor == null ? null : actor.getGlobalUserId()`): in a catch always, elsewhere unless the method used the variable before the line. 0.5.6 could add `actor.getGlobalUserId()` in a catch where `actor` is null for a system run: the NullPointerException replaced the catch's own handling (#331).
- An existing WARN in a loop's catch that records the item and moves on is not given the exception (a stack per item of a readiness check); a line that names the exception's class in a catch that answers with a 4xx loses the stack (#329).
- A POST to a path ending in an action (`/orders/assign`, `/menu/validate-combination`) starts "Order assign", "Validate combination", not "Assign creation"; fallback wording comes only from constants (`DEFAULT_CURRENCY`), not from variables (#329).
- Metric names end at a lifecycle word (complete, done, finished): no `tenant{kind="schema.migrations.complete", outcome="failed"}`; build, compute and deliver are generic words (#329).

## 0.5.6

**What logast writes**
- A catch that returns or sets a value is a designed default (a fail-closed check, an unknown code mapped to OTHER, a missing key read as false): its line is DEBUG, with the exception's class as a key and no stack; its wording is generated only from a value named in words (DEFAULT_CURRENCY), never from the method's name; a record gets no logger. 0.5.5 wrote a WARN with the stack there (#325).
- A per-item check whose loop body is the try itself, and a loop that counts what it drops (`dropped++`), get no WARN line (#325, #326).
- An existing WARN in a catch of an expected signal (a client error, an exception named …Rejected / …Conflict / …NotFound / …Validation…, the IllegalArgumentException of an enum's valueOf) is not given the exception: no stack per business event (#326).
- A generic accessor takes its owner's name for uuid too (`phone.getUuid()` → `phoneUuid`) (#326).
- Metrics: a `@Profile` named by a constant, and `@ConditionalOnProperty` / `@ConditionalOnExpression` on an e2e / dev / test / seed property, count as test-only code; names keep acronyms with digits (e2e) and hyphenated words, stop at adverbs and "without", drop a leading gerund before a subject of its own, and a bare verb or participle gets its class's subject; a family led by a generic verb (handle, process, parse, …) is none (#326).
- The list of changes beyond logging knows a class's own logger fields, whatever their name (#326).
- On a build with a formatter (#237), the support classes the formatter laid out its own way count as up to date: a second apply no longer copies them again (found by the corpus run on a spring-javaformat service).

**Configuration**
- The naming lists are settings with today's lists as defaults, extended by a layer like `levels.clientErrors`: `levels.expectedExceptions` (words of an expected outcome's exception name), `metrics.nonProductionProfiles`, `metrics.genericWords`, `metrics.familyVerbs` (#327).

## 0.5.5

**What logast writes**
- Two inline names ending in the same word (`source item={}`, `clone item={}`) no longer become one key twice: each value keeps its own name (`sourceId`, `cloneId`) (#323).
- A personal-data term counts only as the name's head noun (`customerEmail`, `accessToken`, `phoneNumber`): `tokenAuthority`, `tokenType`, `tokenBucket`, `emailVerified` stay in log lines (#323).
- A catch in a `forEach` lambda that records the rejected item and moves on (returns, or ends the lambda) gets no WARN line, like one in a loop (#323).
- The started line logast adds to an HTTP endpoint is DEBUG: the access log and http.server.requests already record each request at INFO; jobs and listeners keep `logging.entryLevel` (#323).
- Metric families group by event and first word across the whole service (`broadcast{kind=modifier.group.created}` for one service per entity, each in its own package), then by event and last word in one package (#324).
- Metric names from a message are subjects, not sentences: camelCase split, cut at the first article, verb or preposition, at most four words; a generic single word ("line") gets its class's subject (#324).
- Code active only in a test or seed profile (`@Profile("e2e")`) or in a test-data package gets no counter (#324).
- The list of changes beyond logging leaves out counting calls (catalog members, `Outcomes.*`, counter increments) and the catalogs logast keeps: what is left is code that can run differently (#324).
- A metric catalog's `Registration` bean is named after the catalog's full name (`@Component("com.example.orders.OrderMetrics.Registration")`): two packages with a catalog of the same name no longer clash at startup (ConflictingBeanDefinitionException); a registration written unnamed by 0.5.4 gets the name when its catalog changes (#322).

**Files you edit**
- JSON schemas for logast.yaml (and company.yaml), messages.yaml, metrics.yaml, retry.yaml, traffic.yaml and the vocabulary worksheet: apply copies them into `.logast/schemas/` (kept in git) and every file names its schema on its first two lines (`# $schema:` for IntelliJ, `# yaml-language-server:` for VS Code), so the IDE completes and checks keys and values. A new logast.yaml ends with every setting and its default, commented; each decision file's header shows a filled-in example (#321).
- Schemas for the other files people edit: a fleet's repos.yaml, the knowledge files (knowledge.yml, .proposed, .decisions), fact mappings and the user config; `logast schemas [dir]` writes them all and `logast schemas --check <file>` checks a file against its schema (#321).

**CLI**
- Shell completion: `logast completion [bash|zsh]` prints a script for every command, option and option value (packs, steps), generated from the commands; install.sh installs the bash one where bash-completion finds it (#321).

**What logast writes**
- A catch that falls back to a value logs which, in words from the code, instead of waiting for a text: "Fell back to default currency" for a named value, "Balance fell back to 0" for a literal or an empty result (the method's subject first); marked `// logast:wording` like every generated line (#292).
- `.logast/reports/wording-todo.txt` lists the lines still in logast's generated words by their lasting inventory id; a line leaves the list once someone rewords it (#292).

**Findings**
- MDC_VALUE_UNVALIDATED (logging): an MDC value taken from a request header, a `@RequestHeader` / `@CookieValue` parameter or a query parameter with nothing that checks it first is reported (#278).
- AUDIT_RECORD_INCOMPLETE judges a published audit event with its listener: a listener that adds the acting user (it reads the security context, or calls a method that does) completes the record. AUDIT_RECORD_SECRET follows an entity on an event into the listener: one that writes chosen fields (the account's id) does not put the entity's password in the record (#282).

**Setup**
- The commented `levels.clientErrors` example also lists the exceptions an `@ExceptionHandler` answers with a 4xx (`@ResponseStatus`, a `ResponseEntity` / `ProblemDetail` with a 4xx status) (#279).
- traffic.yaml offers a commented pattern for each group of three or more endpoints without a rate under one path prefix (`"* /pledges/**"`): one value per group instead of one per endpoint (#279).
- The first logast.yaml follows how the code logs a caught exception: when most catch-block log lines pass no exception, `logging.exceptionStack: never`; when they log its class and almost never its message, `logging.exceptionMessage: never`; each with what was counted. Otherwise both are offered commented (#290).

**CLI**
- `apply --commit-per-step`: one commit per pipeline step that changed something (then one for what later passes add); each compiles, so a step is dropped with one `git revert` (#288).
- After writing, apply lists in `.logast/reports/tests.txt` the tests that use a changed class (with the Gradle command that runs them, one test task per module) and the changed classes no log-capturing test names; the summary says how many (#289).
- A build that applies spring-javaformat or Spotless gets its fix task (`format`, `spotlessApply`) run once after apply writes, so its format check still passes; `--no-format` leaves it out, and `logastApply` is finalized by the task instead (#237).
- `apply --until <step>` before the messages step no longer reports an id in both MDC and the message as CHECK FAILED: the messages step takes it out of the text.

## 0.5.4

**Log inventory**
- `.logast/inventory.jsonl`: every log call with an id that lasts across runs, whether logast added it, who last changed its text (logast, a person, generated wording) and a short history; a line keeps its id when lines are added above it or its text changes (#281).

**What logast writes**
- Counters added by default carry no `// logast:metric review` comment in the code: apply lists them, with how sure each name is, in `.logast/reports/metrics-review.txt` (#273).
- Call sites of one shape (three or more outcomes with the same event and last word in a package) share one metric with a `kind` tag (`Outcomes.countKind`) instead of a name each; an outcome the service's own metrics helper already counts gets no second counter (#273).
- Suffix keys say what the value is: two values the vocabulary maps to one key keep their own names and are not taken for the MDC value; `token.getUser().getId()` → `userId`; `kind.toLowerCase(…)` → `kind`; `e.getClass().getSimpleName()` → `errorType`. A name ending in Id/Uuid (`tokenDeviceId`) is not personal data.
- A text whose subject already says "failed" is not rephrased ("… failed with an HTTP error" stays).
- A catch in a loop that records the case and moves on (a rejected import row) gets no WARN line of its own.
- A noun left at the end of a sentence when its id moves to MDC goes with its preposition ("… for tenant" no longer dangles).
- A started line in a method whose parameters wrap gets the body's indent (#241).

**CLI**
- The launcher lets the heap grow to a third of the machine (was half), and a run that runs out of heap says how to give it more or run less at once, instead of dying silently next to other JVMs (#276).
- `apply --safe` holds back the source files whose changes go beyond logging in classes no test mentions, applies the rest, and lists what it held back (#316).
- Apply says how many log lines no longer carry their ids in the text (they are in MDC now), so tests asserting ids in log messages can be found (#315).

## 0.5.3

**What logast writes**
- SCHEDULED_WITHOUT_LOCK counts a job that runs its work through the team's own lock (`jobLock.runExclusive(TASK, this::run)`, ShedLock's `executeWithLock`) as locked (#298).
- UNBOUNDED_EXECUTOR leaves out a single-thread executor fed only through a compare-and-set guard (at most one task queued) (#299).
- The JSON log format is detected from the service's configuration without its comments; a logback file with its own JSON encoder (LogstashEncoder, …) owns the format: `structuredFormat: none`, no Boot property written next to it (#296).
- Code added at the top of a method whose parameters wrap is indented like the body, not like the wrapped parameter line (#241).
- A line that states an item's outcome ("Completed order {} …", "Archived {} …") keeps INFO in a loop over query data and is reported, not lowered (#309).
- A repository write gets no line of its own when every path to it already logs at INFO (#318); its level stays rate-based (#285).
- A catch that handles the outcome (a fallback value, a skip, a report entry) accepts any wording, not only "{subject} failed" (#319).
- An MdcScope never evaluates a value whose chain the code null-checks (`t.getTable() == null`, then `t.getTable().getUuid()`): no scope there, or the entry value is read null-safe at that step; in a body that is one `try` with catches the scope opens inside the `try` (an exception reading the value stays the code's own to catch).
- An id counts as in MDC only where a scope in the method covers the line: a line before the scope or in a catch outside it keeps its id.
- Lists of plain values (strings, numbers, enums, UUIDs, dates) and `.limit(n)` streams stay as logged; only collections of entities become `.size()`.
- A log-and-rethrow line that carries any value besides the exception is never deleted: an id in MDC here is not in MDC where the rethrown exception is logged.
- An added line never calls the argument expression again (no query re-run in a log argument); a write per loop item gets no line per item; any existing line counts, so a lowered line is not added again (#314).
- Generated wording: "Menu categories saved" (no "Entity" suffix, English plurals); a pipeline is named after its source (`openOrderIds`, not `toList`); a startup check gets no "completed" line and no "event handling" wording; `(order {})` for an id in MDC goes with it (#310).

**CLI**
- `support publish --repo …`, run in a service, records `support.repository` (and dependency mode) in its logast.yaml, so apply adds that repository with the starter; without one, the starter order says the build must resolve it (#295).
- A fix an earlier apply made and a person changed back is left as changed on the next apply (`Left as you changed them (N)`); `--redo` applies it again (#317).
- Apply lists the changes beyond logging (code that can run differently: scopes, moved evaluations, deleted or added statements, build and configuration files) as `file:line method — what`, and writes `.logast/reports/behavioural.txt` (#316).
- The test check no longer reports a static import from a library the main classpath lacks (Mockito, spring-test) as a break (#320).

## 0.5.2

**What logast writes**
- Ids read into locals one after the other get one MdcScope after the last declaration, not one nested scope per id (#311).
- A labelled value in parentheses (`not found (order {})`) goes with its noun (#310).
- MDC_KEY_NOT_IN_LOG_OUTPUT no longer adds keys that shadow the encoder's own fields (`timestamp`, `level`, `message`, …), and no longer trips its self-check when other fixes of the same round add keys (#296).

**CLI**
- The test check (#279) compiles only the tests of classes whose API changed (signatures, supertypes, annotations, instance fields): log lines and MDC scopes cannot break a test, and compiling every test that mentions a changed class took most of an apply on a large service.
- A Java package named `build` or `out` (`…common.build`) is source: parsed, copied into the scratch folder and written back (#313).
- Install without a checkout: `curl -fsSL https://raw.githubusercontent.com/magyar-attila-317/logast/main/install.sh | bash` downloads the latest release (`--version x.y.z` a given one), checks its sha256 and installs it; `logast update [version]` replaces an install the same way. Releases carry `logast-x.y.z.zip.sha256` and a version-less `logast.zip` (the latest).
- The compile check also sees constructors Lombok generates (`@RequiredArgsConstructor`) on classes a test or an edited file uses (#305).
- Apply rounds re-parse only the files that changed, against classes compiled from the same work tree; a round parses in full when that cannot be exact (a removed file, a changed API, many changed files). `LOGAST_PARSE=full` restores full parses; `LOGAST_TIMING=1` shows what each round did (#308).

## 0.5.1

**What logast writes**
- A key for a method whose body already is one MdcScope joins that scope's `MdcScope.of(…)` call instead of nesting a second scope (#311).
- Wording: a collection endpoint names what it creates (`POST /menu/categories` → "Category creation started"), a sub-resource's update or removal says so ("Item image deletion"), acronyms with digits stay ("E2E data seeder"), and "Starting X..." becomes "X started" without leftover dots (#307).
- A job that only hands its work to an executor gets no "completed" line; a started line goes after the job's leading `if (…) return;` guards; an event listener without a known rate gets no INFO outcome line; a class with several scheduled jobs names each by its method (#312).
- MDC keys the code writes are added to a JSON encoder's `includeMdcKeyName` list in logback-spring.xml / logback.xml, so ids moved into MDC reach the JSON logs (MDC_KEY_NOT_IN_LOG_OUTPUT, #296).
- A chain of labelled values (`thing {} order {}`) loses its nouns along with the values, instead of leaving "thing order" behind (#310).
- Generated job and listener lines keep acronyms ("NTAK reporting started"), say "… event handling" for a listener of an event that names what happened, and name the method when one class has several such entrypoints, so two never log the same line (#307).
- No started line in a job that runs more than `levels.addedInfoMaxPerDay` times a day (a 60 s poller), nor in an application event listener without a traffic.yaml rate (an AFTER_COMMIT listener runs as often as its publishers) (#306).
- An `Object[]` passed as SLF4J's varargs array is no longer rewritten to `.length` (#303).
- A line in a rethrowing catch that does not log the exception (a FAILED status line) is never deleted; a logged-and-rethrown line that carries other values is kept with a note (#304).
- The errors pack appends the cause right after the last argument, so `, e);` never starts a line (#301).
- `init` writes `entrypoints.trustInboundTrace` explicitly, so a changed default never changes a service's trust.
- `management.tracing.sampling.probability` is proposed, not written, unless `tracing.samplingProbability` in logast.yaml chooses it (#297).
- Callers' traces continue by default again (`entrypoints.trustInboundTrace: true`): the propagation lockdown (`consume: []`, `produce: [w3c]`, no baggage) is written only for a service that sets it to false (#270).
- An exception policy: `logging.exceptionStack: never` / `exceptionMessage: never` log the caught exception's class only (`[errorType=…]`) (#278).
- `logging.structuredProfiles: [prod, …]`: the JSON console format goes into those profiles' config only; dev, test and local keep plain logs (#278).
- Code that withholds an exception on purpose (a "deliberately" comment, a redacting helper) is reported, not changed (#290).
- AUDIT_RECORD_SECRET no longer reports an event's source, a Spring bean or collaborator fields (`passwordEncoder`); AUDIT_BEFORE_COMMIT no longer counts listeners routed by a SpEL `condition` as an early write (#282).
- The order adding a GitHub Packages repository says a token is needed even to read, and names workflows without `packages: read` (#277).
- Setup offers the service's own `@ResponseStatus(4xx)` exceptions as `levels.clientErrors` (#279).
- `messages.yaml` asks for at most `logging.wordingQueue` (50) texts at once, the most severe first (#292).

**CLI**
- The compile check runs Lombok on the classes an edited file uses: their getters no longer read as new errors (#305).
- `logast --version` names the release tag in a release zip (it named the previous tag, #302).
- `apply --path <glob>`: one batch of a big service; REJECTED or CHECK FAILED exits 1 (#288).
- A test the change breaks (a changed signature) is a CHECK FAILED line naming it (#279).
- One progress line per step off a terminal; one apply per project at a time; a note when a run was killed (#293).

## 0.5.0

**What logast writes**

**Behaviour and trust: proposed, not changed** — a pack no longer changes what a request returns, what the service trusts or what callers see unless the team chose it.
- HTTP client and database query timeouts are written only when `logast.yaml` (or a policy it extends) sets `resilience.httpConnectTimeout` / `httpReadTimeout` / `dbQueryTimeout`; otherwise the finding proposes the value (#271).
- Adding the tracing starter keeps the service's trust in callers: `management.tracing.propagation.consume: []`, `produce: [w3c]`, `baggage.enabled: false`, unless `entrypoints.trustInboundTrace: true` or the service configures propagation itself (#270).
- The trace id in error bodies (`logging-support.problem-trace-id.enabled`) is proposed, not switched on; setting the property (true or false) decides it (#291).

**Fewer, better lines**
- A write endpoint gets a "… started" line only when its rate is known and at most `levels.addedInfoMaxPerDay` (1000/day); a repository save/delete line is INFO only on paths known to be that quiet, else DEBUG (#285).
- `traffic.yaml` takes patterns (`"* /api/admin/**": 10`; own value > schedule > most specific pattern) (#279, part).
- A per-item line that reports a state change or a mismatch ("status changed: … -> OFFLINE", "price discrepancy") keeps its level and is reported instead of lowered (#286).
- A startup listener is observed as the work it starts (named after it); one that only sets up is not; frequent sweeps log no INFO per run (#272).

**Meaning kept**
- An MDC `traceId` that holds the service's own id (a correlation id from a header) is renamed to `correlationId` in every put, remove and get, not deleted; a value from a parameter or field is kept and reported (#269).
- A repository save inside a return expression is logged before the return (`var saved = …; log…; return saved.getId();`) (#284).
- A metrics catalog whose simple name exists in several packages is called by its full name (#274).

**CLI**
- `apply --skip lines,levels`: leave steps out; the others apply and compile (#287).
- The compile gate runs javac's flow analysis even on a partial classpath (unreachable code, a missing return) (#284).
- `--dry-run` writes nothing, decision files included; a `--pack` run keeps other packs' decision entries (#275).
- Killed runs: the scratch copy is removed (shutdown hook, or the next run's sweep) (#283).


**Compatibility**
- CLI 0.5.0 writes calls into `dev.logast:logging-support:0.5.0`; services in dependency mode publish that version into their registry (`logast support publish --version 0.5.0 --repo github.com/<owner>/<repo>`).
- E2e snapshots changed for #270, #271, #272, #285, #291 (reviewed per change in the commits).
