package io.kestra.plugin.typesense;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy.Type;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.typesense.typesense.TypesenseContainer;

import jakarta.inject.Inject;
import jakarta.inject.Named;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class ProxyTest extends TypesenseContainer {

    private static final String PROXY_USER = "proxy-user";
    private static final String PROXY_PASSWORD = "proxy-secret";

    @Inject
    private RunContextFactory runContextFactory;

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    private QueueInterface<LogEntry> logQueue;

    private HttpServer proxyServer;
    private final List<String> seenAuthHeaders = new CopyOnWriteArrayList<>();
    private volatile String expectedAuth;

    @BeforeEach
    void startProxy() throws IOException {
        seenAuthHeaders.clear();
        proxyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxyServer.createContext("/", this::handle);
        proxyServer.start();
    }

    @AfterEach
    void stopProxy() {
        proxyServer.stop(0);
    }

    // Minimal forward proxy: plain HTTP requests arrive with an absolute URI.
    private void handle(HttpExchange exchange) throws IOException {
        var auth = exchange.getRequestHeaders().getFirst("Proxy-Authorization");
        seenAuthHeaders.add(auth == null ? "" : auth);

        if (expectedAuth != null && !expectedAuth.equals(auth)) {
            exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"test\"");
            var body = "<html><body>407 Proxy Authentication Required</body></html>".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html");
            exchange.sendResponseHeaders(407, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
            exchange.close();
            return;
        }

        try {
            URI target = exchange.getRequestURI();
            if (!target.isAbsolute()) {
                target = URI.create("http://" + exchange.getRequestHeaders().getFirst("Host") + target);
            }
            var request = HttpRequest.newBuilder(target).method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.noBody());
            var apiKey = exchange.getRequestHeaders().getFirst("X-TYPESENSE-API-KEY");
            if (apiKey != null) {
                request.header("X-TYPESENSE-API-KEY", apiKey);
            }
            var response = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());

            response.headers().firstValue("Content-Type").ifPresent(v -> exchange.getResponseHeaders().add("Content-Type", v));
            var body = response.body();
            exchange.sendResponseHeaders(response.statusCode(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exchange.sendResponseHeaders(502, -1);
        } finally {
            exchange.close();
        }
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private DocumentGet task(ProxyConfiguration proxy, boolean https) {
        return DocumentGet.builder()
            .id("typesense-proxy")
            .type(DocumentGet.class.getName())
            .documentId(Property.ofValue("0"))
            .apiKey(Property.ofValue(KEY))
            .port(Property.ofValue(PORT))
            .host(Property.ofValue(HOST))
            .https(Property.ofValue(https))
            .collection(Property.ofValue(COLLECTION))
            .proxy(proxy)
            .build();
    }

    private ProxyConfiguration proxyConfig(Type type, String username, String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(type))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(proxyServer.getAddress().getPort()))
            .username(username == null ? null : Property.ofValue(username))
            .password(password == null ? null : Property.ofValue(password))
            .build();
    }

    private DocumentGet task(String username, String password) {
        return task(proxyConfig(Type.HTTP, username, password), false);
    }

    @Test
    void should_authenticate_against_proxy_when_credentials_are_right() throws Exception {
        insertDocument(buildDocument("France", "Paris", 123456));
        expectedAuth = basic(PROXY_USER, PROXY_PASSWORD);

        var output = task(PROXY_USER, PROXY_PASSWORD).run(runContextFactory.of(Map.of()));

        assertThat(output.getDocument().get("capital"), is("Paris"));
        assertThat(seenAuthHeaders, contains("", expectedAuth));
    }

    @Test
    void should_fail_with_readable_error_when_credentials_are_wrong() throws Exception {
        insertDocument(buildDocument("France", "Paris", 123456));
        expectedAuth = basic(PROXY_USER, PROXY_PASSWORD);

        var error = assertThrows(
            IOException.class,
            () -> task(PROXY_USER, "wrong-password").run(runContextFactory.of(Map.of()))
        );

        assertThat(error.getMessage(), containsString("HTTP 407"));
        assertThat(error.getMessage(), containsString("proxy.username"));
        assertThat(error.getMessage(), not(containsString("wrong-password")));
        assertThat(seenAuthHeaders, hasSize(2));
    }

    @Test
    void should_fail_with_readable_error_when_credentials_are_needed_but_not_configured() throws Exception {
        insertDocument(buildDocument("France", "Paris", 123456));
        expectedAuth = basic(PROXY_USER, PROXY_PASSWORD);

        var error = assertThrows(IOException.class, () -> task(null, null).run(runContextFactory.of(Map.of())));

        assertThat(error.getMessage(), containsString("HTTP 407"));
        assertThat(seenAuthHeaders, hasSize(1));
    }

    // JDK HttpServer cannot parse a CONNECT request line (authority-form target), so the tunnel test uses a raw socket
    // answering 407 to every CONNECT.
    @Test
    void should_fail_with_readable_error_when_https_tunnel_is_refused_with_407() throws Exception {
        var connectAuthHeaders = new CopyOnWriteArrayList<String>();
        try (var server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            var acceptor = new Thread(() ->
            {
                while (!server.isClosed()) {
                    try (var socket = server.accept()) {
                        var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                        var line = reader.readLine();
                        var auth = "";
                        while (line != null && !line.isEmpty()) {
                            if (line.regionMatches(true, 0, "Proxy-Authorization:", 0, 20)) {
                                auth = line.substring(20).trim();
                            }
                            line = reader.readLine();
                        }
                        connectAuthHeaders.add(auth);
                        socket.getOutputStream().write(
                            ("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"test\"\r\n"
                                + "Content-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII)
                        );
                    } catch (IOException e) {
                        // server closed or client gone
                    }
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            var proxy = ProxyConfiguration.builder()
                .type(Property.ofValue(Type.HTTP))
                .address(Property.ofValue("127.0.0.1"))
                .port(Property.ofValue(server.getLocalPort()))
                .username(Property.ofValue(PROXY_USER))
                .password(Property.ofValue("wrong-password"))
                .build();

            var error = assertThrows(IOException.class, () -> task(proxy, true).run(runContextFactory.of(Map.of())));

            assertThat(error.getMessage(), containsString("HTTP 407"));
            assertThat(error.getMessage(), containsString("proxy.username"));
            assertThat(error.getMessage(), not(containsString("wrong-password")));
            assertThat(connectAuthHeaders.isEmpty(), is(false));
        }
    }

    @Test
    void should_pass_through_open_proxy_without_credentials() throws Exception {
        insertDocument(buildDocument("France", "Paris", 123456));
        expectedAuth = null;

        var output = task(null, null).run(runContextFactory.of(Map.of()));

        assertThat(output.getDocument().get("capital"), is("Paris"));
        assertThat(seenAuthHeaders, hasSize(1));
    }

    @Test
    void should_go_direct_when_address_is_blank() throws Exception {
        insertDocument(buildDocument("France", "Paris", 123456));
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Type.HTTP))
            .address(Property.ofValue(" "))
            .port(Property.ofValue(proxyServer.getAddress().getPort()))
            .build();

        var output = task(proxy, false).run(runContextFactory.of(Map.of()));

        assertThat(output.getDocument().get("capital"), is("Paris"));
        assertThat(seenAuthHeaders, is(empty()));
    }

    @Test
    void should_warn_without_leaking_password_when_socks_has_credentials() {
        var flux = TestsUtils.receive(logQueue);

        // The test proxy does not speak SOCKS, so the call fails; only the logs matter here.
        var task = task(proxyConfig(Type.SOCKS, PROXY_USER, PROXY_PASSWORD), false);
        assertThrows(Exception.class, () -> task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of())));

        var logs = flux.take(Duration.ofSeconds(3)).collectList().blockOptional().orElse(List.of());
        assertThat(logs.stream().anyMatch(l -> l.getMessage().contains("not supported for SOCKS")), is(true));
        assertThat(logs.stream().noneMatch(l -> l.getMessage().contains(PROXY_PASSWORD)), is(true));
    }

    @Test
    void should_fail_when_port_is_missing() {
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .build();

        var e = assertThrows(IllegalArgumentException.class, () -> task(proxy, false).run(runContextFactory.of(Map.of())));
        assertThat(e.getMessage(), containsString("proxy.port"));
    }

    @Test
    void should_fail_when_type_is_left_to_default_direct() {
        var proxy = ProxyConfiguration.builder()
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(3128))
            .build();

        var e = assertThrows(IllegalArgumentException.class, () -> task(proxy, false).run(runContextFactory.of(Map.of())));
        assertThat(e.getMessage(), containsString("proxy.type"));
    }
}
