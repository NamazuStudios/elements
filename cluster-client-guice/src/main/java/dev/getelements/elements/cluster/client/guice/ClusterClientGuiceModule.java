package dev.getelements.elements.cluster.client.guice;

import com.google.inject.PrivateModule;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import dev.getelements.elements.cluster.client.JakartaWebsocketRemoteInvoker;
import dev.getelements.elements.cluster.client.JndiSrvInstanceDiscoveryService;
import dev.getelements.elements.cluster.client.StandardRemoteElementRegistry;
import dev.getelements.elements.cluster.client.StandardRemoteInvokerRegistry;
import dev.getelements.elements.cluster.client.StaticInstanceDiscoveryService;
import dev.getelements.elements.cluster.common.Constants;
import dev.getelements.elements.cluster.common.kryo.KryoInstance;
import dev.getelements.elements.cluster.common.kryo.KryoPayloadReader;
import dev.getelements.elements.cluster.common.kryo.KryoPayloadWriter;
import dev.getelements.elements.sdk.cluster.remote.RemoteElementRegistry;
import dev.getelements.elements.sdk.cluster.remote.RemoteInvokerRegistry;
import dev.getelements.elements.sdk.cluster.remote.service.local.InstanceDiscoveryService;
import dev.getelements.elements.sdk.model.Headers;
import dev.getelements.elements.sdk.util.io.PayloadReader;
import dev.getelements.elements.sdk.util.io.PayloadWriter;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static com.google.inject.name.Names.named;
import static java.lang.String.format;

/**
 * Installs the cluster fabric's client bindings: discovery (JNDI SRV or static host list, per
 * configuration), the {@link RemoteInvokerRegistry} with its dial-on-demand peer connections, and
 * the Kryo codec pair. The server-side bindings live in {@code ClusterServerGuiceModule}; a node
 * installs this module in every mode, and the server module only in worker mode.
 *
 * <h2>Configuration keys (prefix {@code dev.getelements.elements.cluster.})</h2>
 * <table>
 *     <caption>Cluster client configuration keys</caption>
 *     <tr><th>Key</th><th>Values</th><th>Default</th></tr>
 *     <tr><td>{@code discovery.type}</td><td>{@code jndi | static}</td><td>{@code jndi}</td></tr>
 *     <tr><td>{@code discovery.static.hosts}</td><td>comma-separated ws[s]:// addresses</td><td>empty</td></tr>
 *     <tr><td>{@code srv.query}</td><td>DNS SRV query template</td><td>{@code _elements._tcp.internal}</td></tr>
 *     <tr><td>{@code srv.servers}</td><td>comma-separated DNS servers to consult</td><td>empty (system resolver)</td></tr>
 *     <tr><td>{@code auth.session.secret}</td><td>minted session sent as {@code Elements-SessionSecret} on every peer dial</td><td>empty</td></tr>
 *     <tr><td>{@code auth.machine.token}</td><td>OIDC machine token sent as {@code Authorization: Bearer} on every peer dial</td><td>empty</td></tr>
 * </table>
 */
public class ClusterClientGuiceModule extends PrivateModule {

    /** Selects the discovery implementation: {@code jndi} or {@code static}. */
    public static final String DISCOVERY_TYPE = Constants.CONFIG_PREFIX + "discovery.type";

    /** Comma-separated ws[s]:// host list used when discovery.type is {@code static}. */
    public static final String DISCOVERY_STATIC_HOSTS = Constants.CONFIG_PREFIX + "discovery.static.hosts";

    private final com.google.inject.Provider<Properties> configurationSupplier;

    public ClusterClientGuiceModule(final com.google.inject.Provider<Properties> configurationSupplier) {
        this.configurationSupplier = configurationSupplier;
    }

    @Override
    protected void configure() {

        // NOTE: the cluster configuration keys are deliberately NOT bound here. ConfigurationModule
        // generically binds every property as a @Named String, and Guice 7 treats a private module
        // re-binding a key the parent environment already binds as a fatal BindingAlreadySet error
        // at injector-creation time (verified empirically). This module therefore reads the values
        // straight from its configuration supplier, with the same fallbacks, in
        // {@link #provideDiscoveryService()}.

        bind(PayloadReader.class).to(KryoPayloadReader.class).asEagerSingleton();
        bind(PayloadWriter.class).to(KryoPayloadWriter.class).asEagerSingleton();

        expose(InstanceDiscoveryService.class);
        expose(RemoteInvokerRegistry.class);
        expose(RemoteElementRegistry.class);
        expose(PayloadReader.class);
        expose(PayloadWriter.class);

    }

    private String configurationValue(final String key, final String fallback) {
        final var properties = configurationSupplier.get();
        return properties.getProperty(key, fallback);
    }

    @Provides
    InstanceDiscoveryService provideDiscoveryService() {

        final var discoveryType = configurationValue(DISCOVERY_TYPE, "jndi");
        final var staticHosts = configurationValue(DISCOVERY_STATIC_HOSTS, "");
        final var srvQuery = configurationValue(Constants.SRV_QUERY, "_elements._tcp.internal");
        final var srvServers = configurationValue(Constants.SRV_SERVERS, "");

        final var normalized = discoveryType == null ? "jndi" : discoveryType.trim().toLowerCase();

        return switch (normalized) {

            case "static" -> {
                final var addresses = Arrays.stream(staticHosts.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .toList();
                yield new StaticInstanceDiscoveryService(addresses);
            }

            case "jndi" -> new JndiSrvInstanceDiscoveryService(srvQuery, srvServers);

            default -> throw new IllegalArgumentException(
                    format("Unknown %s: %s (expected jndi or static)", DISCOVERY_TYPE, discoveryType));

        };

    }

    @Provides
    @Singleton
    RemoteInvokerRegistry provideRemoteInvokerRegistry(
            final InstanceDiscoveryService instanceDiscoveryService,
            final PayloadWriter payloadWriter,
            final PayloadReader payloadReader) {

        // The JNDI feed cannot accept subscriptions before it is started — its context does not
        // exist until start() — and the registry subscribes in its constructor, so the feed must
        // be started FIRST. The static feed accepts subscriptions at any time; starting it before
        // the registry exists is safe because the registry announces the hosts the feed already
        // knows via rediscover() below.
        if (instanceDiscoveryService instanceof StaticInstanceDiscoveryService staticDiscovery) {
            staticDiscovery.start();
        } else if (instanceDiscoveryService instanceof JndiSrvInstanceDiscoveryService jndiDiscovery) {
            jndiDiscovery.start();
        }

        final var handshakeHeaders = handshakeHeaders();

        final var registry = new StandardRemoteInvokerRegistry(
                instanceDiscoveryService,
                hostInfo -> {
                    final var invoker = new JakartaWebsocketRemoteInvoker();
                    invoker.connect(hostInfo.address(), payloadWriter, payloadReader, 10, TimeUnit.SECONDS,
                            handshakeHeaders);
                    return invoker;
                });

        if (instanceDiscoveryService instanceof StaticInstanceDiscoveryService) {
            registry.rediscover();
        }

        return registry;

    }

    /**
     * Provides the remote-element registry on top of the invoker registry: the client-side surface
     * an Element uses to obtain proxies for services hosted on other instances.
     */
    @Provides
    @Singleton
    RemoteElementRegistry provideRemoteElementRegistry(final RemoteInvokerRegistry remoteInvokerRegistry) {
        return new StandardRemoteElementRegistry(remoteInvokerRegistry);
    }

    /**
     * Builds the handshake credential headers from configuration, per the Auth & security design:
     * a minted session (the control-plane / system path, sent as the {@code Elements-SessionSecret}
     * header) and/or an OIDC machine token (the automation path, sent as
     * {@code Authorization: Bearer}). Workers enforce one of these on every upgrade; a node with
     * neither configured can only dial unauthenticated workers.
     */
    private Map<String, String> handshakeHeaders() {

        final var headers = new LinkedHashMap<String, String>();

        final var sessionSecret = configurationValue(Constants.AUTH_SESSION_SECRET, "");
        if (sessionSecret != null && !sessionSecret.isBlank()) {
            headers.put(Headers.SESSION_SECRET, sessionSecret);
        }

        final var machineToken = configurationValue(Constants.AUTH_MACHINE_TOKEN, "");
        if (machineToken != null && !machineToken.isBlank()) {
            headers.put(Constants.AUTHORIZATION_HEADER, "Bearer " + machineToken);
        }

        return headers;

    }

}
