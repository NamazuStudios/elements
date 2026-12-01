package dev.getelements.elements.service;

import com.google.inject.AbstractModule;
import com.google.inject.TypeLiteral;
import dev.getelements.elements.config.DefaultConfigurationSupplier;
import dev.getelements.elements.config.FacebookBuiltinPermissionsSupplier;
import dev.getelements.elements.dao.mongo.guice.MongoDaoModule;
import dev.getelements.elements.dao.mongo.guice.MongoGridFSLargeObjectBucketModule;
import dev.getelements.elements.dao.mongo.guice.PreDatastoreMigrationModule;
import dev.getelements.elements.dao.mongo.provider.MongoAtomicReferenceDataStoreProvider;
import dev.getelements.elements.dao.mongo.provider.MorphiaConfigProvider;
import dev.getelements.elements.sdk.mongo.test.DockerMongoTestInstance;
import dev.getelements.elements.sdk.mongo.test.MongoTestInstance;
import dev.getelements.elements.guice.ConfigurationModule;
import dev.getelements.elements.guice.FacebookBuiltinPermissionsModule;
import dev.getelements.elements.common.jersey.guice.JerseyHttpClientModule;
import dev.getelements.elements.sdk.guice.RootElementRegistryModule;
import dev.getelements.elements.sdk.mongo.guice.MongoSdkModule;
import dev.getelements.elements.service.guice.AppleIapReceiptInvokerModule;
import dev.getelements.elements.service.guice.MetaIapReceiptInvokerModule;
import dev.getelements.elements.service.guice.SteamIapReceiptInvokerModule;
import dev.morphia.Datastore;
import dev.morphia.config.MorphiaConfig;
import ru.vyarus.guice.validator.ValidationModule;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static dev.getelements.elements.sdk.model.blockchain.BlockchainNetwork.FLOW;
import static dev.getelements.elements.sdk.model.blockchain.BlockchainNetwork.FLOW_TEST;
import static dev.getelements.elements.sdk.mongo.MongoConfigurationService.MONGO_CLIENT_URI;
import static java.lang.Runtime.getRuntime;
import static java.lang.String.format;

/**
 * Builds the Guice graph for service-layer integration tests: a throwaway MongoDB (Docker), the
 * DAO/service modules, and the blockchain-network test configuration. Subclasses may add modules
 * (e.g. the UnixFS transactional persistence environment) by overriding {@link #configure()} and
 * calling {@code super.configure()}.
 */
public abstract class AbstractIntegrationTestModule extends AbstractModule {

    private static final AtomicInteger testMongoPort = new AtomicInteger(45100);

    @Override
    protected void configure() {

        final int mongoPort = testMongoPort.getAndIncrement();

        // Start MongoDB before building the injector so that eager singletons
        // (e.g. AtomicReference<Datastore>) can connect immediately.
        final var mongoTestInstance = new DockerMongoTestInstance(mongoPort);
        mongoTestInstance.start();
        getRuntime().addShutdownHook(new Thread(mongoTestInstance::close));
        bind(MongoTestInstance.class).toInstance(mongoTestInstance);

        final var defaultConfigurationSupplier = new DefaultConfigurationSupplier();

        install(new ConfigurationModule(() -> {
            final var properties = defaultConfigurationSupplier.get();
            properties.put(MONGO_CLIENT_URI, format("mongodb://127.0.0.1:%d/?socketTimeoutMS=30000", mongoPort));
            properties.put(FLOW.urlsName(), "grpc://localhost:3569");
            properties.put(FLOW_TEST.urlsName(), "grpc://localhost:3569");
            return properties;
        }));

        bind(MorphiaConfig.class)
                .toProvider(MorphiaConfigProvider.class);
        bind(new TypeLiteral<AtomicReference<Datastore>>(){})
                .toProvider(MongoAtomicReferenceDataStoreProvider.class)
                .asEagerSingleton();
        install(new PreDatastoreMigrationModule());
        install(new MongoDaoModule());

        install(new RootElementRegistryModule());

        // Cluster block: absent pending the Phase-3 rebuild on the new cluster modules
        // (see docs/CLUSTER-FABRIC-DESIGN.md).

        install(new JerseyHttpClientModule());
        install(new MongoSdkModule());
        install(new MongoGridFSLargeObjectBucketModule());
        install(new ValidationModule());
        install(new AppleIapReceiptInvokerModule());
        install(new MetaIapReceiptInvokerModule());
        install(new SteamIapReceiptInvokerModule());
        install(new FacebookBuiltinPermissionsModule(new FacebookBuiltinPermissionsSupplier()));

        install(new TestServicesModule());

        // The health service's discovery check requires an InstanceDiscoveryService. Test graphs
        // don't participate in cluster discovery — bind an empty static feed.
        bind(dev.getelements.elements.sdk.cluster.remote.service.local.InstanceDiscoveryService.class)
                .toInstance(new dev.getelements.elements.cluster.client.StaticInstanceDiscoveryService(
                        java.util.List.of()));

    }

}
