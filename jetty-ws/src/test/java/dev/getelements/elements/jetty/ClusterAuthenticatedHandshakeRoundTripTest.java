package dev.getelements.elements.jetty;

import dev.getelements.elements.cluster.client.JakartaWebsocketRemoteInvoker;
import dev.getelements.elements.cluster.common.Constants;
import dev.getelements.elements.cluster.common.kryo.KryoPayloadReader;
import dev.getelements.elements.cluster.common.kryo.KryoPayloadWriter;
import dev.getelements.elements.cluster.server.ClusterServerEndpointConfig;
import dev.getelements.elements.cluster.server.StandardClusterInstanceMetadataService;
import dev.getelements.elements.cluster.server.StandardRemoteInvocationDispatcher;
import dev.getelements.elements.jetty.security.ClusterHandshakeAuthenticator;
import dev.getelements.elements.jetty.security.ClusterHandshakeAuthenticationHandler;
import dev.getelements.elements.sdk.Element;
import dev.getelements.elements.sdk.ElementRegistry;
import dev.getelements.elements.sdk.ElementScope;
import dev.getelements.elements.sdk.ElementType;
import dev.getelements.elements.sdk.Event;
import dev.getelements.elements.sdk.ServiceLocator;
import dev.getelements.elements.sdk.Subscription;
import dev.getelements.elements.sdk.address.ElementAddress;
import dev.getelements.elements.sdk.cluster.address.RemoteInstanceSelector;
import dev.getelements.elements.sdk.cluster.id.DeploymentId;
import dev.getelements.elements.sdk.cluster.id.InstanceId;
import dev.getelements.elements.sdk.cluster.remote.annotation.Dispatch;
import dev.getelements.elements.sdk.cluster.remote.annotation.Serialize;
import dev.getelements.elements.sdk.cluster.remote.dto.Invocation;
import dev.getelements.elements.sdk.deployment.ElementRuntimeService;
import dev.getelements.elements.sdk.model.Headers;
import dev.getelements.elements.sdk.model.auth.MachineToken;
import dev.getelements.elements.sdk.model.auth.MachineTokenClaims;
import dev.getelements.elements.sdk.model.auth.MachineTokenRequest;
import dev.getelements.elements.sdk.model.exception.UnauthorizedException;
import dev.getelements.elements.sdk.model.session.Session;
import dev.getelements.elements.sdk.model.system.ElementDeployment;
import dev.getelements.elements.sdk.model.system.ElementDeploymentState;
import dev.getelements.elements.sdk.record.ElementDefinitionRecord;
import dev.getelements.elements.sdk.record.ElementRecord;
import dev.getelements.elements.sdk.record.ElementServiceKey;
import dev.getelements.elements.sdk.service.auth.MachineTokenService;
import dev.getelements.elements.sdk.service.auth.SessionService;
import dev.getelements.elements.sdk.util.io.PayloadReader;
import dev.getelements.elements.sdk.util.io.PayloadWriter;
import jakarta.websocket.server.ServerContainer;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.websocket.jakarta.server.config.JakartaWebSocketServletContainerInitializer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static java.lang.String.format;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

/**
 * Phase 3's exit gate: the two-node acceptance with handshake auth ON — the Auth &amp; security
 * design's credential matrix, end to end over a real WebSocket upgrade:
 *
 * <ul>
 *     <li>an uncredentialed upgrade is rejected with HTTP 401 before the socket is accepted;</li>
 *     <li>an invalid session secret is rejected the same way;</li>
 *     <li>a valid minted session ({@code Elements-SessionSecret}) routes a
 *     {@code @RemotelyInvokable} invocation to the worker's element;</li>
 *     <li>a valid OIDC machine token ({@code Authorization: Bearer}) routes the same way.</li>
 * </ul>
 *
 * <p>The worker node mirrors {@code ClusterServeModule}'s production shape: the cluster
 * {@code ServletContextHandler} (websocket endpoint only) wrapped in the
 * {@code ClusterHandshakeAuthenticationHandler} gate. The gate exists because Jetty 12 prepends
 * its {@code WebSocketUpgradeFilter} ahead of every servlet filter — an authentication filter
 * mapped on the endpoint path is always bypassed by the upgrade, so the check must run at the
 * handler level, before any servlet machinery. The client side is the real
 * {@code JakartaWebsocketRemoteInvoker} with handshake headers — the credential channel added
 * alongside this test.</p>
 */
public class ClusterAuthenticatedHandshakeRoundTripTest {

    private static final String ELEMENT_NAME = "auth-handshake-element";

    private static final String DEPLOYMENT_NAME = "deployment-auth-worker";

    private static final String VALID_SESSION_SECRET = "valid-session-secret";

    private static final String VALID_MACHINE_TOKEN = "valid-machine-token";

    private static final String MACHINE_TOKEN_AUDIENCE = "elements-cluster";

    private final PayloadWriter payloadWriter = new KryoPayloadWriter();

    private final PayloadReader payloadReader = new KryoPayloadReader();

    private Server server;

    private int port;

    @BeforeClass
    public void startAuthenticatedWorker() throws Exception {
        server = startAuthedWorkerNode();
        port = ((ServerConnector) server.getConnectors()[0]).getLocalPort();
    }

    @AfterClass(alwaysRun = true)
    public void stopWorker() throws Exception {
        if (server != null) server.stop();
    }

    @Test
    public void uncredentialedUpgradeIsRejectedBeforeAcceptance() {
        final var rejected = connectExpectingRejection(Map.of());
        assertTrue(rejected, "An uncredentialed upgrade must be rejected before the socket is accepted.");
    }

    @Test
    public void invalidSessionSecretIsRejected() {
        final var headers = Map.of(Headers.SESSION_SECRET, "definitely-not-the-session-secret");
        final var rejected = connectExpectingRejection(headers);
        assertTrue(rejected, "An invalid session secret must be rejected.");
    }

    @Test
    public void validSessionSecretRoutesInvocation() throws Exception {
        try (final var invoker = connect(Map.of(Headers.SESSION_SECRET, VALID_SESSION_SECRET))) {
            assertEquals(invokeEcho(invoker), "W:hello",
                    "The invocation must route to the worker's element over an authenticated handshake.");
        }
    }

    @Test
    public void validMachineTokenRoutesInvocation() throws Exception {
        final var headers = Map.of(Constants.AUTHORIZATION_HEADER, format("Bearer %s", VALID_MACHINE_TOKEN));
        try (final var invoker = connect(headers)) {
            assertEquals(invokeEcho(invoker), "W:hello",
                    "The invocation must route to the worker's element over an authenticated handshake.");
        }
    }

    private JakartaWebsocketRemoteInvoker connect(final Map<String, String> handshakeHeaders) {
        final var invoker = new JakartaWebsocketRemoteInvoker();
        invoker.connect(format("ws://localhost:%d%s", port, Constants.ENDPOINT_PATH),
                payloadWriter, payloadReader, 10, TimeUnit.SECONDS, handshakeHeaders);
        return invoker;
    }

    private boolean connectExpectingRejection(final Map<String, String> handshakeHeaders) {
        try (final var ignored = connect(handshakeHeaders)) {
            return false;
        } catch (final RuntimeException ex) {
            // The container wraps the failed upgrade; the cause chain must carry the 401.
            return causeChainMentions(ex, "401") || causeChainMentions(ex, "Unauthorized");
        }
    }

    private static boolean causeChainMentions(final Throwable throwable, final String needle) {
        for (var current = throwable; current != null; current = current.getCause()) {
            if (String.valueOf(current.getMessage()).contains(needle)) return true;
        }
        return false;
    }

    private Object invokeEcho(final JakartaWebsocketRemoteInvoker invoker) throws Exception {

        final var selector = new RemoteInstanceSelector(null, DeploymentId.forUniqueName(DEPLOYMENT_NAME));

        final var elementAddress = selector.withElement(ELEMENT_NAME, ElementAddress.DEFAULT_INDEX);
        final var serviceAddress = elementAddress.withService(TestService.class.getName());
        final var methodAddress = serviceAddress.withMethod("echo", List.of("java.lang.String"));

        final var invocation = new Invocation(
                methodAddress,
                List.of("java.lang.String"),
                List.of("hello"),
                Dispatch.Type.SYNCHRONOUS);

        return invoker.invokeSync(invocation, List.of(), error -> {});

    }

    private Server startAuthedWorkerNode() throws Exception {

        final var server = new Server();
        final var connector = new ServerConnector(server);
        server.addConnector(connector);

        final var context = new ServletContextHandler(ServletContextHandler.NO_SESSIONS);
        context.setContextPath("/");

        JakartaWebSocketServletContainerInitializer.configure(context, (servletContext, container) -> {

            final var dispatcher = new StandardRemoteInvocationDispatcher();
            final var registry = new StubRegistry();

            final var deployment = new ElementDeployment(
                    DEPLOYMENT_NAME, DEPLOYMENT_NAME, null, null, Map.of(), Map.of(), Map.of(),
                    List.of(), List.of(), false, false, List.of(),
                    ElementDeploymentState.UNLOADED, 0L);

            final var runtimeRecord = new ElementRuntimeService.RuntimeRecord(
                    deployment,
                    ElementRuntimeService.RuntimeStatus.CLEAN,
                    false,
                    null,
                    List.of(newElement(new TestServiceImpl())),
                    List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of(),
                    List.of(), List.of(), List.of());

            // Explicit event subscription — the verified Phase-2 wiring for the dispatcher's
            // runtime tracking (annotation scanning does not reach plain classes).
            final var subscription = registry.onEvent(event -> {
                if (ElementRuntimeService.RUNTIME_LOADED.equals(event.getEventName())) {
                    final var record = event.getEventArguments().stream()
                            .filter(ElementRuntimeService.RuntimeRecord.class::isInstance)
                            .map(ElementRuntimeService.RuntimeRecord.class::cast)
                            .findFirst().orElse(null);
                    if (record != null) dispatcher.onRuntimeLoaded(record);
                }
            });

            registry.publish(new Event() {
                @Override public String getEventName() { return ElementRuntimeService.RUNTIME_LOADED; }
                @Override public List<Object> getEventArguments() { return List.of(runtimeRecord); }
            });
            subscription.unsubscribe();

            final var metadataService = new StandardClusterInstanceMetadataService(
                    InstanceId.randomInstanceId(), registry);

            final var endpointConfig = new ClusterServerEndpointConfig(
                    dispatcher, payloadWriter, payloadReader, metadataService);
            ((ServerContainer) container).addEndpoint(endpointConfig);

        });

        // Production shape, per ClusterServeModule: the cluster ServletContextHandler (websocket
        // endpoint only) wrapped in the handshake authentication gate — Jetty 12 prepends its
        // WebSocketUpgradeFilter ahead of every servlet filter, so the 401 must be issued at the
        // handler level, before any servlet machinery sees the upgrade.
        final var authenticator = new ClusterHandshakeAuthenticator();
        authenticator.setSessionService(new StubSessionService());
        authenticator.setMachineTokenService(new StubMachineTokenService());
        authenticator.setMachineTokenAudience(MACHINE_TOKEN_AUDIENCE);

        final var authenticationGate = new ClusterHandshakeAuthenticationHandler(authenticator);
        authenticationGate.setHandler(context);

        server.setHandler(authenticationGate);
        server.start();
        return server;

    }

    public interface TestService {
        String echo(@Serialize String value);
    }

    public static class TestServiceImpl implements TestService {
        @Override public String echo(final String value) { return "W:" + value; }
    }

    /**
     * Accepts exactly {@link #VALID_SESSION_SECRET}; anything else is unauthorized, matching the
     * standard session-validation contract the filter relies on.
     */
    private static class StubSessionService implements SessionService {

        @Override public Session checkAndRefreshSessionIfNecessary(final String sessionSecret) {
            if (VALID_SESSION_SECRET.equals(sessionSecret)) return null;
            throw new UnauthorizedException("Invalid session secret.");
        }

        @Override public void blacklistSession(final String sessionSecret) {}

        @Override public Session getSessionIfValid(final String sessionSecret) {
            return null;
        }

    }

    /**
     * Accepts exactly {@link #VALID_MACHINE_TOKEN} for {@link #MACHINE_TOKEN_AUDIENCE}; anything
     * else — unknown token or wrong audience — is unauthorized, matching the
     * {@code MachineTokenService.verify(token, expectedAudience)} contract.
     */
    private static class StubMachineTokenService implements MachineTokenService {

        @Override public MachineToken issue(final MachineTokenRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override public MachineTokenClaims verify(final String token, final String expectedAudience) {
            if (!VALID_MACHINE_TOKEN.equals(token)) {
                throw new UnauthorizedException("Unknown machine token.");
            }
            if (!MACHINE_TOKEN_AUDIENCE.equals(expectedAudience)) {
                throw new UnauthorizedException("Machine token audience mismatch.");
            }
            return null;
        }

        @Override public void revoke(final String tokenId, final long expiresAtMillis) {}

    }

    /**
     * Minimal ElementRegistry exposing publish/onEvent for the explicit runtime-event
     * subscription.
     */
    private static class StubRegistry implements ElementRegistry {

        private final List<Consumer<Event>> consumers = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override public void publish(final Event event) {
            consumers.forEach(consumer -> consumer.accept(event));
        }

        @Override public Subscription onEvent(final Consumer<Event> onEvent) {
            consumers.add(onEvent);
            return () -> consumers.remove(onEvent);
        }

        @Override public void close() {
            consumers.clear();
        }

        @Override public Subscription onClose(final Consumer<ElementRegistry> onClose) {
            return () -> {};
        }

        @Override public java.util.stream.Stream<Element> stream() {
            return java.util.stream.Stream.empty();
        }

        @Override public dev.getelements.elements.sdk.MutableElementRegistry newSubordinateRegistry() {
            throw new UnsupportedOperationException();
        }

    }

    private static Element newElement(final Object serviceInstance) {

        final var definition = new ElementDefinitionRecord(
                ClusterAuthenticatedHandshakeRoundTripTest.class.getPackage(),
                ELEMENT_NAME,
                false,
                List.of(),
                null);

        final var elementRecord = new ElementRecord(
                ElementType.SHARED_CLASSPATH,
                definition,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                null,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                ClusterAuthenticatedHandshakeRoundTripTest.class.getClassLoader());

        final ServiceLocator serviceLocator = new ServiceLocator() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> Optional<Supplier<T>> findInstance(final ElementServiceKey<T> key) {
                if (TestService.class.equals(key.type())) {
                    final Supplier<T> supplier = () -> (T) serviceInstance;
                    return Optional.of(supplier);
                }
                return Optional.empty();
            }
        };

        return new Element() {

            @Override public ElementRecord getElementRecord() { return elementRecord; }
            @Override public ServiceLocator getServiceLocator() { return serviceLocator; }
            @Override public ElementRegistry getElementRegistry() { throw new UnsupportedOperationException(); }
            @Override public ElementScope.Builder withScope() { throw new UnsupportedOperationException(); }
            @Override public Optional<ElementScope> findCurrentScope() { return Optional.empty(); }
            @Override public void publish(final Event event) {}
            @Override public Subscription onClose(final Consumer<Element> onClose) { return () -> {}; }
            @Override public void close() {}

        };

    }

}
