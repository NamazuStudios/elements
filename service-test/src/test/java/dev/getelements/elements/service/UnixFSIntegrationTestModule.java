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
        install(new UnixFSTransactionalPersistenceContextModule());
    }

}
