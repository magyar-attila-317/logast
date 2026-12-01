package dev.logast.cli;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * #361: what java.net.http does not do by itself on a company machine. Every HTTP client logast builds (the GitHub API of
 * a remote knowledge base, repo descriptions, a remote policy, the starter's repository) uses the JVM's default proxy
 * selector and TLS context, so both are set once at startup:
 * <ul>
 *   <li>the proxy: {@code https_proxy}/{@code HTTPS_PROXY} (https) or {@code http_proxy}/{@code HTTP_PROXY} (http), else
 *   {@code ALL_PROXY}, except the hosts of {@code NO_PROXY}, as curl reads them; without any, the OS proxy settings
 *   ({@code java.net.useSystemProxies}); {@code -Dhttps.proxyHost} and the like still win;</li>
 *   <li>trust: the JDK's cacerts first; a server they reject is checked again against the OS store (the macOS keychains,
 *   Windows-ROOT, the Linux system bundle) and the PEM files of {@code SSL_CERT_FILE}, {@code NODE_EXTRA_CA_CERTS},
 *   {@code REQUESTS_CA_BUNDLE}, {@code CURL_CA_BUNDLE} and {@code LOGAST_CA_CERTS}: a company root that git and the browser
 *   trust. Those are read only then, so a machine without a company CA pays nothing.</li>
 * </ul>
 */
final class Network {
    static final List<String> CA_FILES = List.of("LOGAST_CA_CERTS", "SSL_CERT_FILE", "NODE_EXTRA_CA_CERTS", "REQUESTS_CA_BUNDLE", "CURL_CA_BUNDLE");
    private static final Pattern PEM = Pattern.compile("-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\\s]+-----END CERTIFICATE-----");

    private Network() {
    }

    /** At startup: the proxy and the trust described above; never throws (without them, the JDK's defaults stay). */
    static void install() {
        try {
            Map<String, String> env = System.getenv();
            boolean configured = Stream.of("https.proxyHost", "http.proxyHost", "socksProxyHost", "java.net.useSystemProxies")
                    .anyMatch(k -> System.getProperty(k) != null);
            if (!configured) {
                EnvProxy p = EnvProxy.of(env);
                if (p != null) {
                    ProxySelector.setDefault(p);
                } else {
                    System.setProperty("java.net.useSystemProxies", "true");   // read before the default selector exists
                }
            }
            if (System.getProperty("javax.net.ssl.trustStore") == null) {
                // built on the first TLS connection: JSSE's setup costs ~80 ms, which a command without one should not pay
                SSLContext.setDefault(new Lazy(() -> {
                    try {
                        SSLContext ctx = SSLContext.getInstance("TLS");
                        ctx.init(null, new TrustManager[]{new Trust(defaultTrust(), () -> extraTrust(env, System.getProperty("os.name")))}, null);
                        return ctx;
                    } catch (Exception e) {
                        try {
                            return SSLContext.getInstance("Default");
                        } catch (java.security.NoSuchAlgorithmException none) {
                            throw new IllegalStateException(none);
                        }
                    }
                }));
            }
        } catch (Exception | LinkageError e) {
            // the JDK's defaults stay
        }
    }

    /** A TLS context built when first used. */
    static final class Lazy extends SSLContext {
        Lazy(Supplier<SSLContext> make) {
            super(new LazySpi(make), new java.security.Provider("logast-tls", "1", "the JDK's TLS with the OS trust after it (#361)") {
            }, "TLS");
        }
    }

    private static final class LazySpi extends javax.net.ssl.SSLContextSpi {
        private final Supplier<SSLContext> make;
        private volatile SSLContext ctx;

        LazySpi(Supplier<SSLContext> make) {
            this.make = make;
        }

        private SSLContext ctx() {
            SSLContext c = ctx;
            if (c == null) {
                synchronized (this) {
                    if (ctx == null) {
                        ctx = make.get();
                    }
                    c = ctx;
                }
            }
            return c;
        }

        @Override
        protected void engineInit(javax.net.ssl.KeyManager[] km, TrustManager[] tm, java.security.SecureRandom sr) throws java.security.KeyManagementException {
            ctx().init(km, tm, sr);
        }

        @Override
        protected javax.net.ssl.SSLSocketFactory engineGetSocketFactory() {
            return ctx().getSocketFactory();
        }

        @Override
        protected javax.net.ssl.SSLServerSocketFactory engineGetServerSocketFactory() {
            return ctx().getServerSocketFactory();
        }

        @Override
        protected SSLEngine engineCreateSSLEngine() {
            return ctx().createSSLEngine();
        }

        @Override
        protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return ctx().createSSLEngine(host, port);
        }

        @Override
        protected javax.net.ssl.SSLSessionContext engineGetServerSessionContext() {
            return ctx().getServerSessionContext();
        }

        @Override
        protected javax.net.ssl.SSLSessionContext engineGetClientSessionContext() {
            return ctx().getClientSessionContext();
        }

        @Override
        protected javax.net.ssl.SSLParameters engineGetDefaultSSLParameters() {
            return ctx().getDefaultSSLParameters();
        }

        @Override
        protected javax.net.ssl.SSLParameters engineGetSupportedSSLParameters() {
            return ctx().getSupportedSSLParameters();
        }
    }

    /** The proxy of the environment, the way curl reads it; null when none is set. */
    static final class EnvProxy extends ProxySelector {
        private final Map<String, URI> byScheme;
        private final List<String> noProxy;

        private EnvProxy(Map<String, URI> byScheme, List<String> noProxy) {
            this.byScheme = byScheme;
            this.noProxy = noProxy;
        }

        static EnvProxy of(Map<String, String> env) {
            Map<String, URI> by = new LinkedHashMap<>();
            URI all = proxy(env, "all_proxy");
            URI https = proxy(env, "https_proxy");
            URI http = proxy(env, "http_proxy");
            if (https != null || all != null) {
                by.put("https", https != null ? https : all);
            }
            if (http != null || all != null) {
                by.put("http", http != null ? http : all);
            }
            if (by.isEmpty()) {
                return null;
            }
            String no = first(env, "no_proxy");
            List<String> hosts = no == null ? List.of() : Arrays.stream(no.split("[,\\s]+")).map(String::strip).filter(s -> !s.isEmpty())
                    .map(s -> s.toLowerCase(Locale.ROOT)).toList();
            return new EnvProxy(by, hosts);
        }

        /** Lower case first, as curl (and only lower-case http_proxy: an upper-case one may come from a CGI request). */
        private static URI proxy(Map<String, String> env, String name) {
            String v = name.equals("http_proxy") ? blank(env.get(name)) : first(env, name);
            if (v == null) {
                return null;
            }
            URI u = URI.create(v.contains("://") ? v : "http://" + v);
            // java.net.http speaks to HTTP proxies only (a socks:// one is left to the OS settings)
            return u.getScheme().startsWith("http") && u.getHost() != null ? u : null;
        }

        private static String first(Map<String, String> env, String name) {
            String v = blank(env.get(name));
            return v != null ? v : blank(env.get(name.toUpperCase(Locale.ROOT)));
        }

        private static String blank(String s) {
            return s == null || s.isBlank() ? null : s.strip();
        }

        @Override
        public List<Proxy> select(URI uri) {
            URI p = byScheme.get(uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT));
            if (p == null || bypass(uri.getHost(), uri.getPort())) {
                return List.of(Proxy.NO_PROXY);
            }
            int port = p.getPort() > 0 ? p.getPort() : p.getScheme().equals("https") ? 443 : 80;
            return List.of(new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(p.getHost(), port)));
        }

        /** NO_PROXY: {@code *}, a host, a domain ({@code example.org} or {@code .example.org}: it and its subdomains), with an optional port. */
        boolean bypass(String host, int port) {
            if (host == null) {
                return true;
            }
            String h = host.toLowerCase(Locale.ROOT).replaceAll("^\\[|]$", "");
            for (String n : noProxy) {
                if (n.equals("*")) {
                    return true;
                }
                String name = n;
                Matcher m = Pattern.compile("^(.*?):(\\d+)$").matcher(n);
                if (m.matches() && !n.contains("]") && n.indexOf(':') == n.lastIndexOf(':')) {
                    if (Integer.parseInt(m.group(2)) != port) {
                        continue;
                    }
                    name = m.group(1);
                }
                name = name.replaceAll("^\\*?\\.", "");
                if (h.equals(name) || h.endsWith("." + name)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
        }
    }

    /** The JDK's cacerts (or what javax.net.ssl.trustStore names). */
    static X509ExtendedTrustManager defaultTrust() throws Exception {
        TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        f.init((KeyStore) null);
        return x509(f);
    }

    /** The certificates of the OS store and the PEM files the environment names; null when there are none. */
    static X509ExtendedTrustManager extraTrust(Map<String, String> env, String os) {
        try {
            List<X509Certificate> certs = new ArrayList<>();
            for (String k : CA_FILES) {
                String v = env.get(k);
                if (v != null && !v.isBlank()) {
                    for (String f : v.split(java.io.File.pathSeparator)) {
                        certs.addAll(pemFile(Path.of(f.strip())));
                    }
                }
            }
            String o = os == null ? "" : os.toLowerCase(Locale.ROOT);
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            if (o.contains("mac")) {
                certs.addAll(pem(run(List.of("/usr/bin/security", "find-certificate", "-a", "-p"))));   // the login and System keychains
                certs.addAll(pem(run(List.of("/usr/bin/security", "find-certificate", "-a", "-p", "/Library/Keychains/System.keychain"))));
            } else if (o.contains("win")) {
                KeyStore w = KeyStore.getInstance("Windows-ROOT");
                w.load(null, null);
                for (String a : java.util.Collections.list(w.aliases())) {
                    if (w.getCertificate(a) instanceof X509Certificate c) {
                        certs.add(c);
                    }
                }
            } else {
                for (String f : List.of("/etc/ssl/certs/ca-certificates.crt", "/etc/pki/tls/certs/ca-bundle.crt", "/etc/ssl/ca-bundle.pem", "/etc/ssl/cert.pem")) {
                    certs.addAll(pemFile(Path.of(f)));
                }
            }
            int i = 0;
            for (X509Certificate c : certs) {
                ks.setCertificateEntry("extra-" + i++, c);
            }
            if (i == 0) {
                return null;
            }
            TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            f.init(ks);
            return x509(f);
        } catch (Exception e) {
            return null;
        }
    }

    static List<X509Certificate> pemFile(Path f) {
        try {
            return Files.isRegularFile(f) ? pem(Files.readString(f, StandardCharsets.ISO_8859_1)) : List.of();
        } catch (IOException e) {
            return List.of();
        }
    }

    /** Each {@code BEGIN CERTIFICATE} block of a text (what is around them, and a block that does not parse, left out). */
    static List<X509Certificate> pem(String text) {
        List<X509Certificate> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Matcher m = PEM.matcher(text);
            while (m.find()) {
                try {
                    if (cf.generateCertificate(new ByteArrayInputStream(m.group().getBytes(StandardCharsets.US_ASCII))) instanceof X509Certificate c) {
                        out.add(c);
                    }
                } catch (CertificateException e) {
                    // not a certificate
                }
            }
        } catch (CertificateException e) {
            // no X.509 support: nothing
        }
        return out;
    }

    private static String run(List<String> cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null"))).start();
            byte[] out = p.getInputStream().readAllBytes();
            return p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0 ? new String(out, StandardCharsets.US_ASCII) : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static X509ExtendedTrustManager x509(TrustManagerFactory f) {
        for (TrustManager t : f.getTrustManagers()) {
            if (t instanceof X509ExtendedTrustManager x) {
                return x;
            }
        }
        throw new IllegalStateException("no X.509 trust manager");
    }

    /** The JDK's trust first; what it rejects, the extra trust (read on the first rejection) may accept. */
    static final class Trust extends X509ExtendedTrustManager {
        private final X509ExtendedTrustManager first;
        private final Supplier<X509ExtendedTrustManager> load;
        private X509ExtendedTrustManager extra;
        private boolean loaded;

        Trust(X509ExtendedTrustManager first, Supplier<X509ExtendedTrustManager> extra) {
            this.first = first;
            this.load = extra;
        }

        private synchronized X509ExtendedTrustManager extra() {
            if (!loaded) {
                extra = load.get();
                loaded = true;
            }
            return extra;
        }

        private interface Check {
            void on(X509ExtendedTrustManager t) throws CertificateException;
        }

        private void server(Check c) throws CertificateException {
            try {
                c.on(first);
            } catch (CertificateException e) {
                X509ExtendedTrustManager x = extra();
                if (x == null) {
                    throw e;
                }
                try {
                    c.on(x);
                } catch (CertificateException again) {
                    e.addSuppressed(again);
                    throw e;
                }
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            server(t -> t.checkServerTrusted(chain, authType));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            server(t -> t.checkServerTrusted(chain, authType, socket));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            server(t -> t.checkServerTrusted(chain, authType, engine));
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            first.checkClientTrusted(chain, authType);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            first.checkClientTrusted(chain, authType, socket);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            first.checkClientTrusted(chain, authType, engine);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return first.getAcceptedIssuers();   // not the extra ones: listing them would read the OS store on every handshake
        }
    }
}
