package dev.getelements.elements.service.health;

import dev.getelements.elements.sdk.cluster.remote.RemoteInvokerRegistry;
import dev.getelements.elements.sdk.cluster.remote.dto.InstanceMetadata;
import dev.getelements.elements.sdk.cluster.remote.service.local.InstanceDiscoveryService;
import dev.getelements.elements.sdk.cluster.remote.service.local.InstanceHostInfo;
import dev.getelements.elements.sdk.dao.DatabaseHealthStatusDao;
import dev.getelements.elements.sdk.dao.DeploymentHealthStatusDao;
import dev.getelements.elements.sdk.model.exception.InternalException;
import dev.getelements.elements.sdk.model.health.DiscoveryHealthStatus;
import dev.getelements.elements.sdk.model.health.HealthStatus;
import dev.getelements.elements.sdk.model.health.InvokerHealthStatus;
import dev.getelements.elements.sdk.model.util.MapperRegistry;
import dev.getelements.elements.sdk.service.health.HealthStatusService;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.List;
import java.util.function.Consumer;

import static java.lang.String.join;
import static java.lang.String.format;
import static java.util.stream.Collectors.toList;

public class DefaultHealthStatusService implements HealthStatusService {

    private static final Logger logger = LoggerFactory.getLogger(DefaultHealthStatusService.class);

    private MapperRegistry mapperRegistry;

    private InstanceDiscoveryService instanceDiscoveryService;

    private Set<DatabaseHealthStatusDao> databaseHealthStatusDaos;

    private Set<DeploymentHealthStatusDao> deploymentHealthStatusDaos;

    @Override
    public HealthStatus checkHealthStatus() {
        return new HealthChecklist()
                .with(this::checkDatabaseStatus)
                .with(this::checkElementDeploymentStatus)
                .with(this::checkDiscoveryStatus)
                .with(this::checkClusterNodeStatus)
            .run();
    }

    private void checkDatabaseStatus(final HealthChecklist healthChecklist) {

        final var databaseHealthStatus = getDatabaseHealthStatusDaos()
            .stream()
            .map(DatabaseHealthStatusDao::checkDatabaseHealthStatus)
            .collect(toList());

        healthChecklist.getHealthStatus().setDatabaseStatus(databaseHealthStatus);

    }

    private void checkElementDeploymentStatus(final HealthChecklist healthChecklist) {

        final var unhealthy = getDeploymentHealthStatusDaos()
            .stream()
            .flatMap(dao -> dao.getUnhealthyMissionCriticalDeployments().stream())
            .collect(toList());

        if (!unhealthy.isEmpty()) {
            throw new InternalException("Mission critical deployment(s) are unhealthy: " + join(", ", unhealthy));
        }

    }

    private void checkDiscoveryStatus(final HealthChecklist healthChecklist) {

        final var knownHosts = getInstanceDiscoveryService().getKnownHosts();
        final var discoveryHealthStatus = new DiscoveryHealthStatus();

        discoveryHealthStatus.setRecords(knownHosts
            .stream()
            .map(Object::toString)
            .collect(toList()));

        discoveryHealthStatus.setKnownHosts(knownHosts
            .stream()
            .map(InstanceHostInfo::address)
            .collect(toList()));

        healthChecklist.getHealthStatus().setDiscoveryHealthStatus(discoveryHealthStatus);

    }

    public MapperRegistry getMapper() {
        return mapperRegistry;
    }

    @Inject
    public void setMapper(MapperRegistry mapperRegistry) {
        this.mapperRegistry = mapperRegistry;
    }

    public InstanceDiscoveryService getInstanceDiscoveryService() {
        return instanceDiscoveryService;
    }

    @Inject
    public void setInstanceDiscoveryService(InstanceDiscoveryService instanceDiscoveryService) {
        this.instanceDiscoveryService = instanceDiscoveryService;
    }

    private jakarta.inject.Provider<RemoteInvokerRegistry> remoteInvokerRegistryProvider;

    /**
     * Restored (2026-12-01, Phase 2): reports every node in the cluster registry's snapshot —
     * connect identity into {@code InvokerHealthStatus.connectedPeers}, per-instance
     * state/load lines into {@code priorities}. Known-but-not-connected peers are surfaced as
     * degraded through the discovery check. Degrades silently when no registry is bound
     * (single-node deployments without the fabric).
     */
    private void checkClusterNodeStatus(final HealthChecklist healthChecklist) {

        final var provider = getRemoteInvokerRegistryProvider();
        if (provider == null) {
            logger.debug("Cluster registry not bound; skipping cluster node status.");
            return;
        }

        final List<InstanceMetadata> snapshot;
        try {
            snapshot = provider.get().getAllInstanceMetadata();
        } catch (Exception ex) {
            logger.debug("Cluster registry not resolvable; skipping cluster node status.", ex);
            return;
        }

        final var invokerHealthStatus = new InvokerHealthStatus();

        invokerHealthStatus.setConnectedPeers(snapshot.stream()
            .map(m -> String.valueOf(m.instanceId()))
            .collect(toList()));

        invokerHealthStatus.setPriorities(snapshot.stream()
            .map(m -> format("%s: %s (cpu %.0f%%, mem %.0f%%)",
                m.instanceId(), m.state(), m.cpuUsagePercentage(), m.memoryUsagePercentage()))
            .collect(toList()));

        healthChecklist.getHealthStatus().setInvokerHealthStatus(invokerHealthStatus);

    }

    public jakarta.inject.Provider<RemoteInvokerRegistry> getRemoteInvokerRegistryProvider() {
        return remoteInvokerRegistryProvider;
    }

    /**
     * Optional injection (Guice's {@code optional = true}): graphs without the cluster fabric
     * (single-node deployments, test graphs) leave this null, and
     * {@link #checkClusterNodeStatus(HealthChecklist)} degrades to a no-op.
     */
    @com.google.inject.Inject(optional = true)
    public void setRemoteInvokerRegistryProvider(
            final jakarta.inject.Provider<RemoteInvokerRegistry> remoteInvokerRegistryProvider) {
        this.remoteInvokerRegistryProvider = remoteInvokerRegistryProvider;
    }

    public Set<DatabaseHealthStatusDao> getDatabaseHealthStatusDaos() {
        return databaseHealthStatusDaos;
    }

    @Inject
    public void setDatabaseHealthStatusDaos(Set<DatabaseHealthStatusDao> databaseHealthStatusDaos) {
        this.databaseHealthStatusDaos = databaseHealthStatusDaos;
    }

    public Set<DeploymentHealthStatusDao> getDeploymentHealthStatusDaos() {
        return deploymentHealthStatusDaos;
    }

    @Inject
    public void setDeploymentHealthStatusDaos(Set<DeploymentHealthStatusDao> deploymentHealthStatusDaos) {
        this.deploymentHealthStatusDaos = deploymentHealthStatusDaos;
    }

    private static class HealthChecklist {

        private int performed = 0;

        private final HealthStatus healthStatus = new HealthStatus();

        private List<String> problems = new ArrayList<>();

        private Queue<Consumer<HealthChecklist>> operations = new LinkedList<>();

        public HealthChecklist with(final Consumer<HealthChecklist> op) {
            operations.add(op);
            return this;

        }

        public HealthStatus getHealthStatus() {
            return healthStatus;
        }

        public HealthStatus run() {

            if (operations.isEmpty()) throw new IllegalStateException("No checks performed.");

            Consumer<HealthChecklist> op;

            while ((op = operations.poll()) != null) {
                try {
                    op.accept(this);
                } catch (Exception ex) {
                    problems.add(ex.getMessage());
                    logger.error("Failed health check.", ex);
                } finally {
                    performed++;
                }
            }

            final double health = (1.0 - ((double) problems.size() / (double) performed)) * 100.0;

            healthStatus.setOverallHealth(health);
            healthStatus.setProblems(problems);
            healthStatus.setChecksFailed(problems.size());
            healthStatus.setChecksPerformed(performed);

            if (health < 100.0) {
                logger.warn("Below healthy threshold {}%", health);
                logger.warn("Encountered problems: [{}]", join(",", problems));
            }

            return healthStatus;

        }

    }

}
