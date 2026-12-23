package dev.getelements.elements.jetty;

import com.google.inject.AbstractModule;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import dev.getelements.elements.cluster.server.ClusterServerEndpointConfig;
import dev.getelements.elements.cluster.server.Constants;
import dev.getelements.elements.cluster.server.StandardClusterInstanceMetadataService;
import dev.getelements.elements.jetty.security.ClusterHandshakeAuthenticator;
import dev.getelements.elements.jetty.security.ClusterHandshakeAuthenticationHandler;
import dev.getelements.elements.sdk.cluster.remote.RemoteInvocationDispatcher;
import dev.getelements.elements.sdk.util.io.PayloadReader;
import dev.getelements.elements.sdk.util.io.PayloadWriter;
import dev.getelements.elements.servlet.HttpContextRoot;
import dev.getelements.elements.deployment.jetty.loader.HttpPathRegistry;
import jakarta.inject.Inject;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.server.Handler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static java.lang.String.format;
import static org.eclipse.jetty.ee10.servlet.ServletContextHandler.NO_SESSIONS;

/**
 * Serves the cluster fabric's WebSocket endpoint at {@code /cluster} (endpoint path
 * {@code /cluster/v1}) behind the mandatory handshake-authentication gate. The module is
 * installed in {@link ClusterMode#worker} mode only: external nodes neither bind nor reference
 * the cluster handler, so the key never appears in an external-mode graph and the socket is
 * not served. (An unconditional {@code getProvider()} lookup of the handler key from a
 * both-modes module fails injector creation in external mode — see
 * {@code ElementsServletContextModule}.)
 *
 * <p>Ordering matters, and in Jetty 12 it can only be satisfied at the handler level:
 * {@code WebSocketUpgradeFilter.ensureFilter()} prepends itself to the front of the filter
 * chain, so a servlet-level authentication filter on the endpoint path is always bypassed by
 * the upgrade. The {@link ClusterHandshakeAuthenticationHandler} wrapper therefore sits in front
 * of the cluster {@code ServletContextHandler}, rejecting uncredentialed handshakes with HTTP
 * 401 before the socket is ever accepted.</p>
 */
public class ClusterServeModule extends AbstractModule {

    private static final Logger logger = LoggerFactory.getLogger(ClusterServeModule.class);

    /**
     * The servlet context path hosting the cluster endpoint. The endpoint itself sits at
     * {@code /cluster/v1}.
     */
    public static final String CLUSTER_CONTEXT_PATH = "/cluster";

    /**
     * The binding name under which the cluster handler is exposed, consumed by
     * {@code ElementsServletContextModule}'s handler sequence when the mode is worker.
     */
    public static final String CLUSTER_HANDLER =
            "dev.getelements.elements.jetty.handler.cluster";

    @Override
    protected void configure() {
        bind(ClusterHandshakeAuthenticator.class).asEagerSingleton();
        bind(Handler.class)
                .annotatedWith(new NamedImpl(CLUSTER_HANDLER))
                .toProvider(ClusterHandlerProvider.class)
                .asEagerSingleton();
    }

    /**
     * Provides the worker node's {@link Handler} for the cluster surface. The handler is NOT
     * started here — Jetty starts it when (and only when) it is attached to the live handler
     * sequence, which happens in worker mode only.
     */
    static class ClusterHandlerProvider implements com.google.inject.Provider<Handler> {

        private RemoteInvocationDispatcher dispatcher;

        private PayloadWriter payloadWriter;

        private PayloadReader payloadReader;

        private StandardClusterInstanceMetadataService instanceMetadataService;

        private ClusterHandshakeAuthenticator authenticator;

        private HttpPathRegistry httpPathRegistry;

        @Inject
        public void setAuthenticator(final ClusterHandshakeAuthenticator authenticator) {
            this.authenticator = authenticator;
        }

        @Inject
        public void setHttpPathRegistry(final HttpPathRegistry httpPathRegistry) {
            this.httpPathRegistry = httpPathRegistry;
        }

        @Inject
        public void setDispatcher(final RemoteInvocationDispatcher dispatcher) {
            this.dispatcher = dispatcher;
        }

        @Inject
        public void setPayloadWriter(final PayloadWriter payloadWriter) {
            this.payloadWriter = payloadWriter;
        }

        @Inject
        public void setPayloadReader(final PayloadReader payloadReader) {
            this.payloadReader = payloadReader;
        }

        @Inject
        public void setInstanceMetadataService(final StandardClusterInstanceMetadataService instanceMetadataService) {
            this.instanceMetadataService = instanceMetadataService;
        }

        @Override
        public Handler get() {

            final var contextPath = CLUSTER_CONTEXT_PATH;

            if (!getHttpPathRegistry().register(contextPath)) {
                throw new IllegalStateException("Path already registered: " + contextPath);
            }

            final var handler = new ServletContextHandler(NO_SESSIONS);
            handler.setContextPath(contextPath);

            // The endpoint config declares its path RELATIVE to the serving context: Jakarta WS
            // resolves ServerEndpointConfig paths against the enclosing ServletContextHandler, so
            // under this /cluster context the endpoint must be registered at /v1 to answer at the
            // wire-visible Constants.ENDPOINT_PATH (/cluster/v1). Registering the absolute path
            // here would double-prefix it (/cluster/cluster/v1) and every external peer's dial
            // would 404.
            if (!Constants.ENDPOINT_PATH.startsWith(contextPath)) {
                throw new IllegalStateException(format(
                        "Cluster endpoint path %s must live under the cluster context path %s.",
                        Constants.ENDPOINT_PATH, contextPath));
            }

            final var endpointSubPath = Constants.ENDPOINT_PATH.substring(contextPath.length());

            org.eclipse.jetty.ee10.websocket.jakarta.server.config.JakartaWebSocketServletContainerInitializer
                    .configure(handler, (servletContext, wsContainer) -> {
                try {
                    ((ServerContainer) wsContainer).addEndpoint(new ClusterServerEndpointConfig(
                            getDispatcher(),
                            getPayloadWriter(),
                            getPayloadReader(),
                            getInstanceMetadataService(),
                            endpointSubPath));
                } catch (Exception ex) {
                    throw new RuntimeException("Failed to register cluster endpoint.", ex);
                }
            });

            // Jetty 12 prepends its WebSocketUpgradeFilter ahead of every servlet filter, so the
            // authentication gate must live at the handler level: the wrapper runs before all
            // servlet machinery and rejects uncredentialed upgrades with HTTP 401.
            final var authenticationGate = new ClusterHandshakeAuthenticationHandler(getAuthenticator());
            authenticationGate.setHandler(handler);

            logger.info("Cluster endpoint registered at {} behind the handshake authentication gate",
                    Constants.ENDPOINT_PATH);

            return authenticationGate;

        }

        public RemoteInvocationDispatcher getDispatcher() {
            return dispatcher;
        }

        public PayloadWriter getPayloadWriter() {
            return payloadWriter;
        }

        public PayloadReader getPayloadReader() {
            return payloadReader;
        }

        public StandardClusterInstanceMetadataService getInstanceMetadataService() {
            return instanceMetadataService;
        }

        public ClusterHandshakeAuthenticator getAuthenticator() {
            return authenticator;
        }

        public HttpPathRegistry getHttpPathRegistry() {
            return httpPathRegistry;
        }

    }

    /**
     * Minimal {@link jakarta.inject.Named} implementation standing in for Guice's
     * {@code Names.named} output, whose binding instances are not statically accessible here.
     */
    private record NamedImpl(String value) implements jakarta.inject.Named {

        @Override
        public Class<? extends java.lang.annotation.Annotation> annotationType() {
            return jakarta.inject.Named.class;
        }

        @Override
        public boolean equals(final Object o) {
            return o instanceof jakarta.inject.Named named && value().equals(named.value());
        }

        @Override
        public int hashCode() {
            return (127 * "value".hashCode()) ^ value().hashCode();
        }

    }

}
