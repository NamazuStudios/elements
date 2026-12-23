package dev.getelements.elements.cluster.client.guice;

import com.google.inject.Guice;
import com.google.inject.Provider;
import dev.getelements.elements.cluster.client.JndiSrvInstanceDiscoveryService;
import dev.getelements.elements.cluster.client.StaticInstanceDiscoveryService;
import dev.getelements.elements.guice.ConfigurationModule;
import dev.getelements.elements.sdk.cluster.remote.RemoteElementRegistry;
import dev.getelements.elements.sdk.cluster.remote.RemoteInvokerRegistry;
import dev.getelements.elements.sdk.cluster.remote.service.local.InstanceDiscoveryService;
import dev.getelements.elements.sdk.util.io.PayloadReader;
import dev.getelements.elements.sdk.util.io.PayloadWriter;
import org.testng.annotations.Test;

import java.util.Properties;
import java.util.function.Supplier;

import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

/**
 * Regression coverage for the CI failure where this module bound the cluster configuration keys
 * as {@code @Named} Strings itself: {@code AppServeModuleDefaults} puts the {@code cluster.srv.*}
 * keys into the default properties, {@code ConfigurationModule.bindProperties()} then binds the
 * same keys, and Guice 7 treats a private module re-binding a parent-bound key as a fatal
 * {@code BindingAlreadySet} at injector-creation time — which broke every full graph, in both
 * launch modes. The module now reads its configuration directly instead of binding the keys;
 * these tests pin that the module composes with {@code ConfigurationModule} when the cluster
 * keys are present in the properties.
 */
public class ClusterClientGuiceModuleWiringTest {

    private static Properties clusterKeyProperties() {
        final var properties = new Properties();
        properties.setProperty("dev.getelements.elements.cluster.srv.query", "_elements._tcp.internal");
        properties.setProperty("dev.getelements.elements.cluster.srv.servers", "");
        properties.setProperty("dev.getelements.elements.cluster.discovery.type", "jndi");
        return properties;
    }

    @Test
    public void installsAlongsideConfigurationModuleWithClusterKeysBound() {

        final var properties = clusterKeyProperties();
        final var injector = Guice.createInjector(
                new ConfigurationModule((Supplier<Properties>) () -> properties),
                new ClusterClientGuiceModule((Provider<Properties>) () -> properties));

        assertTrue(injector.getInstance(InstanceDiscoveryService.class) instanceof JndiSrvInstanceDiscoveryService,
                "Default discovery type must remain jndi.");

        assertNotNull(injector.getInstance(RemoteInvokerRegistry.class));
        assertNotNull(injector.getInstance(RemoteElementRegistry.class),
                "The remote-element registry must be bound on top of the invoker registry.");
        assertNotNull(injector.getInstance(PayloadReader.class));
        assertNotNull(injector.getInstance(PayloadWriter.class));

    }

    @Test
    public void staticDiscoveryHonoursConfiguration() {

        final var properties = new Properties();
        properties.setProperty("dev.getelements.elements.cluster.discovery.type", "static");
        properties.setProperty("dev.getelements.elements.cluster.discovery.static.hosts",
                "ws://localhost:1/cluster/v1, ws://localhost:2/cluster/v1");

        final var injector = Guice.createInjector(
                new ConfigurationModule((Supplier<Properties>) () -> properties),
                new ClusterClientGuiceModule((Provider<Properties>) () -> properties));

        assertTrue(injector.getInstance(InstanceDiscoveryService.class) instanceof StaticInstanceDiscoveryService,
                "discovery.type=static must select the static discovery service.");

    }

}
