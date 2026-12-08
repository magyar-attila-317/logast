package dev.logast.cli;

import dev.logast.Build;
import dev.logast.Logast;
import dev.logast.ShapeExport;
import dev.logast.export.Export;
import dev.logast.facts.Evidence;
import dev.logast.facts.FactWriter;
import dev.logast.facts.Header;
import dev.logast.facts.Node;
import dev.logast.policy.FleetHome;
import dev.logast.fleet.FleetRepos;
import dev.logast.fleet.NamedFleet;
import dev.logast.gap.GapBundle;
import dev.logast.gap.GapSearch;
import dev.logast.kb.Gaps;
import dev.logast.kb.KnowledgeBase;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * #383: a code shape logast cannot discover, reported from the machine that has the code. {@code logast gap <fleet>}
 * lists the contradictions in the fleet's facts; {@code logast gap <fleet> <id>} (or {@code --service s --expect kind})
 * searches the service for where the connection could come from and writes the anonymised slice as one bundle of text
 * to paste elsewhere; {@code logast gap unpack <file>} rebuilds the slice there and checks the gap shows again.
 */
@Command(name = "gap", description = "Report what logast cannot discover: list the contradictions in a fleet's facts "
        + "(a service that uses tables but connects to no database, Kafka topics but no broker); with an id, or "
        + "--expect, write an anonymised bundle of the code that matters, to paste where logast is worked on",
        subcommands = {GapCmd.Unpack.class, GapCmd.Qr.class})
final class GapCmd implements Callable<Integer> {
    static final int MAX_CHARS = 30_000;

    @Parameters(index = "0", arity = "0..1", defaultValue = ".", description = "A fleet (name or folder) or a service root")
    String target;
    @Parameters(index = "1", arity = "0..1", description = "The gap to report, as `logast gap <target>` lists it (database:<service>)")
    String id;
    @Option(names = "--expect", description = "What logast should have found: database or kafka (with --service in a fleet)")
    String expect;
    @Option(names = "--service", description = "With --expect in a fleet: the service")
    String service;
    @Option(names = "--at", split = ",", description = "A file (File.java or File.java:42) that should be in the report; repeatable")
    List<String> at = new ArrayList<>();
    @Option(names = "--note", description = "A sentence for the report: what you expected (kept as written: no company names)")
    String note;
    @Option(names = "--copy", description = "Also put the bundle on the clipboard")
    boolean copy;
    @Option(names = "--issue", description = "Also open a new logast issue in the browser, filled in with the bundle (the "
            + "repository is public: read it, then submit); a bundle too long for the link goes to the clipboard")
    boolean issue;
    @Option(names = "--qr", description = "Also write the bundle as QR codes (qr-01.png …) to photograph; unpack reads the photos")
    boolean qr;
    @Option(names = "--qr-chars", defaultValue = "" + GapQr.PART_CHARS, description = "Characters per QR code (up to "
            + GapQr.MAX_PART_CHARS + "): larger codes, fewer of them; a phone's QR reader takes the largest from a full screen")
    int qrChars;
    @Option(names = "--public-group", split = ",", description = "A library group/package whose names may stay (as `logast shape`)")
    List<String> publicGroups = new ArrayList<>();
    @Option(names = "--classpath-file", description = "The service's classpath file (default: its .logast/classpath*.txt, else the fleet's cache)")
    Path classpathFile;
    @Mixin
    Fleet.FleetsDir fleetsDir;
    /** The member's repo (its clone, or the folder it joined from): the fleet's classpath cache is per root in it. */
    private Path memberRepo;

    /** Where the facts come from: a fleet's knowledge base, or one service exported for this run. */
    private record Scope(Path fleet, Path root, KnowledgeBase kb, Export.Analysed analysed) {
    }

    @Override
    public Integer call() throws IOException {
        Scope scope = scope();
        if (scope == null) {
            return 2;
        }
        if (id == null && expect == null) {
            return list(scope);
        }
        String kind;
        String svc;
        if (id != null) {
            int colon = id.indexOf(':');
            kind = colon < 0 ? "" : id.substring(0, colon);
            svc = colon < 0 ? "" : id.substring(colon + 1);
        } else {
            kind = expect;
            svc = service != null ? service : scope.root() != null ? only(scope.kb()) : null;
        }
        if (!Gaps.KINDS.contains(kind)) {
            Out.warn("gap: not a kind logast reports: '" + kind + "' (" + String.join(", ", Gaps.KINDS) + ")");
            return 2;
        }
        Map<String, String> services = Gaps.services(scope.kb());
        if (svc == null || !services.containsKey(svc)) {
            Out.warn("gap: no service '" + svc + "' in the facts; known: " + String.join(", ", services.keySet()));
            return 2;
        }
        return report(scope, kind, svc, services.get(svc));
    }

    private Scope scope() throws IOException {
        Path fleet = null;
        FleetHome.Env env = fleetsDir.env();
        if (FleetHome.validName(target) && !Files.isDirectory(Path.of(target))) {
            Path dir = FleetHome.fleetDir(env, target).dir();
            if (!NamedFleet.exists(dir)) {
                Out.warn("gap: no fleet named " + target + " and no folder of that name");
                return null;
            }
            fleet = dir;
        } else if (NamedFleet.exists(Path.of(target)) || Files.isDirectory(Path.of(target).resolve("kb"))) {
            fleet = Path.of(target).toAbsolutePath().normalize();
        }
        if (fleet != null) {
            Path kbDir = fleet.resolve("kb");
            if (!Files.isDirectory(kbDir)) {
                Out.warn("gap: the fleet has no knowledge base yet: `logast fleet " + target + " --kb` makes it");
                return null;
            }
            return new Scope(fleet, null, KnowledgeBase.load(List.of(kbDir)), null);
        }
        Path root = Path.of(target).toAbsolutePath().normalize();
        List<Path> cp = Logast.classpath(root, classpathFile);
        Export.Analysed analysed = Export.analyse(root, cp, Logast.policy(root, null));
        Path tmp = Files.createTempDirectory("logast-gap-kb-");
        try {
            try (Writer w = Files.newBufferedWriter(tmp.resolve("service.java.jsonl"))) {
                Export.java(root, analysed, NamedFleet.serviceName(root), Build.id(), null, w, null, false);
            }
            return new Scope(null, root, KnowledgeBase.load(List.of(tmp)), analysed);
        } finally {
            deleteDir(tmp);
        }
    }

    private int list(Scope scope) {
        List<Gaps.Gap> gaps = Gaps.of(scope.kb());
        if (gaps.isEmpty()) {
            System.out.println("no contradictions in the facts" + (scope.root() != null
                    ? " (one service without its deployments: from a fleet, `logast gap <fleet>`, the deployments count too)" : ""));
            System.out.println("something logast should have found and did not: logast gap " + target + " --expect <database|kafka>"
                    + (scope.fleet() != null ? " --service <name>" : ""));
            return 0;
        }
        Gaps.Unlinked unlinked = scope.fleet() != null ? Gaps.unlinked(scope.kb()) : new Gaps.Unlinked(List.of(), List.of(), List.of());
        for (Gaps.Gap g : gaps) {
            System.out.println(g.id() + "  " + g.summary()
                    + (unlinked.services().contains(g.service()) ? " (no deployment is linked to it)" : ""));
            g.evidence().forEach(e -> System.out.println("    " + e));
        }
        List<String> gapServices = gaps.stream().map(Gaps.Gap::service).filter(unlinked.services()::contains).distinct().toList();
        if (!gapServices.isEmpty() && !unlinked.workloads().isEmpty()) {
            System.out.println();
            System.out.println("no deployment is linked to " + gapServices.size() + " of them, so their deployment env is unknown; "
                    + "deployments no service is linked to:");
            System.out.println("    " + String.join(", ", unlinked.workloads()));
            System.out.println("when one of these runs a service, say so in kb/knowledge.yml (services: {\"" + gapServices.getFirst()
                    + "\": [<deployment>]}, the service's name as shown here) and run logast gap " + target + " again");
        }
        if (!unlinked.entries().isEmpty()) {
            System.out.println();
            System.out.println("kb/knowledge.yml services: entries that link nothing (an entry needs a service's name as shown above "
                    + "and a deployment's name, in any order):");
            unlinked.entries().forEach(e -> System.out.println("    " + e));
        }
        System.out.println();
        System.out.println("report one: logast gap " + target + " <id>   (writes an anonymised bundle to review and paste)");
        return 0;
    }

    private int report(Scope scope, String kind, String svc, String repo) throws IOException {
        Path root = scope.root() != null ? scope.root() : memberRoot(scope, svc, repo);
        if (root == null) {
            return 2;
        }
        List<Path> cp = scope.analysed() != null ? scope.analysed().classpath() : KbExport.classpath(root,
                scope.fleet().resolve(".cache/kb-classpath").resolve(repo).resolve(KbExport.slug(memberRepo, root)), classpathFile, true);
        if (cp.isEmpty()) {
            Out.warn("gap: no classpath for " + root + ": types stay unresolved (`logast classpath " + root + "` reads it)");
        }
        Export.Analysed analysed = scope.analysed() != null ? scope.analysed() : Export.analyse(root, cp, Logast.policy(root, null));
        Map<String, Map<String, String>> deploy = Gaps.deployedEnv(scope.kb(), svc);
        GapSearch.Result found = GapSearch.search(analysed.analysis(), kind, at, deploy);
        ShapeExport anon = ShapeExport.prepared(analysed.analysis(), publicGroups);

        Map<String, String> files = new LinkedHashMap<>();
        for (String rel : found.javaFiles()) {
            files.put(anon.path(rel), anon.java(Files.readString(root.resolve(rel))));
        }
        for (String rel : found.configFiles()) {
            files.put(anon.path(rel), anon.config(Files.readString(root.resolve(rel))));
        }
        deploy.forEach((env, vars) -> {
            StringBuilder sb = new StringBuilder();
            vars.forEach((k, v) -> sb.append(anon.text(k)).append('=').append(anon.value(v)).append('\n'));
            files.put("deploy/" + env + ".env", sb.toString());
        });
        files.put("libraries.txt", anon.libraryList(cp));

        Outcome self = reproduce(files, cp, kind);
        String anonSvc = anon.text(svc);
        Gaps.Gap contradiction = Gaps.of(scope.kb()).stream().filter(g -> g.id().equals(kind + ":" + svc)).findFirst().orElse(null);
        StringBuilder prose = new StringBuilder();
        prose.append("# logast gap: ").append(kind).append(" of ").append(anonSvc).append("\n\n");
        prose.append("**Expected:** ").append(note != null ? note : kind.equals(Gaps.DATABASE)
                ? "the service connects to a database server" : "the service connects to Kafka brokers").append("\n\n");
        prose.append("**logast found:** ").append(contradiction != null ? contradiction.summary()
                : "no " + (kind.equals(Gaps.DATABASE) ? "database server" : "broker address") + " for it").append('\n');
        if (contradiction != null) {
            contradiction.evidence().forEach(e -> prose.append("- ").append(e.contains(": ") ? e.substring(0, e.indexOf(": ") + 2)
                    + anon.text(e.substring(e.indexOf(": ") + 2)) : e).append('\n'));
        }
        Gaps.known(scope.kb(), kind, svc).forEach(k -> prose.append("- ").append(anon.text(k)).append('\n'));
        prose.append("\n## Where logast looked\n\n");
        if (found.signals().isEmpty()) {
            prose.append("Nothing in the code, its configuration, its libraries or its deployments looks like it sets the connection up.\n");
        }
        found.signals().forEach(s -> prose.append("- ").append(s.render(anon::path, n -> dev.logast.parse.PublicNames.publicName(n.split(":")[0], publicGroups)
                ? n : anon.text(n))).append('\n'));
        prose.append("\n## Self-check\n\n").append(self.text()).append('\n');
        prose.append("\nThe files below are the slice: the code that sets a connection up, the configuration, each environment's "
                + "deployment env (`deploy/`), the libraries. Names are replaced (qa, qb, …); `logast gap unpack` rebuilds it.\n");

        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("kind", kind);
        fields.put("service", anonSvc);
        fields.put("logast", Build.id());
        fields.put("selfCheck", self.reproduced() ? "reproduces" : "does not reproduce");
        String bundle = new GapBundle(fields, prose.toString(), files).render();

        Path base = scope.fleet() != null ? scope.fleet().resolve(".cache/gap") : root.resolve(".logast/gap");
        Path dir = base.resolve(kind + "-" + svc.replaceAll("[^A-Za-z0-9._-]", "_"));
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("report.md"), bundle);
        Files.writeString(dir.resolve("kept-words.txt"), "# words that stayed as they are: check them before sending\n"
                + String.join("\n", anon.kept()) + "\n");
        Files.writeString(dir.resolve("mapping.txt"), anon.mapping());
        System.out.println("wrote " + dir.resolve("report.md") + " (" + files.size() + " files, " + bundle.length() + " characters)");
        System.out.println("self-check: " + (self.reproduced() ? "the slice shows the same gap" : "the slice does NOT show the gap (see the report)"));
        System.out.println("before sending: read it, and the words that stayed: " + dir.resolve("kept-words.txt")
                + " (" + anon.kept().size() + "); the mapping back stays here: " + dir.resolve("mapping.txt"));
        if (bundle.length() > MAX_CHARS) {
            Out.warn("gap: the bundle is " + bundle.length() + " characters, more than a paste carries safely (" + MAX_CHARS
                    + "); the largest files: " + largest(files) + ". Leave some out by deleting their blocks: unpack then "
                    + "says the checksum does not match, which is expected after that edit");
        }
        if (qr && !badQrChars(qrChars)) {
            printQr(GapQr.write(bundle, dir, qrChars));
        }
        if (copy) {
            System.out.println(copyToClipboard(bundle) ? "copied to the clipboard" : "no clipboard tool found (pbcopy, wl-copy, xclip, xsel, clip): copy the file");
        }
        if (issue) {
            GapIssue.Link link = GapIssue.link("gap: " + kind + " of " + anonSvc, bundle);
            if (!link.withBundle()) {
                System.out.println("the bundle is too long for the link: " + (copyToClipboard(bundle)
                        ? "it is on the clipboard: paste it into the Bundle field" : "attach " + dir.resolve("report.md") + " to the issue"));
            }
            System.out.println((GapIssue.open(link.url()) ? "opened a new issue in the browser" : "open this link")
                    + " (nothing is posted until you submit; the repository is public: read the bundle first):\n" + link.url());
        }
        return 0;
    }

    private static boolean badQrChars(int chars) {
        if (chars >= 100 && chars <= GapQr.MAX_PART_CHARS) {
            return false;
        }
        Out.warn("gap: --qr-chars takes 100 to " + GapQr.MAX_PART_CHARS + ", not " + chars);
        return true;
    }

    static void printQr(List<Path> codes) {
        System.out.println("wrote " + codes.size() + " QR code(s): " + codes.getFirst().getParent().resolve("qr-*.png")
                + "; photograph each one full screen (any order); `logast gap unpack <photos>` reads them");
    }

    /** A fleet member's code: the folder it joined from, else its clone of repos.yaml; the service's own root in it. */
    private Path memberRoot(Scope scope, String svc, String repo) {
        Map<String, Path> members = NamedFleet.members(scope.fleet());
        Path root = members.getOrDefault(svc, members.get(repo));
        if (root == null) {
            Path clone = scope.fleet().resolve(FleetRepos.CACHE).resolve(repo);
            root = Files.isDirectory(clone) ? clone : null;
        }
        if (root == null) {
            Out.warn("gap: the code of " + svc + " (repo " + repo + ") is not on this machine: `logast fleet " + target
                    + " --refresh` clones the repos of repos.yaml");
            return null;
        }
        root = root.toAbsolutePath().normalize();
        memberRepo = root;
        for (KnowledgeBase.Fact<Node> f : scope.kb().nodes()) {
            Evidence ev = f.fact().evidence();
            if (f.fact().id().equals("service:" + svc) && ev != null && ev.root() != null && !ev.root().isBlank()
                    && Files.isDirectory(root.resolve(ev.root()))) {
                return root.resolve(ev.root());
            }
        }
        return root;
    }

    private static String only(KnowledgeBase kb) {
        Set<String> s = Gaps.services(kb).keySet();
        return s.size() == 1 ? s.iterator().next() : null;
    }

    private static String largest(Map<String, String> files) {
        return files.entrySet().stream().sorted(Comparator.comparingInt((Map.Entry<String, String> e) -> e.getValue().length()).reversed())
                .limit(3).map(e -> e.getKey() + " (" + e.getValue().length() + ")").reduce((a, b) -> a + ", " + b).orElse("");
    }

    /** Whether the slice, exported on its own with its deployments' env, shows the gap: no server of the kind. */
    record Outcome(boolean reproduced, String text) {
    }

    static Outcome reproduce(Map<String, String> files, List<Path> classpath, String kind) throws IOException {
        Path dir = Files.createTempDirectory("logast-gap-");
        try {
            return reproduce(dir, files, classpath, kind);
        } finally {
            deleteDir(dir);
        }
    }

    /** Writes the slice into {@code dir} (kept), exports it and reads its servers. */
    static Outcome reproduce(Path dir, Map<String, String> files, List<Path> classpath, String kind) throws IOException {
        Map<String, Map<String, String>> deploy = new TreeMap<>();
        for (var e : files.entrySet()) {
            Path p = dir.resolve(e.getKey()).normalize();
            if (!p.startsWith(dir)) {
                throw new GapBundle.Damaged("a file's path leaves the slice: " + e.getKey());
            }
            Files.createDirectories(p.getParent());
            Files.writeString(p, e.getValue());
            if (e.getKey().startsWith("deploy/") && e.getKey().endsWith(".env")) {
                Map<String, String> vars = new TreeMap<>();
                e.getValue().lines().filter(l -> l.contains("=")).forEach(l -> vars.put(l.substring(0, l.indexOf('=')), l.substring(l.indexOf('=') + 1)));
                deploy.put(e.getKey().substring("deploy/".length(), e.getKey().length() - ".env".length()), vars);
            }
        }
        if (Stream.of("build.gradle", "build.gradle.kts").noneMatch(b -> Files.exists(dir.resolve(b)))) {
            Files.writeString(dir.resolve("build.gradle.kts"), "plugins { java }\n");
        }
        Path facts = Files.createDirectories(dir.resolve(".logast/gap-facts"));
        StringWriter out = new StringWriter();
        Export.java(dir, classpath, Logast.policy(dir, null), "gap", Build.id(), out);
        // the slice holds only the code that matters, seldom the entry point: it is the reported service, no library
        Files.writeString(facts.resolve("gap.java.jsonl"), out.toString().replace("\"library\":true,", "").replace(",\"library\":true", ""));
        try (Writer w = Files.newBufferedWriter(facts.resolve("gap.deploy.jsonl"));
             FactWriter fw = new FactWriter(w, Header.of("helm", Build.id(), "gap", null))) {
            deploy.forEach((env, vars) -> fw.node(new Node("deployment:gap", "deployment", env, Map.of("env", vars),
                    Evidence.at("deploy/" + env + ".env", null))));
        }
        KnowledgeBase kb = KnowledgeBase.load(List.of(facts));
        Set<String> services = Gaps.services(kb).keySet();
        boolean missing = !services.isEmpty() && services.stream().allMatch(s -> Gaps.missing(kb.servers(), kind, s));
        List<String> known = new ArrayList<>();
        services.forEach(s -> known.addAll(Gaps.known(kb, kind, s)));
        String what = kind.equals(Gaps.DATABASE) ? "database server" : "broker address";
        return new Outcome(missing, missing
                ? "Exported on its own, with the deployments' env below, the slice gives no " + what + " either: it shows the gap."
                : "Exported on its own, the slice DOES give a " + what + " (" + String.join("; ", known) + "): the gap is "
                + "elsewhere, in what the slice left out (point at it with --at).");
    }

    private static boolean copyToClipboard(String text) {
        for (List<String> cmd : List.of(List.of("pbcopy"), List.of("wl-copy"), List.of("xclip", "-selection", "clipboard"),
                List.of("xsel", "--clipboard", "--input"), List.of("clip"))) {
            try {
                Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                try (OutputStream o = p.getOutputStream()) {
                    o.write(text.getBytes(StandardCharsets.UTF_8));
                }
                if (p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0) {
                    return true;
                }
            } catch (IOException e) {
                // not installed: the next one
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    static void deleteDir(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }

    @Command(name = "qr", description = "Write a bundle (a report.md, also one edited by hand) as QR codes next to it, to photograph")
    static final class Qr implements Callable<Integer> {
        @Parameters(index = "0", description = "The bundle file")
        Path file;
        @Option(names = "--qr-chars", defaultValue = "" + GapQr.PART_CHARS, description = "Characters per QR code (up to "
                + GapQr.MAX_PART_CHARS + ")")
        int qrChars;

        @Override
        public Integer call() throws IOException {
            if (badQrChars(qrChars)) {
                return 2;
            }
            String text = Files.readString(file);
            try {
                GapBundle.parse(text);
            } catch (GapBundle.Damaged e) {
                Out.warn("gap qr: " + e.getMessage() + " (encoded anyway: unpack will say the same)");
            }
            Path dir = file.toAbsolutePath().getParent();
            printQr(GapQr.write(text, dir, qrChars));
            return 0;
        }
    }

    @Command(name = "unpack", description = "Rebuild a gap bundle's slice (a file, - for standard input, or photos of its QR codes), export it and "
            + "check that it shows the gap")
    static final class Unpack implements Callable<Integer> {
        @Parameters(arity = "1..*", description = "The bundle: a file, - to read it from standard input, photos of its QR codes, or files with the codes' text (LG1 …)")
        List<String> sources;
        @Option(names = "--to", description = "Where to write the slice (default: a new temporary folder)")
        Path to;

        @Override
        public Integer call() throws IOException {
            String text = read(sources);
            if (text == null) {
                return 2;
            }
            GapBundle b;
            try {
                b = GapBundle.parse(text);
            } catch (GapBundle.Damaged e) {
                Out.warn("gap unpack: " + e.getMessage());
                return 2;
            }
            Path dir = to != null ? Files.createDirectories(to).toAbsolutePath().normalize() : Files.createTempDirectory("logast-gap-");
            List<String> missing = new ArrayList<>();
            List<Path> cp = classpath(b.files().getOrDefault("libraries.txt", ""), missing);
            String kind = b.field("kind");
            if (!Gaps.KINDS.contains(String.valueOf(kind))) {
                Out.warn("gap unpack: the bundle's kind '" + kind + "' is not one this logast knows (" + String.join(", ", Gaps.KINDS) + ")");
                return 2;
            }
            Outcome o = reproduce(dir, b.files(), cp, kind);
            System.out.println("gap: " + kind + " of " + b.field("service") + " (reported with logast " + b.field("logast")
                    + ", self-check there: " + b.field("selfCheck") + ")");
            System.out.println("slice: " + dir + " (" + b.files().size() + " files)");
            System.out.println("libraries: " + (cp.size()) + " found in the local caches" + (missing.isEmpty() ? ""
                    : ", " + missing.size() + " not (" + String.join(", ", missing.stream().limit(5).toList())
                    + (missing.size() > 5 ? ", …" : "") + "): their types stay unresolved"));
            System.out.println("here: " + o.text());
            return o.reproduced() ? 0 : 1;
        }

        /** The bundle's text: a file, standard input, or the QR codes in photos (null: said why not). */
        static String read(List<String> sources) throws IOException {
            List<String> texts = new ArrayList<>();
            String bundle = null;
            for (String s : sources) {
                if (GapQr.isImage(s)) {
                    List<String> found = GapQr.decode(Path.of(s));
                    if (found.isEmpty()) {
                        Out.warn("gap unpack: no QR code readable in " + s + ": photograph it again, from further away with the 2x "
                                + "camera, or read it with the phone's camera and paste its text into a file");
                    }
                    texts.addAll(found);
                    continue;
                }
                String text = s.equals("-") ? new String(System.in.readAllBytes(), StandardCharsets.UTF_8) : Files.readString(Path.of(s));
                List<String> parts = GapQr.partLines(text);
                if (parts.isEmpty()) {
                    bundle = text;   // the bundle itself
                } else {
                    texts.addAll(parts);   // #384: codes a phone read, pasted as text
                }
            }
            if (texts.isEmpty() && bundle != null) {
                return bundle;
            }
            GapQr.Assembled a = GapQr.assemble(texts);
            if (a.bundle() == null) {
                Out.warn("gap unpack: " + a.problem());
            }
            return a.bundle();
        }

        /** Each group:artifact:version of the list, from Gradle's cache or the local Maven repository. */
        static List<Path> classpath(String libraries, List<String> missing) {
            Path home = Path.of(System.getProperty("user.home"));
            Path gradle = home.resolve(".gradle/caches/modules-2/files-2.1");
            Path maven = home.resolve(".m2/repository");
            List<Path> out = new ArrayList<>();
            for (String l : libraries.lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#")).toList()) {
                String[] c = l.split(":");
                if (c.length < 3) {
                    continue;
                }
                Path jar = null;
                Path versions = gradle.resolve(c[0]).resolve(c[1]).resolve(c[2]);
                if (Files.isDirectory(versions)) {
                    try (Stream<Path> s = Files.walk(versions, 2)) {
                        jar = s.filter(p -> p.getFileName().toString().equals(c[1] + "-" + c[2] + ".jar")).findFirst().orElse(null);
                    } catch (IOException e) {
                        jar = null;
                    }
                }
                Path m2 = maven.resolve(c[0].replace('.', '/')).resolve(c[1]).resolve(c[2]).resolve(c[1] + "-" + c[2] + ".jar");
                jar = jar != null ? jar : Files.isRegularFile(m2) ? m2 : null;
                if (jar != null) {
                    out.add(jar);
                } else {
                    missing.add(l);
                }
            }
            return out;
        }
    }
}
