package dev.getelements.elements.jetty;

import com.google.inject.AbstractModule;
import com.google.inject.PrivateModule;
import dev.getelements.elements.cdnserve.guice.FileSystemCdnGitLoaderModule;
import dev.getelements.elements.cluster.common.kryo.KryoInstance;
import dev.getelements.elements.cluster.common.kryo.KryoPayloadReader;
import dev.getelements.elements.cluster.common.kryo.KryoPayloadWriter;
import dev.getelements.elements.config.DefaultConfigurationSupplier;
import dev.getelements.elements.config.FacebookBuiltinPermissionsSupplier;
import dev.getelements.elements.dao.mongo.guice.MongoDaoElementModule;
import dev.getelements.elements.guice.ConfigurationModule;
import dev.getelements.elements.guice.FacebookBuiltinPermissionsModule;
import dev.getelements.elements.sdk.mongo.guice.MongoSdkElementModule;
import dev.getelements.elements.sdk.util.io.PayloadReader;
import dev.getelements.elements.sdk.util.io.PayloadWriter;
import dev.getelements.elements.service.guice.MetaIapReceiptInvokerModule;
import dev.getelements.elements.service.guice.ServicesElementModule;
import dev.getelements.elements.common.jersey.guice.JerseyHttpClientModule;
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

    public ElementsCoreModule() {
        this(new DefaultConfigurationSupplier());
    }

    public ElementsCoreModule(final Supplier<Properties> propertiesSupplier) {
        this(propertiesSupplier, new FacebookBuiltinPermissionsSupplier());
    }

    public ElementsCoreModule(final Supplier<Properties> configurationSupplier,
                              final Supplier<List<FacebookPermission>> facebookPermissionSupplier) {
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

        // Cluster codec: the Kryo payload reader/writer used by the cluster fabric's
        // WebSocket transport. Connection and dispatch bindings arrive with the Phase-3
        // rebuild (see docs/CLUSTER-FABRIC-DESIGN.md).
        install(new KryoPayloadCodecModule());

    }

    /**
     * Provides the fabric's codec pair from {@link KryoInstance}. Replaces the deleted
     * {@code rt-kryo-guice} module's {@code KryoPayloadReaderWriterModule}.
     */
    public static class KryoPayloadCodecModule extends PrivateModule {
        @Override
        protected void configure() {
            bind(PayloadReader.class).to(KryoPayloadReader.class);
            bind(PayloadWriter.class).to(KryoPayloadWriter.class);
            expose(PayloadReader.class);
            expose(PayloadWriter.class);
        }
    }

}
