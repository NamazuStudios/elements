package dev.getelements.elements.service;

import dev.getelements.elements.sdk.transact.JournalTransactionalResourceServicePersistenceModule;
import dev.getelements.elements.sdk.transact.unixfs.guice.UnixFSTransactionalPersistenceContextModule;

/**
 * Service-layer integration tests backed by the UnixFS transactional persistence environment: the
 * base module graph plus the journal/unixfs persistence modules. (The rt-era embedded worker
 * harness this module previously drove was removed with the rt-* modules.)
 */
public class UnixFSIntegrationTestModule extends AbstractIntegrationTestModule {

    @Override
    protected void configure() {
        super.configure();
        install(new JournalTransactionalResourceServicePersistenceModule());
        install(new UnixFSTransactionalPersistenceContextModule()
                .withStorageRoot(tempStorageRoot())
                .withTransactionBufferSize(16)
                .withChecksumAlgorithm(dev.getelements.elements.sdk.transact.unixfs.UnixFSChecksumAlgorithm.ADLER_32));
    }



    /**
     * Creates (and registers shutdown deletion for) the UnixFS storage root.
     */
    private java.nio.file.Path tempStorageRoot() {
        try {
            final var path = java.nio.file.Files.createTempDirectory("unixfs-integration-test");
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try (var paths = java.nio.file.Files.walk(path)) {
                    paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
                } catch (java.io.IOException ignored) {}
            }));
            return path;
        } catch (final java.io.IOException ex) {
            throw new IllegalStateException("Failed to create UnixFS storage root.", ex);
        }
    }

}
