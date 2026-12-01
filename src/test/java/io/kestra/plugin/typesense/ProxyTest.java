package io.kestra.plugin.typesense;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.typesense.typesense.TypesenseContainer;

import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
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

    private HttpServer proxyServer;
    private final List<String> seenAuthHeaders = new CopyOnWriteArrayList<>();
    private volatile String expectedAuth;

    @BeforeEach
    void startProxy() throws IOException {
        seenAuthHeaders.clear();
        proxyServer = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        proxyServer.createContext("/", this::handle);
        proxyServer.start();
    }

    @AfterEach
    void stopProxy() {
        proxyServer.stop(0);
    }

    // Minimal forward proxy: plain HTTP requests arrive with an absolute URI.
    private void handle(HttpExchange exchange) throws IOException {
        String auth = exchange.getRequestHeaders().getFirst("Proxy-Authorization");
        seenAuthHeaders.add(auth == null ? "" : auth);

        if (expectedAuth != null && !expectedAuth.equals(auth)) {
            exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"test\"");
            byte[] body = "<html><body>407 Proxy Authentication Required</body></html>".getBytes(StandardCharsets.UTF_8);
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
            HttpRequest.Builder request = HttpRequest.newBuilder(target).method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.noBody());
            String apiKey = exchange.getRequestHeaders().getFirst("X-TYPESENSE-API-KEY");
            if (apiKey != null) {
                request.header("X-TYPESENSE-API-KEY", apiKey);
            }
            HttpResponse<byte[]> response = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());

            response.headers().firstValue("Content-Type").ifPresent(v -> exchange.getResponseHeaders().add("Content-Type", v));
            byte[] body = response.body();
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

    private DocumentGet task(String username, String password) {
        return DocumentGet.builder()
            .documentId(Property.ofValue("0"))
            .apiKey(Property.ofValue(KEY))
            .port(Property.ofValue(PORT))
            .host(Property.ofValue(HOST))
            .collection(Property.ofValue(COLLECTION))
            .proxy(
                ProxyConfiguration.builder().type(Property.ofValue(java.net.Proxy.Type.HTTP))
                    .address(Property.ofValue("127.0.0.1"))
                    .port(Property.ofValue(proxyServer.getAddress().getPort()))
                    .username(username == null ? null : Property.ofValue(username))
                    .password(password == null ? null : Property.ofValue(password))
                    .build()
            )
            .build();
    }

    @Test
    void should_authenticate_against_proxy_when_credentials_are_right() throws Exception {
        insertDocument(buildDocument("France", "Paris", 123456));
        expectedAuth = basic(PROXY_USER, PROXY_PASSWORD);

        DocumentGet.Output output = task(PROXY_USER, PROXY_PASSWORD).run(runContextFactory.of(Map.of()));

        assertThat(output.getDocument().get("capital"), is("Paris"));
        assertThat(seenAuthHeaders, contains("", expectedAuth));
    }

    @Test
    void should_fail_with_readable_error_when_credentials_are_wrong() throws Exception {
        insertDocument(buildDocument("France", "Paris", 123456));
        expectedAuth = basic(PROXY_USER, PROXY_PASSWORD);

        IOException error = assertThrows(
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

        IOException error = assertThrows(
            IOException.class,
            () -> task(null, null).run(runContextFactory.of(Map.of()))
        );

        assertThat(error.getMessage(), containsString("HTTP 407"));
        assertThat(seenAuthHeaders, hasSize(1));
    }

    @Test
    void should_fail_when_type_is_left_to_default_direct() {
        DocumentGet task = DocumentGet.builder()
            .documentId(Property.ofValue("0"))
            .apiKey(Property.ofValue(KEY))
            .port(Property.ofValue(PORT))
            .host(Property.ofValue(HOST))
            .collection(Property.ofValue(COLLECTION))
            .proxy(
                ProxyConfiguration.builder()
                    .address(Property.ofValue("127.0.0.1"))
                    .port(Property.ofValue(3128))
                    .build()
            )
            .build();

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> task.run(runContextFactory.of(Map.of())));
        assertThat(e.getMessage(), containsString("proxy.type"));
    }

    @Test
    void should_pass_through_open_proxy_without_credentials() throws Exception {
        insertDocument(buildDocument("France", "Paris", 123456));
        expectedAuth = null;

        DocumentGet.Output output = task(null, null).run(runContextFactory.of(Map.of()));

        assertThat(output.getDocument().get("capital"), is("Paris"));
        assertThat(seenAuthHeaders, hasSize(1));
    }

    @Test
    void should_fail_when_port_is_missing() {
        DocumentGet task = DocumentGet.builder()
            .documentId(Property.ofValue("0"))
            .apiKey(Property.ofValue(KEY))
            .port(Property.ofValue(PORT))
            .host(Property.ofValue(HOST))
            .collection(Property.ofValue(COLLECTION))
            .proxy(
                ProxyConfiguration.builder().type(Property.ofValue(java.net.Proxy.Type.HTTP))
                    .address(Property.ofValue("127.0.0.1")).build()
            )
            .build();

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> task.run(runContextFactory.of(Map.of())));
        assertThat(e.getMessage().contains("proxy.port"), is(true));
    }
}
