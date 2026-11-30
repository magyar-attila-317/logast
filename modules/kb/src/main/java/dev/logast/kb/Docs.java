package dev.logast.kb;

import java.util.List;

/**
 * #330: logast's own documentation, by name, for the {@code logast_docs} MCP tool: a docs page shipped with the release
 * (so it matches the installed version), a rule's text, a setting of logast.yaml, or (#352) how to write a mapping.
 */
public interface Docs {
    /** Every name {@link #get} answers, grouped by what they are (pages, rules, settings, guides). */
    List<String> names();

    /** The text for a name; null when there is none. */
    String get(String name);

    /** A short line for the tool's description: the page names and what else it answers. */
    String summary();
}
