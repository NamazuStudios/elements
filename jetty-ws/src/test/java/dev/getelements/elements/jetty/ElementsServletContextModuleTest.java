package dev.getelements.elements.jetty;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.servlet.GuiceFilter;
import dev.getelements.elements.deployment.jetty.loader.HttpPathRegistry;
import dev.getelements.elements.servlet.HttpContextRoot;
import org.eclipse.jetty.server.Handler;
import org.testng.annotations.Test;

import static com.google.inject.name.Names.named;
import static dev.getelements.elements.sdk.model.Constants.HTTP_PATH_PREFIX;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

/**
 * Regression coverage for the dual-mode servlet-context wiring: the cluster handler is bound by
 * {@link ClusterServeModule}, which is installed in {@link ClusterMode#worker} mode only. Guice
 * resolves {@code getProvider()} lookups when the injector is created, so an unconditional lookup
 * of the cluster handler key makes every external-mode graph -- the default {@code --mode external}
 * launch, the local element builder, and the integration-test fixtures -- fail to build its
 * injector with a missing-binding error.
 */
public class ElementsServletContextModuleTest {

    /**
     * Minimal bindings for the module's non-Jetty requirements. The handler sequences and the main
     * handler are bound by the module under test itself.
     */
    public static class StubServerBindings extends AbstractModule {

        @Override
        protected void configure() {
            bind(GuiceFilter.class).toInstance(new GuiceFilter());
            bind(HttpPathRegistry.class).toInstance(new HttpPathRegistry());
            bind(String.class).annotatedWith(named(HTTP_PATH_PREFIX)).toInstance("");
            bind(HttpContextRoot.class).toInstance(new HttpContextRoot());
        }

    }

    @Test
    public void externalModeCreatesTheInjector() {
        final Injector injector = Guice.createInjector(
                new StubServerBindings(),
                new ElementsServletContextModule(ClusterMode.external));

        final var handlers = injector.getInstance(Handler.class);
        assertTrue(handlers instanceof Handler.Sequence, "Expected a handler sequence.");

        final var sequence = (Handler.Sequence) handlers;
        assertEquals(sequence.getHandlers().size(), 4,
                "External mode must not attach a cluster handler.");
    }

    @Test
    public void defaultConstructorIsExternalMode() {
        final Injector injector = Guice.createInjector(
                new StubServerBindings(),
                new ElementsServletContextModule());

        final var sequence = (Handler.Sequence) injector.getInstance(Handler.class);
        assertEquals(sequence.getHandlers().size(), 4,
                "The default mode must match ElementsMain's --mode default (external).");
    }

    @Test
    public void workerModeAttachesTheClusterHandler() {
        final var clusterHandler = new Handler.Sequence();

        final Injector injector = Guice.createInjector(
                new StubServerBindings(),
                new AbstractModule() {
                    @Override
                    protected void configure() {
                        bind(Handler.class)
                                .annotatedWith(named(ClusterServeModule.CLUSTER_HANDLER))
                                .toInstance(clusterHandler);
                    }
                },
                new ElementsServletContextModule(ClusterMode.worker));

        final var sequence = (Handler.Sequence) injector.getInstance(Handler.class);
        assertEquals(sequence.getHandlers().size(), 5,
                "Worker mode must attach the cluster handler.");
        assertTrue(sequence.getHandlers().contains(clusterHandler),
                "The cluster handler must be attached in worker mode.");
    }

}
