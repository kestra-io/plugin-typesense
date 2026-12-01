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
import okhttp3.Response;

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
        description = "Optional proxy used to reach Typesense; an explicit proxy always takes precedence over JVM proxy settings. "
            + "Basic authentication (`username`/`password`) is supported for `HTTP` proxies only; credentials are not supported for `SOCKS` proxies. "
            + "No proxy is used when `proxy` is omitted or `address` is blank; when `address` is set, `type` must be `HTTP` or `SOCKS` (it defaults to `DIRECT`, which is rejected). "
            + "A 407 from the proxy fails the task with an explicit error."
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

        String address = context.render(proxy.getAddress()).as(String.class).orElse(null);
        if (address == null || address.isBlank()) {
            return null;
        }

        Proxy.Type type = context.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.HTTP);
        if (type == Proxy.Type.DIRECT) {
            throw new IllegalArgumentException("`proxy.type` must be HTTP or SOCKS when `proxy.address` is set");
        }

        Integer proxyPort = context.render(proxy.getPort()).as(Integer.class).orElse(null);
        if (proxyPort == null) {
            throw new IllegalArgumentException("`proxy.port` is required when `proxy.address` is set");
        }

        String username = context.render(proxy.getUsername()).as(String.class).orElse(null);
        String password = context.render(proxy.getPassword()).as(String.class).orElse("");

        OkHttpClient.Builder builder = new OkHttpClient.Builder()
            .connectTimeout(TIMEOUT)
            .readTimeout(TIMEOUT)
            .proxy(new Proxy(type, new InetSocketAddress(address, proxyPort)))
            // Plain IOException (not java.net.*) so ApiCall rethrows it instead of retrying; credentials are never included.
            .addInterceptor(chain ->
            {
                Response response = chain.proceed(chain.request());
                if (response.code() == 407) {
                    response.close();
                    throw new IOException(
                        "Proxy authentication failed (HTTP 407) for proxy " + address + ":" + proxyPort
                            + "; check `proxy.username` and `proxy.password`"
                    );
                }
                return response;
            });

        if (username != null && !username.isBlank()) {
            if (type == Proxy.Type.HTTP) {
                builder.proxyAuthenticator((route, response) ->
                // Already tried with credentials: give up to avoid an authentication loop.
                response.request().header("Proxy-Authorization") != null
                    ? null
                    : response.request().newBuilder()
                        .header("Proxy-Authorization", Credentials.basic(username, password))
                        .build()
                );
            } else {
                context.logger().warn("Proxy credentials are not supported for {} proxies and will be ignored", type);
            }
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
