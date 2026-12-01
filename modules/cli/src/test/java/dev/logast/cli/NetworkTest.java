package dev.logast.cli;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileInputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #361: java.net.http on a company machine: the proxy of the environment and the company's root certificate. */
class NetworkTest {
    @TempDir
    Path tmp;

    @Test
    void theProxyIsReadAsCurlReadsIt() {
        assertThat(Network.EnvProxy.of(Map.of())).isNull();
        assertThat(Network.EnvProxy.of(Map.of("ALL_PROXY", "socks5://127.0.0.1:1080"))).as("not an HTTP proxy").isNull();

        Network.EnvProxy p = Network.EnvProxy.of(Map.of("HTTPS_PROXY", "http://proxy.example.org:3128", "https_proxy", "proxy2.example.org:8080",
                "NO_PROXY", "localhost, .internal.example.org,git.example.org:8443,10.1.2.3"));
        assertThat(address(p.select(URI.create("https://api.github.com/repos/o/r")))).as("lower case first, http:// assumed")
                .isEqualTo("proxy2.example.org:8080");
        assertThat(p.select(URI.create("http://api.github.com/"))).as("no http proxy set").containsExactly(Proxy.NO_PROXY);
        assertThat(p.select(URI.create("https://localhost:8080/"))).containsExactly(Proxy.NO_PROXY);
        assertThat(p.select(URI.create("https://ci.internal.example.org/"))).containsExactly(Proxy.NO_PROXY);
        assertThat(p.select(URI.create("https://internal.example.org/"))).containsExactly(Proxy.NO_PROXY);
        assertThat(p.select(URI.create("https://git.example.org:8443/"))).containsExactly(Proxy.NO_PROXY);
        assertThat(address(p.select(URI.create("https://git.example.org/")))).as("another port").isEqualTo("proxy2.example.org:8080");
        assertThat(p.select(URI.create("https://10.1.2.3/"))).containsExactly(Proxy.NO_PROXY);
        assertThat(address(p.select(URI.create("https://notinternal.example.org/")))).isEqualTo("proxy2.example.org:8080");

        Network.EnvProxy all = Network.EnvProxy.of(Map.of("ALL_PROXY", "http://proxy.example.org", "HTTP_PROXY", "http://cgi.example.org:1",
                "no_proxy", "*"));
        assertThat(all.select(URI.create("https://api.github.com/"))).containsExactly(Proxy.NO_PROXY);
        Network.EnvProxy upper = Network.EnvProxy.of(Map.of("ALL_PROXY", "http://proxy.example.org", "HTTP_PROXY", "http://cgi.example.org:1"));
        assertThat(address(upper.select(URI.create("http://example.com/")))).as("upper-case HTTP_PROXY is not read, as curl")
                .isEqualTo("proxy.example.org:80");
    }

    @Test
    void requestsGoThroughTheProxy() throws Exception {
        HttpServer proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        proxy.createContext("/", x -> {
            seen.add(x.getRequestURI().toString());
            byte[] b = "via proxy".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        proxy.start();
        try {
            HttpClient c = HttpClient.newBuilder().proxy(Network.EnvProxy.of(Map.of("http_proxy", "http://127.0.0.1:" + proxy.getAddress().getPort()))).build();
            HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create("http://kb.example.invalid/repos/o/r")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(r.body()).isEqualTo("via proxy");
            assertThat(seen).containsExactly("http://kb.example.invalid/repos/o/r");
        } finally {
            proxy.stop(0);
        }
    }

    /** A gateway that re-signs TLS with the company's root: the JDK rejects it, the root from SSL_CERT_FILE (or the OS) is trusted. */
    @Test
    void aCompanyRootIsTrustedAfterTheJdksOwn() throws Exception {
        X509Certificate company = selfSigned("company-root");
        X509Certificate other = selfSigned("someone-else");
        Path pem = tmp.resolve("bundle.pem");
        Files.writeString(pem, "# the company bundle\n" + Files.readString(tmp.resolve("company-root.pem")) + "\ntrailing text\n");
        AtomicInteger loads = new AtomicInteger();
        Network.Trust trust = new Network.Trust(Network.defaultTrust(), () -> {
            loads.incrementAndGet();
            return Network.extraTrust(Map.of("SSL_CERT_FILE", tmp.resolve("missing.pem") + File.pathSeparator + pem), "test-os");
        });
        assertThat(loads).as("nothing read before a server is rejected").hasValue(0);

        trust.checkServerTrusted(new X509Certificate[]{company}, "RSA");
        assertThatThrownBy(() -> trust.checkServerTrusted(new X509Certificate[]{other}, "RSA")).isInstanceOf(CertificateException.class);
        assertThat(loads).as("read once").hasValue(1);

        Network.Trust jdkOnly = new Network.Trust(Network.defaultTrust(), () -> null);
        assertThatThrownBy(() -> jdkOnly.checkServerTrusted(new X509Certificate[]{company}, "RSA")).isInstanceOf(CertificateException.class);
        assertThat(Network.pem("no certificate here")).isEmpty();
    }

    /** The whole path: a server signed by a root only the PEM file has, reached over java.net.http with the lazy context. */
    @Test
    void anHttpsServerOfTheCompanyIsReached() throws Exception {
        selfSigned("localhost");
        Path pem = tmp.resolve("localhost.pem");
        char[] pass = "changeit".toCharArray();
        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(tmp.resolve("localhost.p12"))) {
            ks.load(in, pass);
        }
        javax.net.ssl.KeyManagerFactory kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pass);
        javax.net.ssl.SSLContext serverCtx = javax.net.ssl.SSLContext.getInstance("TLS");
        serverCtx.init(kmf.getKeyManagers(), null, null);
        com.sun.net.httpserver.HttpsServer server = com.sun.net.httpserver.HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(serverCtx));
        server.createContext("/", x -> {
            byte[] b = "facts".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        server.start();
        try {
            URI uri = URI.create("https://localhost:" + server.getAddress().getPort() + "/");
            for (boolean withRoot : List.of(false, true)) {
                Map<String, String> env = withRoot ? Map.of("NODE_EXTRA_CA_CERTS", pem.toString()) : Map.of();
                javax.net.ssl.SSLContext lazy = new Network.Lazy(() -> {
                    try {
                        javax.net.ssl.SSLContext c = javax.net.ssl.SSLContext.getInstance("TLS");
                        c.init(null, new javax.net.ssl.TrustManager[]{new Network.Trust(Network.defaultTrust(), () -> Network.extraTrust(env, "test-os"))}, null);
                        return c;
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                });
                HttpClient c = HttpClient.newBuilder().sslContext(lazy).proxy(java.net.ProxySelector.of(null)).build();
                if (withRoot) {
                    assertThat(c.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString()).body()).isEqualTo("facts");
                } else {
                    assertThatThrownBy(() -> c.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString()))
                            .isInstanceOf(javax.net.ssl.SSLHandshakeException.class);
                }
            }
        } finally {
            server.stop(0);
        }
    }

    private X509Certificate selfSigned(String name) throws Exception {
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Path ks = tmp.resolve(name + ".p12");
        run(keytool, "-genkeypair", "-alias", name, "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=" + name, "-validity", "2",
                "-keystore", ks.toString(), "-storepass", "changeit", "-storetype", "PKCS12", "-ext", "bc:c",
                "-ext", "san=dns:" + name + ",ip:127.0.0.1");
        run(keytool, "-exportcert", "-rfc", "-alias", name, "-keystore", ks.toString(), "-storepass", "changeit", "-file",
                tmp.resolve(name + ".pem").toString());
        try (var in = new FileInputStream(tmp.resolve(name + ".pem").toFile())) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    private static void run(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
    }

    private static String address(List<Proxy> l) {
        InetSocketAddress a = (InetSocketAddress) l.getFirst().address();
        return a.getHostString() + ":" + a.getPort();
    }
}
