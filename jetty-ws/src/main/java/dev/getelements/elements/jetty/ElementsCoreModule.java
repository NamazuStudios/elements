package dev.getelements.elements.jetty;

import com.google.inject.AbstractModule;
import com.google.inject.name.Names;

import dev.getelements.elements.cdnserve.guice.FileSystemCdnGitLoaderModule;
import dev.getelements.elements.config.DefaultConfigurationSupplier;
import dev.getelements.elements.config.FacebookBuiltinPermissionsSupplier;
import dev.getelements.elements.dao.mongo.guice.MongoDaoElementModule;
import dev.getelements.elements.guice.ConfigurationModule;
import dev.getelements.elements.guice.FacebookBuiltinPermissionsModule;
import dev.getelements.elements.sdk.mongo.guice.MongoSdkElementModule;
import dev.getelements.elements.service.guice.MetaIapReceiptInvokerModule;
import dev.getelements.elements.service.guice.ServicesElementModule;
import dev.getelements.elements.common.jersey.guice.JerseyHttpClientModule;
import dev.getelements.elements.cluster.client.guice.ClusterClientGuiceModule;
import dev.getelements.elements.cluster.server.guice.ClusterServerGuiceModule;
import dev.getelements.elements.jetty.security.ClusterHandshakeAuthenticationFilter;
import dev.getelements.elements.sdk.ElementRegistry;
import dev.getelements.elements.sdk.cluster.id.InstanceId;
import dev.getelements.elements.sdk.guice.RootElementRegistryModule;
import dev.getelements.elements.sdk.model.annotation.FacebookPermission;
import dev.getelements.elements.service.guice.AppleIapReceiptInvokerModule;
import dev.getelements.elements.service.guice.SteamIapReceiptInvokerModule;
import ru.vyarus.guice.validator.ValidationModule;

import java.util.List;
import java.util.Properties;
import java.util.function.Supplier;

public class ElementsCoreModule extends AbstractModule {

    private final Supplier<Properties> configurationSupplier;

    private final Supplier<List<FacebookPermission>> facebookPermissionSupplier;

    private final ClusterMode clusterMode;

    public ElementsCoreModule() {
        this(ClusterMode.external);
    }

    public ElementsCoreModule(final ClusterMode clusterMode) {
        this(clusterMode, new DefaultConfigurationSupplier());
    }

    public ElementsCoreModule(final Supplier<Properties> propertiesSupplier) {
        this(ClusterMode.external, propertiesSupplier);
    }

    public ElementsCoreModule(final ClusterMode clusterMode,
                              final Supplier<Properties> propertiesSupplier) {
        this(clusterMode, propertiesSupplier, new FacebookBuiltinPermissionsSupplier());
    }

    public ElementsCoreModule(final Supplier<Properties> configurationSupplier,
                              final Supplier<List<FacebookPermission>> facebookPermissionSupplier) {
        this(ClusterMode.external, configurationSupplier, facebookPermissionSupplier);
    }

    public ElementsCoreModule(final ClusterMode clusterMode,
                              final Supplier<Properties> configurationSupplier,
                              final Supplier<List<FacebookPermission>> facebookPermissionSupplier) {
        this.clusterMode = clusterMode;
        this.configurationSupplier = configurationSupplier;
        this.facebookPermissionSupplier = facebookPermissionSupplier;
    }

    @Override
    protected void configure() {
        // Modules required for core web services
        install(new RootElementRegistryModule());
        install(configurationSupplier instanceof DefaultConfigurationSupplier dcs
                ? new ConfigurationModule(dcs::get, dcs::getExplicitProperties)
                : new ConfigurationModule(configurationSupplier));
        install(new FacebookBuiltinPermissionsModule(facebookPermissionSupplier));
        install(new MongoSdkElementModule());
        install(new MongoDaoElementModule());
        install(new ServicesElementModule());
        install(new ValidationModule());
        install(new AppleIapReceiptInvokerModule());
        install(new MetaIapReceiptInvokerModule());
        install(new SteamIapReceiptInvokerModule());
        install(new JerseyHttpClientModule());
        install(new FileSystemCdnGitLoaderModule());

        // Cluster fabric (issue #10, Phase 3): every node is a cluster client — an instance id
        // (routing identity), discovery, the remote-invoker registry, and the codec pair. Worker
        // nodes additionally bind the invocation dispatcher, metadata service, and endpoint config.
        final var configurationProvider = (com.google.inject.Provider<Properties>) configurationSupplier::get;

        bind(InstanceId.class).toInstance(InstanceId.randomInstanceId());

        install(new ClusterClientGuiceModule(configurationProvider));
        bind(ClusterMode.class).toInstance(clusterMode);

        if (clusterMode == ClusterMode.worker) {
            install(new ClusterServerGuiceModule());
            install(new ClusterServeModule());
            bindClusterAuthentication();
        }

    }

    /**
     * Binds the handshake authentication dependencies (machine-token audience; session and
     * machine-token services come from {@code ServicesElementModule}).
     */
    private void bindClusterAuthentication() {
        final var audience = configurationSupplier.get().getProperty(
                ClusterHandshakeAuthenticationFilter.MACHINE_TOKEN_AUDIENCE, "elements-cluster");
        bind(String.class)
                .annotatedWith(Names.named(ClusterHandshakeAuthenticationFilter.MACHINE_TOKEN_AUDIENCE))
                .toInstance(audience);
    }

}
