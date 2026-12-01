package io.kestra.plugin.typesense;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.time.Duration;
import java.util.List;

import org.typesense.api.Client;
import org.typesense.api.Configuration;
import org.typesense.resources.Node;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import okhttp3.Credentials;
import okhttp3.OkHttpClient;

@SuperBuilder
@AllArgsConstructor
@NoArgsConstructor
@Getter
public abstract class AbstractTypesenseTask extends Task {

    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    @Schema(
        title = "Typesense host",
        description = "Hostname or IP address of the Typesense cluster node or load balancer"
    )
    @NotNull
    @PluginProperty(group = "main")
    protected Property<String> host;

    @Schema(
        title = "Typesense port",
        description = "TCP port for the Typesense HTTP API; 8108 is the Typesense default"
    )
    @NotNull
    @PluginProperty(group = "main")
    protected Property<String> port;

    @Schema(
        title = "Typesense API key",
        description = "Admin or search key used for this request; must allow access to the target collection"
    )
    @NotNull
    @PluginProperty(group = "main", secret = true)
    protected Property<String> apiKey;

    @Schema(
        title = "Collection name",
        description = "Name of the Typesense collection; value is rendered before each call"
    )
    @NotNull
    @PluginProperty(group = "main")
    protected Property<String> collection;

    @Schema(
        title = "Use HTTPS",
        description = "Default false (HTTP). Set to true to call Typesense over HTTPS/TLS"
    )
    @PluginProperty(group = "advanced")
    protected Property<Boolean> https;

    @Schema(
        title = "Proxy configuration",
        description = """
            Optional proxy used to reach Typesense; an explicit proxy always takes precedence over JVM proxy settings. \
            Basic authentication (`username`/`password`) is supported for `HTTP` proxies only; credentials are not supported for `SOCKS` proxies. \
            No proxy is used when `proxy` is omitted or `address` is blank; when `address` is set, `type` must be `HTTP` or `SOCKS` (it defaults to `DIRECT`, which is rejected). \
            A 407 from the proxy fails the task with an explicit error."""
    )
    @PluginProperty(group = "advanced")
    protected ProxyConfiguration proxy;

    protected Client getClient(RunContext context) throws IllegalVariableEvaluationException {
        Configuration configuration = new Configuration(
            List.of(
                new Node(
                    context.render(https).as(Boolean.class).orElse(false) ? "https" : "http",
                    context.render(host).as(String.class).orElseThrow(),
                    context.render(port).as(String.class).orElseThrow()
                )
            ),
            TIMEOUT, context.render(apiKey).as(String.class).orElseThrow()
        );

        OkHttpClient okHttpClient = buildProxyClient(context);
        return okHttpClient == null ? new Client(configuration) : new Client(configuration, okHttpClient);
    }

    // With a custom OkHttp client the SDK ignores Configuration timeouts, so they are set here.
    private OkHttpClient buildProxyClient(RunContext context) throws IllegalVariableEvaluationException {
        if (proxy == null) {
            return null;
        }

        var rAddress = context.render(proxy.getAddress()).as(String.class).orElse(null);
        if (rAddress == null || rAddress.isBlank()) {
            return null;
        }

        var rType = context.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.HTTP);
        if (rType == Proxy.Type.DIRECT) {
            throw new IllegalArgumentException("`proxy.type` must be HTTP or SOCKS when `proxy.address` is set");
        }

        var rProxyPort = context.render(proxy.getPort()).as(Integer.class).orElse(null);
        if (rProxyPort == null) {
            throw new IllegalArgumentException("`proxy.port` is required when `proxy.address` is set");
        }

        var rUsername = context.render(proxy.getUsername()).as(String.class).orElse(null);
        var rPassword = context.render(proxy.getPassword()).as(String.class).orElse("");
        var hasCredentials = rUsername != null && !rUsername.isBlank();

        var builder = new OkHttpClient.Builder()
            .connectTimeout(TIMEOUT)
            .readTimeout(TIMEOUT)
            .proxy(new Proxy(rType, new InetSocketAddress(rAddress, rProxyPort)));

        if (rType == Proxy.Type.HTTP) {
            // Always installed so a 407 (plain request or HTTPS CONNECT tunnel) fails with a readable error. A plain
            // IOException (not java.net.*) is rethrown immediately by the SDK instead of being retried.
            builder.proxyAuthenticator((route, response) ->
            {
                // OkHttp's preemptive challenge before any 407: nothing to answer without credentials.
                if (!hasCredentials && "OkHttp-Preemptive".equals(response.header("Proxy-Authenticate"))) {
                    return null;
                }
                // No credentials, or already tried with them: fail instead of looping. Credentials are never included.
                if (!hasCredentials || response.request().header("Proxy-Authorization") != null) {
                    throw new IOException(
                        "Proxy authentication failed (HTTP 407) for proxy " + rAddress + ":" + rProxyPort
                            + "; check `proxy.username` and `proxy.password`"
                    );
                }
                return response.request().newBuilder()
                    .header("Proxy-Authorization", Credentials.basic(rUsername, rPassword))
                    .build();
            });
        } else if (hasCredentials) {
            context.logger().warn("Proxy credentials are not supported for {} proxies and will be ignored", rType);
        }

        return builder.build();
    }

    protected String renderCollection(RunContext context)
        throws IllegalVariableEvaluationException {
        return context.render(collection).as(String.class).orElseThrow();
    }

    protected String renderString(Property<String> property, RunContext context)
        throws IllegalVariableEvaluationException {
        return context.render(property).as(String.class).orElseThrow();
    }

}
