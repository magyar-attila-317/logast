package dev.logast.export;

import dev.logast.Analysis;
import dev.logast.model.ClassInfo;
import dev.logast.model.MethodInfo;
import org.openrewrite.java.tree.J;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * #398: where a service's Quartz jobs get their schedules (#187 the code next to the job, #189 the configuration,
 * #190 enum constants, #198 setCronExpression back to the configuration, #208 several JobDetails of one class), for
 * {@link JavaExtractor}'s job facts. One instance per extracted service: it keeps what one step finds for the next
 * (the enum jobs, the triggers the configuration binds).
 */
final class QuartzSchedules {
    private final Analysis a;
    private final Path root;

    QuartzSchedules(Analysis a, Path root) {
        this.a = a;
        this.root = root;
    }

    private static final Pattern CLASS_LITERAL = Pattern.compile("\\b([A-Z][A-Za-z0-9_]*)\\.class\\b");
    private static final Pattern CRON_CALL = Pattern.compile("(?:cronSchedule|cronScheduleNonvalidatedExpression|setCronExpression|"
            + "withCronSchedule|cronExpression|new\\s+CronExpression)\\s*\\(\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([A-Za-z_][A-Za-z0-9_.]*))\\s*\\)");


    /**
     * #187: job class → its cron, where the code builds the schedule next to the class: in one method (one job class
     * literal and a cron), else in one class (a configuration with one job and its trigger). A cron in a constant is
     * read from the constant; ambiguous places (two jobs, two crons) give none.
     */
    Map<String, String> quartzSchedules(Map<String, ClassInfo> jobs) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, List<String[]>> perClass = new LinkedHashMap<>();   // class → [job, cron] found in its methods
        for (MethodInfo m : a.index.methods()) {
            String text = m.decl().getBody() == null ? "" : m.decl().getBody().printTrimmed();
            if (!text.contains(".class")) {
                continue;
            }
            java.util.Set<String> js = new java.util.LinkedHashSet<>();
            Matcher cl = CLASS_LITERAL.matcher(text);
            while (cl.find()) {
                String n = cl.group(1);
                jobs.values().stream().filter(j -> j.simpleName().equals(n) && !j.decl().hasModifier(J.Modifier.Type.Abstract))
                        .findFirst().ifPresent(j -> js.add(j.fqn()));
            }
            java.util.Set<String> cs = new java.util.LinkedHashSet<>();
            Matcher cr = CRON_CALL.matcher(text);
            while (cr.find()) {
                String v = cr.group(1) != null ? cr.group(1) : constant(m.owner(), cr.group(2));
                if (v != null) {
                    cs.add(v);
                }
            }
            List<String[]> found = perClass.computeIfAbsent(m.owner().fqn(), k -> new ArrayList<>());
            js.forEach(j -> found.add(new String[]{j, null}));
            cs.forEach(c -> found.add(new String[]{null, c}));
            if (js.size() == 1 && cs.size() == 1) {
                out.putIfAbsent(js.iterator().next(), cs.iterator().next());
            }
        }
        perClass.forEach((cls, found) -> {
            List<String> js = found.stream().map(f -> f[0]).filter(java.util.Objects::nonNull).distinct().toList();
            List<String> cs = found.stream().map(f -> f[1]).filter(java.util.Objects::nonNull).distinct().toList();
            if (js.size() == 1 && cs.size() == 1) {
                out.putIfAbsent(js.getFirst(), cs.getFirst());
            }
        });
        return out;
    }

    private static final Pattern CRON_SHAPE = Pattern.compile("^[0-9*?/,A-Za-z#-]+(\\s+[0-9*?/,A-Za-z#-]+){4,6}$");

    /**
     * #189: schedules a service's configuration binds to its jobs ({@code @ConfigurationProperties} over
     * application.yml): an entry (a list item or a map entry) with a value naming the job (its class, simple name or
     * bean name, or the entry's own key) and a cron (a key containing "cron", or a value shaped like one). Job → profile
     * ("" for the base files) → cron, and "@from" → the key it came from; a profile's cron only where it differs.
     */
    Map<String, Map<String, String>> configSchedules(Map<String, ClassInfo> jobs) {
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        if (root == null) {
            return out;
        }
        Map<String, String> base = dev.logast.SpringProperties.read(root);
        configSchedules(jobs, base, "", out, null);
        for (String profile : JavaExtractor.profiles(root)) {
            configSchedules(jobs, dev.logast.SpringProperties.forProfile(root, profile), profile, out, base);
        }
        return out;
    }

    private void configSchedules(Map<String, ClassInfo> jobs, Map<String, String> props, String profile,
                                        Map<String, Map<String, String>> out, Map<String, String> base) {
        Map<String, Map<String, String>> groups = new LinkedHashMap<>();   // entry → its keys
        props.forEach((k, v) -> {
            int dot = k.lastIndexOf('.');
            if (dot > 0) {
                groups.computeIfAbsent(k.substring(0, dot), x -> new LinkedHashMap<>()).put(k.substring(dot + 1), v);
            }
        });
        groups.forEach((entry, keys) -> {
            String cronKey = keys.keySet().stream().filter(k -> k.toLowerCase(Locale.ROOT).contains("cron")
                    && CRON_SHAPE.matcher(keys.get(k).strip()).matches()).findFirst()
                    .orElse(keys.keySet().stream().filter(k -> CRON_SHAPE.matcher(keys.get(k).strip()).matches()
                            && keys.get(k).matches(".*[0-9*?].*")).findFirst().orElse(null));
            if (cronKey == null) {
                return;
            }
            // the job: named in the entry itself, else in the entry it is part of (#197: jobs.<key>.triggers[i].cron
            // under jobs.<key>.name), at most three levels up
            ClassInfo job = null;
            String at = entry;
            for (int up = 0; up <= 3 && job == null && at != null; up++) {
                Map<String, String> own = groups.getOrDefault(at, Map.of());
                List<String> names = new ArrayList<>(own.values());
                names.add(at.substring(at.lastIndexOf('.') + 1).replaceAll("\\[\\d+]$", ""));
                for (String n : names) {
                    job = jobNamed(jobs, n);
                    if (job != null) {
                        break;
                    }
                }
                at = parentKey(at);
            }
            if (job != null) {   // #217: a chain under the entry is the code's to say (QuartzTrace), not the keys' shape
                configSchedule(job, Map.of(), entry, keys, cronKey, profile, out, base);
            }
        });
    }

    private void configSchedule(ClassInfo job, Map<String, String> extra, String entry, Map<String, String> keys, String cronKey,
                                String profile, Map<String, Map<String, String>> out, Map<String, String> base) {
        {
            String key = entry + "." + cronKey;
            String cron = keys.get(cronKey).strip();
            if (base == null) {   // #197: every trigger of the job, with what else its entry says (its name, a country)
                Map<String, String> trigger = new TreeMap<>();
                keys.forEach((k, v) -> {
                    if (v != null && v.length() <= 120) {
                        trigger.put(k.equals(cronKey) ? "cron" : k, v.strip());
                    }
                });
                extra.forEach(trigger::putIfAbsent);
                trigger.put("from", key);
                List<Map<String, String>> list = configTriggers.computeIfAbsent(job.fqn(), x -> new ArrayList<>());
                if (list.stream().noneMatch(t -> t.get("from").equals(key))) {
                    list.add(trigger);
                }
            }
            if (base != null && cron.equals(base.get(key))) {
                return;   // as in the base files
            }
            Map<String, String> m = out.computeIfAbsent(job.fqn(), x -> new TreeMap<>());
            m.putIfAbsent(profile, cron);
            m.putIfAbsent("@from", "application config: " + key);
        }
    }

    /** #190: an enum constant that carries a job's metadata: the job it stands for, and a cron among its arguments. */
    record EnumJob(String constant, String job, String cron) {
    }

    private Map<String, EnumJob> enumJobs = Map.of();

    /** #190: reads the enum jobs once; {@link #jobNamed} looks names up in them from then on. */
    Map<String, EnumJob> readEnumJobs(Map<String, ClassInfo> jobs) {
        enumJobs = enumJobs(jobs);
        return enumJobs;
    }   // normalized constant name → its job

    private static String norm(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    /**
     * #190: enum constants naming a job: a constant whose arguments name it ({@code CLEANUP(CleanupJob.class, …)} or the
     * job's name), or the one constant of an enum that a job's class refers to ({@code JobType.CLEANUP} in CleanupJob).
     * Keyed by the constant's name without case and separators (Spring binds {@code CLEANUP}, {@code cleanup} and
     * {@code clean-up} alike); a name two jobs claim is left out.
     */
    Map<String, EnumJob> enumJobs(Map<String, ClassInfo> jobs) {
        Map<String, EnumJob> out = new LinkedHashMap<>();
        java.util.Set<String> clashes = new java.util.HashSet<>();
        java.util.function.Consumer<EnumJob> add = e -> {
            String k = norm(e.constant().substring(e.constant().lastIndexOf('.') + 1));
            EnumJob was = out.putIfAbsent(k, e);
            if (was != null && !was.job().equals(e.job())) {
                clashes.add(k);
            }
        };
        List<ClassInfo> enums = a.index.classes().stream().filter(c -> c.decl().getKind() == J.ClassDeclaration.Kind.Type.Enum).toList();
        for (ClassInfo en : enums) {
            if (en.decl().getBody() == null) {
                continue;
            }
            for (var st : en.decl().getBody().getStatements()) {
                if (!(st instanceof J.EnumValueSet set)) {
                    continue;
                }
                for (J.EnumValue v : set.getEnums()) {
                    String text = v.printTrimmed();
                    ClassInfo job = null;
                    Matcher cl = CLASS_LITERAL.matcher(text);
                    while (job == null && cl.find()) {
                        job = jobNamed(jobs, cl.group(1));
                    }
                    String cron = null;
                    Matcher lit = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(text);
                    while (lit.find()) {
                        String l = lit.group(1);
                        if (job == null) {
                            job = jobNamed(jobs, l);
                        }
                        if (cron == null && CRON_SHAPE.matcher(l.strip()).matches() && l.matches(".*[0-9*?].*")) {
                            cron = l.strip();
                        }
                    }
                    if (job != null) {
                        add.accept(new EnumJob(en.simpleName() + "." + v.getName().getSimpleName(), job.fqn(), cron));
                    }
                }
            }
        }
        for (ClassInfo job : jobs.values()) {   // a job's class that refers to one constant of an enum of the repo
            if (job.decl().hasModifier(J.Modifier.Type.Abstract)) {
                continue;
            }
            String text = job.decl().printTrimmed();
            for (ClassInfo en : enums) {
                Matcher m = Pattern.compile("\\b" + Pattern.quote(en.simpleName()) + "\\.([A-Z][A-Z0-9_]*)\\b").matcher(text);
                java.util.Set<String> refs = new java.util.LinkedHashSet<>();
                while (m.find()) {
                    refs.add(m.group(1));
                }
                if (refs.size() == 1) {
                    String constant = en.simpleName() + "." + refs.iterator().next();
                    if (out.values().stream().noneMatch(e -> e.constant().equals(constant))) {
                        add.accept(new EnumJob(constant, job.fqn(), null));
                    }
                }
            }
        }
        clashes.forEach(out::remove);
        return out;
    }

    // ---- #198: from what sets a job's cron back to where the cron comes from --------------------------------------

    private static final Pattern SET_CRON = Pattern.compile("(?:setCronExpression|cronSchedule|cronScheduleNonvalidatedExpression)"
            + "\\(\\s*((?:[^()]|\\([^()]*\\))+?)\\s*\\)");
    private static final Pattern JOB_CLASS = Pattern.compile("(?:setJobClass|newJob|ofType)\\(\\s*([A-Z]\\w*)\\.class\\s*\\)");
    private static final Pattern JOB_DETAIL = Pattern.compile("(?:setJobDetail|forJob)\\(\\s*([a-z]\\w*)(?:\\(\\)\\.getObject\\(\\))?\\s*\\)");
    private static final Pattern DETAIL_NAME = Pattern.compile("(?:setName|withIdentity)\\(\\s*\"([^\"]+)\"");

    /** #208: a JobDetail a method builds: the method (its bean), the job's name, the enum constants in its data. */
    record Detail(MethodInfo method, String name, List<String> data) {
    }

    private java.util.Set<String> jobHelpers;

    /** #208: methods that build a JobDetail of the class they are given ({@code setJobClass(type)} of a parameter). */
    private java.util.Set<String> jobHelpers() {
        if (jobHelpers == null) {
            jobHelpers = dev.logast.graph.QuartzJobs.helpers(a.index);
        }
        return jobHelpers;
    }

    /** #208: the job classes (simple names) a piece of code schedules: {@code setJobClass(X.class)}, or through a helper. */
    private List<String> namedJobClasses(String body) {
        List<String> out = new ArrayList<>();
        Matcher jc = JOB_CLASS.matcher(body);
        while (jc.find()) {
            out.add(jc.group(1));
        }
        for (String h : jobHelpers()) {
            Matcher hc = Pattern.compile("\\b" + Pattern.quote(h) + "\\(\\s*([A-Z]\\w*)\\.class").matcher(body);
            while (hc.find()) {
                out.add(hc.group(1));
            }
        }
        return out;
    }

    /** #208: the JobDetails built for a job class: each method naming it (directly or through a helper), not the helper. */
    List<Detail> details(ClassInfo job) {
        java.util.Set<String> enums = new java.util.HashSet<>();
        a.index.classes().stream().filter(x -> x.decl().getKind() == J.ClassDeclaration.Kind.Type.Enum).forEach(x -> enums.add(x.simpleName()));
        List<Detail> out = new ArrayList<>();
        for (MethodInfo m : a.index.methods()) {
            String body = m.decl().getBody() == null ? "" : m.decl().getBody().printTrimmed();
            if (!namedJobClasses(body).contains(job.simpleName())) {
                continue;
            }
            String name = null;
            Matcher dn = DETAIL_NAME.matcher(body);
            if (dn.find()) {
                name = dn.group(1);
            } else {
                Matcher hn = Pattern.compile("\\b" + Pattern.quote(job.simpleName()) + "\\.class\\s*,\\s*\"([^\"]+)\"").matcher(body);
                if (hn.find()) {
                    name = hn.group(1);
                }
            }
            List<String> data = new ArrayList<>();
            Matcher er = Pattern.compile("\\b([A-Z]\\w*)\\.([A-Z][A-Z0-9_]*)\\b").matcher(body);
            while (er.find()) {
                if (enums.contains(er.group(1)) && !data.contains(er.group())) {
                    data.add(er.group());
                }
            }
            out.add(new Detail(m, name, data));
        }
        return out;
    }
    private static final Pattern GETTER_CHAIN = Pattern.compile("^([a-z]\\w*)((?:\\.(?:get)?\\w+\\(\\))+)$");
    private static final Pattern CONFIG_PREFIX = Pattern.compile("@ConfigurationProperties\\(\\s*(?:(?:prefix|value)\\s*=\\s*)?\"([^\"]+)\"");

    /**
     * #198: job → its triggers, found from the code that schedules it: a {@code setCronExpression(x)} (or
     * {@code cronSchedule(x)}) whose job is set beside it ({@code setJobDetail(bean)} → that bean's
     * {@code setJobClass(X.class)}, or {@code newJob(X.class)}), with {@code x} followed back: a literal or constant, a
     * {@code @Value} key, or getters on a {@code @ConfigurationProperties} object, through a list filtered by a name
     * ({@code props.getTriggers().stream().filter(t -> t.getName().equals(NAME))}) to the configuration key and its value.
     */
    Map<String, List<Map<String, String>>> tracedSchedules(Map<String, ClassInfo> jobs, Map<String, String> props) {
        Map<String, List<Map<String, String>>> out = new LinkedHashMap<>();
        Map<String, String> prefixes = new LinkedHashMap<>();   // a properties class's simple name → its prefix
        for (ClassInfo c : a.index.classes()) {
            String head = c.decl().getLeadingAnnotations().stream().map(an -> an.printTrimmed()).reduce("", (x, y) -> x + " " + y);
            Matcher pm = CONFIG_PREFIX.matcher(head);
            if (pm.find()) {
                prefixes.put(c.simpleName(), pm.group(1));
            }
        }
        Map<String, String> byNorm = new LinkedHashMap<>();
        props.keySet().forEach(k -> byNorm.putIfAbsent(normKey(k), k));
        for (MethodInfo m : a.index.methods()) {
            String body = m.decl().getBody() == null ? "" : m.decl().getBody().printTrimmed();
            if (!body.contains("setCronExpression") && !body.contains("cronSchedule")) {
                continue;
            }
            String[] detail = new String[1];
            ClassInfo job = triggerJob(body, jobs, m.name(), detail);
            if (job == null) {
                continue;
            }
            String zone = zoneOf(m.owner(), body);   // #199: the trigger's time zone, when the code sets one
            Matcher cm = SET_CRON.matcher(body);
            while (cm.find()) {
                for (Map<String, String> t0 : cronOrigin(m, body, cm.group(1).strip(), prefixes, props, byNorm)) {
                    Map<String, String> t = new TreeMap<>(t0);
                    if (zone != null) {
                        t.put("zone", zone);
                    }
                    if (detail[0] != null) {
                        t.put("@detail", detail[0]);   // #208: which JobDetail it triggers (taken out before it is written)
                    }
                    List<Map<String, String>> list = out.computeIfAbsent(job.fqn(), x -> new ArrayList<>());
                    if (list.stream().noneMatch(o -> java.util.Objects.equals(o.get("from"), t.get("from")) && java.util.Objects.equals(o.get("cron"), t.get("cron"))
                            && java.util.Objects.equals(o.get("@detail"), t.get("@detail")))) {
                        list.add(t);
                    }
                }
            }
        }
        return out;
    }

    private static final Pattern SET_ZONE = Pattern.compile("(?:setTimeZone|inTimeZone)\\(\\s*((?:[^()]|\\([^()]*\\))+?)\\s*\\)");
    private static final Pattern ZONE_LITERAL = Pattern.compile("\"((?:[A-Z][A-Za-z]+/[A-Za-z_+-]+(?:/[A-Za-z_]+)?)|UTC|GMT|Z)\"");

    /**
     * #199: the time zone a trigger method sets ({@code setTimeZone(X)}, {@code inTimeZone(X)}): a literal in it
     * ({@code TimeZone.getTimeZone("Europe/London")}, {@code ZoneId.of(…)}), or a constant defined so in the repo.
     */
    private String zoneOf(ClassInfo owner, String body) {
        Matcher z = SET_ZONE.matcher(body);
        if (!z.find()) {
            return null;
        }
        String arg = z.group(1).strip();
        Matcher lit = ZONE_LITERAL.matcher(arg);
        if (lit.find()) {
            return lit.group(1);
        }
        String name = arg.substring(arg.lastIndexOf('.') + 1);
        if (!name.matches("[A-Za-z_]\\w*")) {
            return null;
        }
        Pattern def = Pattern.compile("\\b" + Pattern.quote(name) + "\\s*=\\s*([^;]+);");
        List<String> texts = new ArrayList<>(List.of(owner.file().text()));
        a.index.classes().forEach(c -> texts.add(c.file().text()));
        for (String text : texts) {
            Matcher d = def.matcher(text);
            if (d.find()) {
                Matcher l = ZONE_LITERAL.matcher(d.group(1));
                if (l.find()) {
                    return l.group(1);
                }
            }
        }
        return null;
    }

    /** The job a trigger is for: a class literal in the method, or the bean its JobDetail parameter names. */
    /** The job a trigger's code schedules; {@code detail[0]} gets the method building its JobDetail (#208). */
    private ClassInfo triggerJob(String body, Map<String, ClassInfo> jobs, String own, String[] detail) {
        for (String n : namedJobClasses(body)) {
            ClassInfo j = jobBySimpleName(jobs, n);
            if (j != null) {
                detail[0] = own;
                return j;
            }
        }
        Matcher jd = JOB_DETAIL.matcher(body);
        while (jd.find()) {
            String bean = jd.group(1);
            for (MethodInfo other : a.index.methods()) {
                if (other.name().equals(bean) && other.decl().getBody() != null) {
                    for (String n : namedJobClasses(other.decl().getBody().printTrimmed())) {
                        ClassInfo j = jobBySimpleName(jobs, n);
                        if (j != null) {
                            detail[0] = bean;
                            return j;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static ClassInfo jobBySimpleName(Map<String, ClassInfo> jobs, String simple) {
        return jobs.values().stream().filter(j -> j.simpleName().equals(simple)).findFirst().orElse(null);
    }

    private static String normKey(String key) {
        return key.toLowerCase(Locale.ROOT).replaceAll("[-_]", "");
    }

    /** Where a cron expression in code comes from: each {cron, from, name?} it can be. */
    private List<Map<String, String>> cronOrigin(MethodInfo m, String body, String expr, Map<String, String> prefixes,
                                                 Map<String, String> props, Map<String, String> byNorm) {
        List<Map<String, String>> out = new ArrayList<>();
        if (expr.startsWith("\"") && expr.endsWith("\"")) {
            out.add(Map.of("cron", expr.substring(1, expr.length() - 1), "from", "code"));
            return out;
        }
        if (expr.matches("[A-Z][A-Z0-9_]*|\\w+\\.[A-Z][A-Z0-9_]*")) {
            String v = constant(m.owner(), expr);
            if (v != null) {
                out.add(Map.of("cron", v, "from", "constant " + expr));
            }
            return out;
        }
        Matcher g = GETTER_CHAIN.matcher(expr.replaceAll("\\s+", ""));
        String var;
        List<String> chain = new ArrayList<>();
        if (g.matches()) {
            var = g.group(1);
            for (String part : g.group(2).split("\\.")) {
                if (!part.isEmpty()) {
                    chain.add(segment(part));
                }
            }
        } else if (expr.matches("[a-z]\\w*")) {
            var = expr;
        } else {
            return out;
        }
        // a @Value field or parameter: its key
        Matcher val = Pattern.compile("@Value\\(\\s*\"\\$\\{([^}:]+)(?::[^}]*)?}\"\\s*\\)[^;,)]*\\b" + Pattern.quote(var) + "\\b")
                .matcher(m.decl().printTrimmed() + "\n" + m.owner().decl().printTrimmed());
        if (chain.isEmpty() && val.find()) {
            String v = props.get(val.group(1).strip());
            if (v != null) {
                out.add(Map.of("cron", v, "from", val.group(1).strip()));
            }
            return out;
        }
        for (String[] base : bases(m, body, var, prefixes, props, byNorm)) {   // {key prefix, name or null}
            String key = byNorm.get(normKey(base[0] + (chain.isEmpty() ? "" : "." + String.join(".", chain))));
            if (key != null && props.get(key) != null) {
                Map<String, String> t = new TreeMap<>();
                t.put("cron", props.get(key).strip());
                t.put("from", key);
                if (base[1] != null) {
                    t.put("name", base[1]);
                }
                out.add(t);
            }
        }
        return out;
    }

    /** The configuration entries a variable stands for: {key, its name when chosen by name}. */
    private List<String[]> bases(MethodInfo m, String body, String var, Map<String, String> prefixes, Map<String, String> props,
                                 Map<String, String> byNorm) {
        List<String[]> out = new ArrayList<>();
        Matcher decl = Pattern.compile("\\b[\\w.<>]+\\s+" + Pattern.quote(var) + "\\s*=\\s*([^;]+);", Pattern.DOTALL).matcher(body);
        if (decl.find()) {   // a local: from a list of the properties, perhaps filtered by a name
            String init = decl.group(1).replaceAll("\\s+", "");
            Matcher list = Pattern.compile("^([a-z]\\w*)((?:\\.(?:get)?\\w+\\(\\))+?)\\.stream\\(\\)").matcher(init);
            if (list.find()) {
                List<String> chain = new ArrayList<>();
                for (String part : list.group(2).split("\\.")) {
                    if (!part.isEmpty()) {
                        chain.add(segment(part));
                    }
                }
                for (String[] b : bases(m, body, list.group(1), prefixes, props, byNorm)) {
                    String listKey = b[0] + "." + String.join(".", chain);
                    Matcher f = Pattern.compile("\\.(?:get)?(\\w+)\\(\\)\\.equals\\(([^()]+)\\)").matcher(init);
                    String field = null;
                    String wanted = null;
                    if (f.find()) {
                        field = segment(f.group(1) + "()");
                        String arg = f.group(2);
                        wanted = arg.startsWith("\"") ? arg.substring(1, arg.length() - 1) : constant(m.owner(), arg);
                    }
                    for (int i = 0; i < 100; i++) {
                        String element = listKey + "[" + i + "]";
                        if (byNorm.keySet().stream().noneMatch(k -> k.startsWith(normKey(element) + "."))) {
                            break;
                        }
                        String nameKey = field == null ? null : byNorm.get(normKey(element + "." + field));
                        String name = nameKey == null ? null : props.get(nameKey);
                        if (wanted == null || wanted.equals(name)) {
                            out.add(new String[]{elementKey(byNorm, element), name});
                        }
                    }
                }
                return out;
            }
            Matcher chainInit = GETTER_CHAIN.matcher(init);
            if (chainInit.matches()) {
                List<String> chain = new ArrayList<>();
                for (String part : chainInit.group(2).split("\\.")) {
                    if (!part.isEmpty()) {
                        chain.add(segment(part));
                    }
                }
                for (String[] b : bases(m, body, chainInit.group(1), prefixes, props, byNorm)) {
                    out.add(new String[]{b[0] + "." + String.join(".", chain), b[1]});
                }
                return out;
            }
        }
        // a field or parameter of a @ConfigurationProperties type
        String declared = m.decl().printTrimmed() + "\n" + m.owner().decl().printTrimmed();
        Matcher typed = Pattern.compile("\\b([A-Z][\\w.]*)\\s+" + Pattern.quote(var) + "\\s*[;,)=]").matcher(declared);
        while (typed.find()) {
            String type = typed.group(1).substring(typed.group(1).lastIndexOf('.') + 1);
            String prefix = prefixes.get(type);
            if (prefix != null) {
                out.add(new String[]{prefix, null});
                return out;
            }
        }
        return out;
    }

    /** The configuration's own spelling of an element key ({@code a.b[0]}), for the evidence. */
    private static String elementKey(Map<String, String> byNorm, String element) {
        String norm = normKey(element);
        int parts = element.split("\\.").length;
        return byNorm.entrySet().stream().filter(e -> e.getKey().startsWith(norm + ".")).findFirst()
                .map(e -> String.join(".", java.util.Arrays.asList(e.getValue().split("\\.")).subList(0, parts))).orElse(element);
    }

    /** {@code getCron()} → {@code cron}, {@code retryPeriodInMs()} → {@code retryPeriodInMs}. */
    private static String segment(String getter) {
        String n = getter.replaceAll("\\(\\)$", "");
        if (n.startsWith("get") && n.length() > 3 && Character.isUpperCase(n.charAt(3))) {
            n = n.substring(3);
        }
        return Character.toLowerCase(n.charAt(0)) + n.substring(1);
    }

    /** #197: job → the triggers its configuration lists (base files). */
    final Map<String, List<Map<String, String>>> configTriggers = new LinkedHashMap<>();

    /** The entry a key is part of: {@code a.b[2]} → {@code a.b}, {@code a.b.c} → {@code a.b}; null at the top. */
    private static String parentKey(String key) {
        if (key.endsWith("]")) {
            int i = key.lastIndexOf('[');
            return i > 0 ? parentKey2(key.substring(0, i)) : null;
        }
        return parentKey2(key);
    }

    private static String parentKey2(String key) {
        int dot = key.lastIndexOf('.');
        return dot > 0 ? key.substring(0, dot) : null;
    }

    /** The job a configuration value names: its class, simple name, bean name, a key like {@code cleanup-job}, or an enum constant. */
    private ClassInfo jobNamed(Map<String, ClassInfo> jobs, String value) {
        if (value == null || value.isBlank() || value.length() > 200) {
            return null;
        }
        String v = value.strip();
        String norm = norm(v);
        EnumJob ej = enumJobs.get(norm);
        if (ej != null && jobs.containsKey(ej.job())) {
            return jobs.get(ej.job());
        }
        for (ClassInfo c : jobs.values()) {
            if (c.decl().hasModifier(J.Modifier.Type.Abstract)) {
                continue;
            }
            String simple = c.simpleName().toLowerCase(Locale.ROOT);
            if (v.equals(c.fqn()) || norm.equals(simple) || (simple.endsWith("job") && simple.length() > 3
                    && norm.equals(simple.substring(0, simple.length() - 3)))) {
                return c;
            }
        }
        return null;
    }

    /** A string constant's value: {@code NAME = "…"} in the class's file (or {@code Other.NAME} in the repo). */
    private String constant(ClassInfo owner, String ref) {
        String name = ref.substring(ref.lastIndexOf('.') + 1);
        Pattern def = Pattern.compile("\\b" + Pattern.quote(name) + "\\s*=\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        Matcher mm = def.matcher(owner.file().text());
        if (mm.find()) {
            return mm.group(1);
        }
        if (ref.contains(".")) {
            String cls = ref.substring(0, ref.lastIndexOf('.'));
            String simple = cls.substring(cls.lastIndexOf('.') + 1);
            for (ClassInfo c : a.index.classes()) {
                if (c.simpleName().equals(simple)) {
                    Matcher m2 = def.matcher(c.file().text());
                    if (m2.find()) {
                        return m2.group(1);
                    }
                }
            }
        }
        return null;
    }
}
