package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.orders.Edit;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
final class LogbackRules extends SetupSupport {
    LogbackRules(RuleContext ctx) {
        super(ctx);
    }

    private static final Set<String> STANDARD_APPENDERS = Set.of("ch.qos.logback.core.ConsoleAppender");
    private static final Set<String> STANDARD_ENCODERS = Set.of("", "ch.qos.logback.classic.encoder.PatternLayoutEncoder");

    // ---- logback ----------------------------------------------------------------------------

    void logback(Path resources) {
        for (String name : List.of("logback-spring.xml", "logback.xml")) {
            Path xml = resources.resolve(name);
            if (!Files.exists(xml) || !ctx.enabled(RuleCatalog.SETUP_LOGBACK_XML)) {
                continue;
            }
            String rel = rel(xml);
            OrderBuilder b = ctx.order(RuleCatalog.SETUP_LOGBACK_XML, rel).at(rel, 1)
                    .title("Replace " + name + " with Spring Boot structured (ECS JSON) logging");
            LogbackSummary s = analyse(xml);
            if (!s.custom.isEmpty()) {
                b.suggestion("Not removed automatically, it has custom parts: " + String.join("; ", s.custom)
                        + ". Move these to logging.structured.* / logging.level.* properties or a JsonWriterStructuredLogFormatter, then delete the file.");
                continue;
            }
            b.edit(Edit.delete(rel));
            if (!s.levels.isEmpty()) {
                b.edits(levelMigration(resources, s.levels));
                b.suggestion("Logger levels moved to application configuration: " + s.levels);
            }
        }
    }

    private record LogbackSummary(List<String> custom, Map<String, String> levels) {
    }

    private LogbackSummary analyse(Path xml) {
        List<String> custom = new ArrayList<>();
        Map<String, String> levels = new LinkedHashMap<>();
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Document doc = f.newDocumentBuilder().parse(xml.toFile());
            for (Element el : children(doc.getDocumentElement())) {
                switch (el.getTagName()) {
                    case "include" -> {
                        if (!el.getAttribute("resource").startsWith("org/springframework/boot/logging/logback/")) {
                            custom.add("include " + el.getAttribute("resource") + el.getAttribute("file"));
                        }
                    }
                    case "appender" -> {
                        String cls = el.getAttribute("class");
                        if (!STANDARD_APPENDERS.contains(cls)) {
                            custom.add("appender " + el.getAttribute("name") + " (" + cls + ")");
                        }
                        for (Element child : children(el)) {
                            if ((child.getTagName().equals("encoder") || child.getTagName().equals("layout"))
                                    && !STANDARD_ENCODERS.contains(child.getAttribute("class"))) {
                                custom.add(child.getTagName() + " " + child.getAttribute("class"));
                            }
                        }
                    }
                    case "root" -> {
                        if (!el.getAttribute("level").isEmpty()) {
                            levels.put("root", el.getAttribute("level"));
                        }
                    }
                    case "logger" -> {
                        if (!children(el).isEmpty() || "false".equals(el.getAttribute("additivity"))) {
                            custom.add("logger " + el.getAttribute("name") + " with own appenders");
                        } else if (!el.getAttribute("level").isEmpty()) {
                            levels.put(el.getAttribute("name"), el.getAttribute("level"));
                        }
                    }
                    case "property", "springProperty", "contextName" -> {
                    }
                    default -> custom.add("<" + el.getTagName() + ">");
                }
            }
        } catch (Exception e) {
            custom.add("unparseable XML: " + e.getMessage());
        }
        return new LogbackSummary(custom, levels);
    }

    private static List<Element> children(Element parent) {
        List<Element> out = new ArrayList<>();
        NodeList nl = parent.getChildNodes();
        for (int i = 0; i < nl.getLength(); i++) {
            if (nl.item(i).getNodeType() == Node.ELEMENT_NODE) {
                out.add((Element) nl.item(i));
            }
        }
        return out;
    }

    private List<Edit> levelMigration(Path resources, Map<String, String> levels) {
        Path yml = Files.exists(resources.resolve("application.yaml")) ? resources.resolve("application.yaml")
                : resources.resolve("application.yml");
        Path props = resources.resolve("application.properties");
        if (!Files.exists(yml) && Files.exists(props)) {
            String text = read(props);
            StringBuilder add = new StringBuilder(text.endsWith("\n") || text.isEmpty() ? "" : "\n");
            levels.forEach((k, v) -> {
                if (!text.contains("logging.level." + k + "=")) {
                    add.append("logging.level.").append(k).append('=').append(v).append('\n');
                }
            });
            return List.of(Edit.insert(rel(props), text.length(), add.toString()));
        }
        StringBuilder snippet = new StringBuilder("logging:\n  level:\n");
        levels.forEach((k, v) -> snippet.append("    ").append(k).append(": ").append(v).append('\n'));
        return List.of(Edit.yamlMerge(rel(yml), snippet.toString(), false));
    }
}
