package dev.getelements.elements.rest.test;

import com.google.inject.AbstractModule;
import com.google.inject.Binding;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.spi.ProvisionListener.ProvisionInvocation;
import com.google.inject.spi.ProvisionListener;
import dev.getelements.elements.cluster.client.JakartaWebsocketRemoteInvoker;
import dev.getelements.elements.cluster.client.StandardRemoteInvokerRegistry;
import dev.getelements.elements.cluster.client.guice.ClusterClientGuiceModule;
import dev.getelements.elements.cluster.common.Constants;
import dev.getelements.elements.cluster.common.kryo.KryoPayloadReader;
import dev.getelements.elements.cluster.common.kryo.KryoPayloadWriter;
import dev.getelements.elements.config.DefaultConfigurationSupplier;
import dev.getelements.elements.dao.mongo.test.MongoTestInstanceModule;
import dev.getelements.elements.deployment.jetty.guice.JettySdkElementModule;
import dev.getelements.elements.jetty.ClusterMode;
import dev.getelements.elements.jetty.ElementsCoreModule;
import dev.getelements.elements.jetty.ElementsWebServiceComponent;
import dev.getelements.elements.jetty.ElementsWebServiceComponentModule;
import dev.getelements.elements.jetty.ElementsWebServices;
import dev.getelements.elements.jetty.JettyServerModule;
import dev.getelements.elements.sdk.address.ElementAddress;
import dev.getelements.elements.sdk.cluster.address.RemoteInstanceSelector;
import dev.getelements.elements.sdk.cluster.id.DeploymentId;
import dev.getelements.elements.sdk.cluster.remote.annotation.Dispatch;
import dev.getelements.elements.sdk.cluster.remote.dto.Invocation;
import dev.getelements.elements.sdk.deployment.ElementRuntimeService;
import dev.getelements.elements.sdk.deployment.TransientDeploymentRequest;
import dev.getelements.elements.sdk.dao.UserDao;
import dev.getelements.elements.sdk.model.Headers;
import dev.getelements.elements.sdk.model.session.Session;
import dev.getelements.elements.sdk.model.system.ElementPathDefinition;
import dev.getelements.elements.sdk.model.user.User;
import dev.getelements.elements.sdk.mongo.StandardMongoConfigurationService;
import dev.getelements.elements.sdk.service.auth.SessionTokenIssuer;
import dev.getelements.elements.sdk.test.TestElementArtifact;
import dev.getelements.elements.sdk.test.TestElementSpi;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static dev.getelements.elements.rest.test.TestUtils.TEST_API_ROOT;
import static dev.getelements.elements.sdk.mongo.StandardMongoConfigurationService.MONGO_CLIENT_URI;
import static dev.getelements.elements.sdk.model.Constants.HTTP_PORT;
import static java.lang.String.format;
import static java.lang.System.currentTimeMillis;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * Phase 3's exit gate: two <strong>full production graphs</strong> — booted through the exact
 * module composition {@code ElementsMain} uses ({@code JettyServerModule} + {@code
 * ElementsCoreModule(mode)} + {@code JettySdkElementModule} + {@code
 * ElementsWebServiceComponentModule(mode, all)}) — forming a real two-node cluster with
 * authentication on:
 *
 * <ul>
 *     <li>the <strong>worker</strong> node ({@code --mode worker}) serves {@code /cluster/v1}
 *     behind {@code ClusterServeModule}'s handler-level handshake gate, backed by the real
 *     {@code SessionService} against shared MongoDB, and hosts a real deployment (the
 *     {@code sdk-test-element-remote} fixture loaded through Maven coordinates, exactly like a
 *     production element);</li>
 *     <li>the <strong>external</strong> node ({@code --mode external}, the default launch) dials
 *     the worker through {@code StaticInstanceDiscoveryService} with the configured credential,
 *     and routes a remotely-invokable call to the worker's element through its
 *     {@code RemoteInvokerRegistry}.</li>
 * </ul>
 *
 * <p>This is the acceptance the directly-wired round-trip tests cannot provide: everything here —
 * the mode-gated handler lookup, the {@code InstanceId} binding, the cluster Guice wiring, the
 * dispatcher's runtime-event subscription, the deployment-to-runtime pipeline — is what a real
 * launch assembles, and this phase's own history (the external-mode injector failure, the
 * duplicate {@code cluster.srv.*} bindings that broke both modes at injector creation) is exactly
 * the class of wiring defect a hand-wired graph cannot catch.</p>
 *
 * <p>Requires Docker (the embedded MongoDB instance); CI-validated like the rest of the
 * Docker-backed suites.</p>
 */
public class ClusterWorkerExternalFullGraphIntegrationTest {

    private static final int WORKER_PORT = 48081;

    private static final int EXTERNAL_PORT = 48082;

    private static final int MONGO_PORT = 46100;

    private static final String ELEMENT_PATH = "remote";

    private static final String CLUSTER_GATE_USER = "ClusterGateSuperuser";

    /** Cluster-client discovery configuration keys (read directly from configuration by design). */
    private static final String CLIENT_DISCOVERY_TYPE = ClusterClientGuiceModule.DISCOVERY_TYPE;

    private static final String CLIENT_DISCOVERY_STATIC_HOSTS = ClusterClientGuiceModule.DISCOVERY_STATIC_HOSTS;

    /** Cluster-server metadata capacity thresholds (read directly from configuration by design). */
    private static final String SERVER_METADATA_NOT_ACCEPTING_QUALITY =
            dev.getelements.elements.cluster.server.guice.ClusterServerGuiceModule.METADATA_NOT_ACCEPTING_QUALITY;

    private static final String SERVER_METADATA_NEAR_CAPACITY_QUALITY =
            dev.getelements.elements.cluster.server.guice.ClusterServerGuiceModule.METADATA_NEAR_CAPACITY_QUALITY;

    private static final String SERVER_METADATA_NOT_ACCEPTING_MEMORY_PERCENT =
            dev.getelements.elements.cluster.server.guice.ClusterServerGuiceModule.METADATA_NOT_ACCEPTING_MEMORY_PERCENT;

    private static final String SERVER_METADATA_NEAR_CAPACITY_MEMORY_PERCENT =
            dev.getelements.elements.cluster.server.guice.ClusterServerGuiceModule.METADATA_NEAR_CAPACITY_MEMORY_PERCENT;

    private Injector workerInjector;

    private Injector externalInjector;

    private String deploymentId;

    private String elementName;

    private StandardRemoteInvokerRegistry registry;

    @BeforeClass
    public void startTwoNodeCluster() throws Exception {

        // 1. The worker node: full graph, worker mode, own Mongo + HTTP port.
        workerInjector = Guice.createInjector(new WorkerGraphModule());

        // 2. Mint the control-plane credential against the shared Mongo: a real superuser session,
        //    exactly what a provisioned system user would hold in production. The user name
        //    carries a unique suffix because an externally-provided MongoDB
        //    (ELEMENTS_TEST_MONGO_URI) persists between runs and the name is unique-indexed.
        final var userSuffix = Long.toHexString(System.currentTimeMillis());
        final var userDao = workerInjector.getInstance(UserDao.class);
        final var superuserRequest = new User();
        superuserRequest.setName(CLUSTER_GATE_USER + "." + userSuffix);
        superuserRequest.setEmail(CLUSTER_GATE_USER + "." + userSuffix + "@example.com");
        superuserRequest.setLevel(User.Level.SUPERUSER);
        // The DAO returns the saved instance (with its assigned ID); the session must reference
        // that one, not the request object.
        final var superuser = userDao.createUserWithPasswordStrict(superuserRequest, ClientContext.DUMMY_PASSWORD);

        final var session = new Session();
        session.setUser(superuser);
        session.setExpiry(java.util.concurrent.TimeUnit.MILLISECONDS.convert(1, TimeUnit.DAYS)
                + System.currentTimeMillis());
        final var sessionSecret = workerInjector
                .getInstance(SessionTokenIssuer.class)
                .issue(session)
                .getSessionSecret();

        // 3. Host a real deployment on the worker: the remote-echo fixture element, loaded from
        //    Maven coordinates the same way any production element loads.
        final var runtimeService = workerInjector.getInstance(ElementRuntimeService.class);
        final var runtimeRecord = runtimeService.loadTransientDeployment(buildRemoteDeployment());
        assertFalse(runtimeRecord.elements().isEmpty(),
                "Deployment " + runtimeRecord.deployment().id() + " loaded no elements (status "
                        + runtimeRecord.status() + "); logs: " + runtimeRecord.logs()
                        + "; errors: " + runtimeRecord.errors());
        deploymentId = runtimeRecord.deployment().id();
        elementName = runtimeRecord.elements().getFirst().getElementRecord().definition().name();

        // 4. The external node: full graph, external mode (the default launch), static discovery
        //    pointing at the worker, and the minted session as its peer credential.
        externalInjector = Guice.createInjector(new ExternalGraphModule(sessionSecret));

        // The private cluster module exposes the registry under its interface only; the dialing
        // controls live on the concrete type.
        registry = (StandardRemoteInvokerRegistry) externalInjector.getInstance(
                dev.getelements.elements.sdk.cluster.remote.RemoteInvokerRegistry.class);

        // 5. Dial the worker and wait for the peer to reach READY (metadata push on attach).
        registry.dialAll();

        final var deadline = currentTimeMillis() + TimeUnit.SECONDS.toMillis(30);
        while (currentTimeMillis() < deadline
                && registry.countInState(StandardRemoteInvokerRegistry.PeerState.READY) < 1) {
            Thread.sleep(100);
        }

        assertTrue(registry.countInState(StandardRemoteInvokerRegistry.PeerState.READY) >= 1,
                "The external node must attach to the worker; metadata received: "
                        + registry.getAllInstanceMetadata());

        // The worker's self-reported metadata must already advertise the hosted deployment — the
        // deployment loaded BEFORE this dial, so the metadata service's RUNTIME_LOADED
        // subscription must have recorded it. If this fails, the runtime events are not reaching
        // the metadata service (the same class of dead-annotation wiring the dispatcher needed).
        assertTrue(
                registry.getAllInstanceMetadata().stream()
                        .anyMatch(m -> m.deployments().contains(DeploymentId.forUniqueName(deploymentId))),
                "The worker's metadata must advertise deployment " + deploymentId + "; received: "
                        + registry.getAllInstanceMetadata());

    }

    @AfterClass(alwaysRun = true)
    public void stopTwoNodeCluster() {
        closeQuietly(registry != null, registry == null ? null : registry::close);
        closeQuietly(externalInjector != null,
                () -> externalInjector.getInstance(ElementsWebServices.class).stop());
        closeQuietly(workerInjector != null,
                () -> workerInjector.getInstance(ElementsWebServices.class).stop());
    }

    @Test
    public void externalNodeRoutesInvocationToWorkerHostedElement() throws Exception {

        final var selector = new RemoteInstanceSelector(null, DeploymentId.forUniqueName(deploymentId));

        final var elementAddress = selector.withElement(elementName, ElementAddress.DEFAULT_INDEX);
        final var serviceAddress = elementAddress.withService(
                "dev.getelements.elements.sdk.test.element.remote.RemoteEchoService");
        final var methodAddress = serviceAddress.withMethod("echo", List.of("java.lang.String"));

        final var invocation = new Invocation(
                methodAddress,
                List.of("java.lang.String"),
                List.of("hello"),
                Dispatch.Type.SYNCHRONOUS);

        final var result = registry.getBestRemoteInvoker(selector).invokeSync(invocation, List.of(), error -> {});

        assertEquals(result, "R:hello",
                "The invocation must route through the external node's registry, over the authenticated "
                        + "handshake, into the worker's hosted element.");

    }

    @Test
    public void uncredentialedUpgradeIsRejectedBeforeAcceptance() {
        assertTrue(connectExpectingRejection(Map.of()),
                "An uncredentialed upgrade must be rejected before the socket is accepted.");
    }

    @Test
    public void invalidSessionSecretIsRejected() {
        assertTrue(connectExpectingRejection(Map.of(Headers.SESSION_SECRET, "definitely-not-a-real-session-secret")),
                "An invalid session secret must be rejected by the real session validation.");
    }

    private boolean connectExpectingRejection(final Map<String, String> handshakeHeaders) {
        try (final var invoker = new JakartaWebsocketRemoteInvoker()) {
            invoker.connect(
                    format("ws://localhost:%d%s", WORKER_PORT, Constants.ENDPOINT_PATH),
                    new KryoPayloadWriter(), new KryoPayloadReader(),
                    10, TimeUnit.SECONDS, handshakeHeaders);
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

    private TransientDeploymentRequest buildRemoteDeployment() {
        return TransientDeploymentRequest.builder()
                .useDefaultRepositories(true)
                .addElement(new ElementPathDefinition(
                        ELEMENT_PATH,
                        // API classloader: the RemoteEchoService interface both ends address by name.
                        TestElementArtifact.API.getAllCoordinates().toList(),
                        // SPI builtins + the Guice SPI providing the element framework services.
                        List.of("DEFAULT"),
                        TestElementSpi.GUICE_7_0_X.getAllCoordinates().toList(),
                        // The element implementation itself.
                        TestElementArtifact.REMOTE.getAllCoordinates().toList(),
                        Map.of()))
                .build();
    }

    private static void closeQuietly(final boolean present, final ThrowingRunnable closer) {
        try {
            if (present) closer.run();
        } catch (final Exception ignored) {
            // Best-effort teardown; the JVM shutdown hooks cover the rest.
        }
    }

    /** A {@link Runnable} that may throw — teardown is best-effort, so exceptions are swallowed. */
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    /**
     * The worker node's graph: identical module composition to {@code ElementsMain --mode worker},
     * with per-node configuration (own HTTP port, own embedded MongoDB, cluster keys). The
     * configuration supplier extends {@code DefaultConfigurationSupplier} — exactly like the
     * shared fixture module — so {@code ElementsCoreModule} takes its defaults-merging path and
     * every module's {@code @ElementDefaultAttribute}/{@code ModuleDefaults} catalog is bound.
     */
    private static class WorkerGraphModule extends AbstractModule {

        @Override
        protected void configure() {

            // Same hook the shared Mongo test kit provides (IntegrationTestModule): when
            // ELEMENTS_TEST_MONGO_URI is set, no MongoDB process is started and the tests
            // connect to the supplied, already-running instance — e.g. a mongod Pod started
            // for environments without a Docker daemon.
            final var externalMongoUri = System.getenv("ELEMENTS_TEST_MONGO_URI");
            final var mongoUri = (externalMongoUri != null && !externalMongoUri.isBlank())
                    ? externalMongoUri
                    : format("mongodb://127.0.0.1:%d/?socketTimeoutMS=30000", MONGO_PORT);

            final var configurationSupplier = new DefaultConfigurationSupplier() {
                @Override
                public Properties get() {
                    final var properties = super.get();
                    properties.put(HTTP_PORT, String.valueOf(WORKER_PORT));
                    properties.put(TEST_API_ROOT, format("http://localhost:%d/api/rest", WORKER_PORT));
                    properties.put(MONGO_CLIENT_URI, mongoUri);
                    // A 1-second container sync poll keeps deployment reconcile contention short.
                    properties.put("dev.getelements.elements.container.poll.interval.seconds", "1");
                    // A worker that hosts deployments but has no peers to dial: static discovery
                    // with an empty host list keeps the client block inert.
                    properties.put(CLIENT_DISCOVERY_TYPE, "static");
                    properties.put(CLIENT_DISCOVERY_STATIC_HOSTS, "");
                    // The test container is heavily loaded (two full graphs + the build JVM);
                    // pin permissive capacity thresholds so the worker reports ACCEPTING instead
                    // of tripping the default 0.90-quality NOT_ACCEPTING_JOBS gate, which would
                    // legitimately filter it out of routing.
                    properties.put(SERVER_METADATA_NOT_ACCEPTING_QUALITY, "99.0");
                    properties.put(SERVER_METADATA_NEAR_CAPACITY_QUALITY, "98.0");
                    properties.put(SERVER_METADATA_NOT_ACCEPTING_MEMORY_PERCENT, "99.0");
                    properties.put(SERVER_METADATA_NEAR_CAPACITY_MEMORY_PERCENT, "98.0");
                    return properties;
                }
            };

            install(new TestVersionServiceModule());
            if (externalMongoUri == null || externalMongoUri.isBlank()) {
                install(new MongoTestInstanceModule(MONGO_PORT));
            }
            install(new JettySdkElementModule());

            install(new JettyServerModule());
            install(new ElementsCoreModule(ClusterMode.worker, configurationSupplier));
            install(new ElementsWebServiceComponentModule(ClusterMode.worker, List.of(ElementsWebServiceComponent.values())));

            bind(ElementsWebServices.class).asEagerSingleton();
            bindListener(ClusterWorkerExternalFullGraphIntegrationTest::isElementsWebServices, new ProvisionListener() {
                @Override
                public <T> void onProvision(final ProvisionInvocation<T> provision) {
                    ((ElementsWebServices) provision.provision()).start();
                }
            });

        }

    }

    /**
     * The external node's graph: identical module composition to {@code ElementsMain} with the
     * default {@code --mode external}. Shares the worker's MongoDB (production nodes share one
     * database); discovery is the static host list pointing at the worker's cluster endpoint; the
     * minted session is the peer credential sent on every dial.
     */
    private static class ExternalGraphModule extends AbstractModule {

        private final String sessionSecret;

        ExternalGraphModule(final String sessionSecret) {
            this.sessionSecret = sessionSecret;
        }

        @Override
        protected void configure() {

            // Same Mongo as the worker (production nodes share one database); honors
            // ELEMENTS_TEST_MONGO_URI exactly like the worker graph above.
            final var externalMongoUri = System.getenv("ELEMENTS_TEST_MONGO_URI");
            final var mongoUri = (externalMongoUri != null && !externalMongoUri.isBlank())
                    ? externalMongoUri
                    : format("mongodb://127.0.0.1:%d/?socketTimeoutMS=30000", MONGO_PORT);

            final var configurationSupplier = new DefaultConfigurationSupplier() {
                @Override
                public Properties get() {
                    final var properties = super.get();
                    properties.put(HTTP_PORT, String.valueOf(EXTERNAL_PORT));
                    properties.put(TEST_API_ROOT, format("http://localhost:%d/api/rest", EXTERNAL_PORT));
                    properties.put(MONGO_CLIENT_URI, mongoUri);
                    properties.put("dev.getelements.elements.container.poll.interval.seconds", "1");
                    properties.put(CLIENT_DISCOVERY_TYPE, "static");
                    properties.put(CLIENT_DISCOVERY_STATIC_HOSTS,
                            format("ws://localhost:%d%s", WORKER_PORT, Constants.ENDPOINT_PATH));
                    properties.put(Constants.AUTH_SESSION_SECRET, sessionSecret);
                    return properties;
                }
            };

            install(new TestVersionServiceModule());
            install(new JettySdkElementModule());

            install(new JettyServerModule());
            install(new ElementsCoreModule(ClusterMode.external, configurationSupplier));
            install(new ElementsWebServiceComponentModule(ClusterMode.external, List.of(ElementsWebServiceComponent.values())));

            bind(ElementsWebServices.class).asEagerSingleton();
            bindListener(ClusterWorkerExternalFullGraphIntegrationTest::isElementsWebServices, new ProvisionListener() {
                @Override
                public <T> void onProvision(final ProvisionInvocation<T> provision) {
                    ((ElementsWebServices) provision.provision()).start();
                }
            });

        }

    }

    private static boolean isElementsWebServices(final Binding<?> binding) {
        return ElementsWebServices.class.isAssignableFrom(binding.getKey().getTypeLiteral().getRawType());
    }

}
