package dev.getelements.elements.cluster.client;

import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;

/**
 * Regression coverage for the health-check failure the jetty-ws-test CI run exposed: the
 * discovery service is injected directly by the health service (its discovery status check
 * calls {@code getKnownHosts()}), but nothing starts the JNDI feed until the registry is first
 * provisioned — an unstarted feed used to throw {@code IllegalStateException("Not running.")},
 * which made the whole instance report 503 unhealthy on every health probe before the first
 * invocation. An unstarted feed knows no hosts.
 */
public class JndiSrvInstanceDiscoveryServiceTest {

    @Test
    public void knownHostsBeforeStartIsEmpty() {
        final var service = new JndiSrvInstanceDiscoveryService("_elements._tcp.internal", "");
        assertEquals(service.getKnownHosts().size(), 0, "An unstarted feed must know no hosts.");
    }

}
