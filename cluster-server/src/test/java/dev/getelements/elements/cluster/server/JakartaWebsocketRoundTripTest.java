package dev.getelements.elements.cluster.server;

import dev.getelements.elements.cluster.client.JakartaWebsocketRemoteInvoker;
import dev.getelements.elements.cluster.common.kryo.KryoPayloadReader;
import dev.getelements.elements.cluster.common.kryo.KryoPayloadWriter;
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
import dev.getelements.elements.sdk.cluster.remote.annotation.Dispatch;
import dev.getelements.elements.sdk.cluster.remote.annotation.ErrorHandler;
import dev.getelements.elements.sdk.cluster.remote.annotation.ResultHandler;
import dev.getelements.elements.sdk.cluster.remote.annotation.Serialize;
import dev.getelements.elements.sdk.cluster.remote.dto.Invocation;
import dev.getelements.elements.sdk.cluster.remote.dto.InvocationResult;
import dev.getelements.elements.sdk.cluster.remote.exception.ServiceNotFoundException;
import dev.getelements.elements.sdk.util.io.PayloadReader;
import dev.getelements.elements.sdk.util.io.PayloadWriter;
import dev.getelements.elements.sdk.deployment.ElementRuntimeService;
import dev.getelements.elements.sdk.model.system.ElementDeployment;
import dev.getelements.elements.sdk.record.ElementDefinitionRecord;
import dev.getelements.elements.sdk.record.ElementRecord;
import dev.getelements.elements.sdk.record.ElementServiceKey;
import jakarta.websocket.server.ServerContainer;
import org.eclipse.jetty.ee10.websocket.jakarta.server.config.JakartaWebSocketServletContainerInitializer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.fail;

/**
 * A true in-JVM WebSocket round-trip: boots a Jetty server hosting the
 * {@code JakartaWebsocketInvocationEndpoint} at /cluster/v1 (registered programmatically with a
 * {@code ClusterServerEndpointConfig}, exactly as production bootstrap will), then dials it with a
 * real {@code JakartaWebsocketRemoteInvoker} and exercises the dispatch pipeline over the wire.
 *
 * This is the Phase-0 acceptance gate: dial → invoke → result → close, through a real socket,
 * real codec, real multiplexing.
 */
public class JakartaWebsocketRoundTripTest {

    private static final String ELEMENT_NAME = "round-trip-element";

    private Server server;

    private int port;

    private StandardRemoteInvocationDispatcher dispatcher;

    private JakartaWebsocketRemoteInvoker invoker;

    private final PayloadWriter payloadWriter = new KryoPayloadWriter();

    private final PayloadReader payloadReader = new KryoPayloadReader();

    @BeforeClass
    public void startServer() throws Exception {

        server = new Server();
        final var connector = new ServerConnector(server);
        server.addConnector(connector);

        final var context = new ServletContextHandler(ServletContextHandler.NO_SESSIONS);
        context.setContextPath("/");

        JakartaWebSocketServletContainerInitializer.configure(context, (servletContext, container) -> {
            dispatcher = new StandardRemoteInvocationDispatcher();
            final var endpointConfig = new ClusterServerEndpointConfig(
                    dispatcher, payloadWriter, payloadReader);
            ((ServerContainer) container).addEndpoint(endpointConfig);
        });

        server.setHandler(context);
        server.start();

        port = connector.getLocalPort();

    }

    @AfterClass(alwaysRun = true)
    public void stopServer() throws Exception {
        if (server != null) server.stop();
    }

    @BeforeMethod
    public void connectInvoker() {

        invoker = new JakartaWebsocketRemoteInvoker();

        invoker.connect(
                "ws://localhost:" + port + Constants.ENDPOINT_PATH,
                payloadWriter,
                payloadReader,
                10,
                TimeUnit.SECONDS);

        registerRuntime("deployment-round-trip", new TestServiceImpl());

    }

    @AfterMethod
    public void disconnectInvoker() {
        if (invoker != null) invoker.close();
    }

    @Test
    public void synchronousRoundTrip() throws Exception {

        final var result = invoker.invokeSync(
                newInvocation("echo", List.of("java.lang.String"), List.of("hello"), Dispatch.Type.SYNCHRONOUS),
                List.of(),
                error -> {});

        assertEquals(result, "hello");

    }

    @Test
    public void asynchronousRoundTripDeliversResultViaHandler() throws Exception {

        final var future = new CompletableFuture<String>();

        // Raw parameter indices: @Serialize is param 0, the @ResultHandler is param 1 — the list
        // is padded to the parameter count with nulls at non-handler positions.
        final List<Consumer<InvocationResult>> consumers =
                Arrays.asList(null, (Consumer<InvocationResult>) result -> future.complete((String) result.result()));

        invoker.invokeCompletionStage(
                newInvocation(
                        "echoAsync",
                        List.of("java.lang.String", "java.util.function.Consumer"),
                        List.of("hello"),
                        Dispatch.Type.ASYNCHRONOUS),
                consumers,
                error -> future.completeExceptionally(error.throwable()));

        assertEquals(future.get(10, TimeUnit.SECONDS), "hello!");

    }

    @Test
    public void methodExceptionSurfacesRemotely() {

        final var invocation = newInvocation(
                "explode", List.of("java.lang.String"), List.of("x"), Dispatch.Type.SYNCHRONOUS);

        try {
            invoker.invokeSync(invocation, List.of(), error -> {});
            fail("Expected the remote method exception to surface.");
        } catch (final Exception ex) {
            assertTrue(String.valueOf(ex).contains("boom: x"), "Expected remote message, got: " + ex);
        }

    }

    @Test
    public void unknownDeploymentFailsRemotely() {

        final var invocation = newInvocation(
                DeploymentId.forUniqueName("no-such-deployment"),
                "echo", List.of("java.lang.String"), List.of("hi"), Dispatch.Type.SYNCHRONOUS);

        try {
            invoker.invokeSync(invocation, List.of(), error -> {});
            fail("Expected a ServiceNotFoundException to surface.");
        } catch (final Exception ex) {
            assertTrue(ex instanceof ServiceNotFoundException, "Expected ServiceNotFoundException, got: " + ex);
        }

    }

    @Test
    public void concurrentInvocationsMultiplexOverOneSession() throws Exception {

        final var futures = new java.util.ArrayList<java.util.concurrent.CompletableFuture<Object>>();

        for (int i = 0; i < 10; i++) {
            final var label = "msg-" + i;
            final var invocation = newInvocation(
                    "echo", List.of("java.lang.String"), List.of(label), Dispatch.Type.SYNCHRONOUS);
            final var future = invoker.invokeCompletionStage(invocation, List.of(), error -> {})
                    .toCompletableFuture();
            futures.add(future);
        }

        for (int i = 0; i < futures.size(); i++) {
            assertEquals(futures.get(i).get(10, TimeUnit.SECONDS), "msg-" + i,
                    "Response correlation failed for invocation " + i);
        }

    }

    private Invocation newInvocation(
            final String methodName,
            final List<String> parameterTypeNames,
            final List<Object> arguments,
            final Dispatch.Type dispatchType) {
        return newInvocation(DeploymentId.forUniqueName("deployment-round-trip"),
                methodName, parameterTypeNames, arguments, dispatchType);
    }

    private Invocation newInvocation(
            final DeploymentId deploymentId,
            final String methodName,
            final List<String> parameterTypeNames,
            final List<Object> arguments,
            final Dispatch.Type dispatchType) {

        final var instanceSelector = new RemoteInstanceSelector(null, deploymentId);
        final var elementAddress = instanceSelector.withElement(ELEMENT_NAME, ElementAddress.DEFAULT_INDEX);
        final var serviceAddress = elementAddress.withService(TestService.class.getName());
        final var methodAddress = serviceAddress.withMethod(methodName, parameterTypeNames);

        return new Invocation(methodAddress, parameterTypeNames, arguments, dispatchType);

    }

    private void registerRuntime(final String uniqueDeploymentName, final Object serviceInstance) {

        final var element = newElement(ELEMENT_NAME, TestService.class, serviceInstance);

        final var deployment = new ElementDeployment(
                uniqueDeploymentName,
                uniqueDeploymentName,
                null,
                null,
                java.util.Map.of(),
                java.util.Map.of(),
                java.util.Map.of(),
                java.util.List.of(),
                java.util.List.of(),
                false,
                false,
                java.util.List.of(),
                dev.getelements.elements.sdk.model.system.ElementDeploymentState.UNLOADED,
                0L);

        final var runtimeRecord = new ElementRuntimeService.RuntimeRecord(
                deployment,
                ElementRuntimeService.RuntimeStatus.CLEAN,
                false,
                null,
                List.of(element),
                List.of(), List.of(), List.of(), List.of(), java.util.Map.of(), java.util.Map.of(), List.of(), List.of(), List.of());

        dispatcher.onRuntimeLoaded(runtimeRecord);

    }

    private static Element newElement(
            final String elementName,
            final Class<?> serviceInterface,
            final Object serviceInstance) {

        final var definition = new ElementDefinitionRecord(
                JakartaWebsocketRoundTripTest.class.getPackage(),
                elementName,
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
                JakartaWebsocketRoundTripTest.class.getClassLoader());

        final ServiceLocator serviceLocator = new ServiceLocator() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> Optional<Supplier<T>> findInstance(final ElementServiceKey<T> key) {
                if (serviceInterface.equals(key.type())) {
                    final Supplier<T> supplier = () -> (T) serviceInstance;
                    return Optional.of(supplier);
                }
                return Optional.empty();
            }
        };

        return new Element() {

            @Override
            public ElementRecord getElementRecord() {
                return elementRecord;
            }

            @Override
            public ServiceLocator getServiceLocator() {
                return serviceLocator;
            }

            @Override
            public ElementRegistry getElementRegistry() {
                throw new UnsupportedOperationException();
            }

            @Override
            public ElementScope.Builder withScope() {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<ElementScope> findCurrentScope() {
                return Optional.empty();
            }

            @Override
            public void publish(final Event event) {
            }

            @Override
            public Subscription onClose(final Consumer<Element> onClose) {
                return () -> {};
            }

            @Override
            public void close() {
            }

        };

    }

    private interface TestService {

        String echo(@Serialize String value);

        String explode(@Serialize String value);

        void echoAsync(
                @Serialize String value,
                @ResultHandler Consumer<String> onResult);

    }

    private static class TestServiceImpl implements TestService {

        @Override
        public String echo(final String value) {
            return value;
        }

        @Override
        public String explode(final String value) {
            throw new IllegalStateException("boom: " + value);
        }

        @Override
        public void echoAsync(final String value, final Consumer<String> onResult) {
            onResult.accept(value + "!");
        }

    }

}
