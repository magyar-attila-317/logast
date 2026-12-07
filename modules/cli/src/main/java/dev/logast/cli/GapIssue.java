package dev.logast.cli;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * {@code logast gap … --issue}: a new issue on logast's repository, filled in with the bundle through the "Discovery gap"
 * issue form ({@code .github/ISSUE_TEMPLATE/gap.yml}), opened in the browser for the person to read and submit. Nothing is
 * posted by logast. A bundle too long for a link stays out of it: the person pastes it (it goes to the clipboard) or
 * attaches report.md.
 */
final class GapIssue {
    static final String NEW_ISSUE = "https://github.com/magyar-attila-317/logast/issues/new";
    /** Longer links are refused by GitHub or the browser; well below the ~8k they take. */
    static final int MAX_URL = 7_500;

    private GapIssue() {
    }

    /** The link, and whether the bundle is in it. */
    record Link(String url, boolean withBundle) {
    }

    static Link link(String title, String bundle) {
        String base = NEW_ISSUE + "?template=gap.yml&title=" + enc(title);
        String full = base + "&bundle=" + enc(bundle);
        return full.length() <= MAX_URL ? new Link(full, true) : new Link(base, false);
    }

    /** Opens the link in the browser; false when no opener worked (the link is printed either way). */
    static boolean open(String url) {
        String os = System.getProperty("os.name", "").toLowerCase();
        List<List<String>> openers = os.contains("mac") ? List.of(List.of("open", url))
                : os.contains("win") ? List.of(List.of("rundll32", "url.dll,FileProtocolHandler", url))
                : List.of(List.of("xdg-open", url), List.of("gio", "open", url));
        for (List<String> cmd : openers) {
            try {
                Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                if (p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0) {
                    return true;
                }
            } catch (java.io.IOException e) {
                // not installed: the next one
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
