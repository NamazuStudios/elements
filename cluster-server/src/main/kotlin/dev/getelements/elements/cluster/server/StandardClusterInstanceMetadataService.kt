package dev.getelements.elements.cluster.server

import dev.getelements.elements.cluster.common.dto.InstanceMetadataEnvelope
import dev.getelements.elements.sdk.ElementRegistry
import dev.getelements.elements.sdk.Event
import dev.getelements.elements.sdk.cluster.id.InstanceId
import dev.getelements.elements.sdk.cluster.id.DeploymentId
import dev.getelements.elements.sdk.cluster.remote.dto.InstanceMetadata
import dev.getelements.elements.sdk.deployment.ElementRuntimeService
import jakarta.websocket.Session
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory
import java.util.Set
import java.util.concurrent.CopyOnWriteArraySet
import java.util.function.Consumer

/**
 * Computes this instance's [InstanceMetadata] and pushes [InstanceMetadataEnvelope]s to every
 * connected peer session — on attach (session open) and on every change.
 *
 * The load signal follows the pre-3.0 `SimpleLoadMonitorService` precedent: the operating system's
 * load average feeds `quality` (0..1, higher = more loaded), while CPU/memory percentages come
 * from the JVM's OS bean. The capacity state is derived from thresholds:
 *
 * | Condition                                     | State                 |
 * |-----------------------------------------------|-----------------------|
 * | load < 0.75 and memory < 85%                  | [InstanceMetadata.InstanceState.ACCEPTING] |
 * | load < 0.90 and memory < 95%                  | [InstanceMetadata.InstanceState.NEAR_CAPACITY] |
 * | otherwise                                     | [InstanceMetadata.InstanceState.NOT_ACCEPTING_JOBS] |
 *
 * Hosted deployments are tracked by explicitly subscribing to the root registry's
 * [ElementRuntimeService.RUNTIME_LOADED]/[ElementRuntimeService.RUNTIME_UNLOADED] events —
 * verified empirically that `@ElementEventConsumer` scanning does not reach plain classes, so
 * explicit subscription is the only wiring.
 */
class StandardClusterInstanceMetadataService @JvmOverloads constructor(
    private val instanceId: InstanceId,
    private val elementRegistry: ElementRegistry,
    private val nearCapacityQuality: Double = 0.75,
    private val notAcceptingQuality: Double = 0.90,
    private val nearCapacityMemoryPercent: Double = 85.0,
    private val notAcceptingMemoryPercent: Double = 95.0
) : AutoCloseable {

    companion object {
        val logger: Logger = LoggerFactory.getLogger(StandardClusterInstanceMetadataService::class.java)
    }

    private val sessions = CopyOnWriteArraySet<Session>()

    private val hostedDeployments: MutableSet<DeploymentId> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    @Volatile
    private var lastMetadata: InstanceMetadata = InstanceMetadata.DEFAULT

    private val runtimeEventSubscription = elementRegistry.onEvent { event -> onRuntimeEvent(event) }

    /**
     * Registers a peer session, pushing the current metadata immediately.
     */
    fun attach(session: Session) {
        sessions.add(session)
        push(session)
    }

    /**
     * Removes a peer session.
     */
    fun detach(session: Session) {
        sessions.remove(session)
    }

    /**
     * Recomputes this instance's metadata and pushes it to every connected session if changed.
     */
    fun refresh() {

        val osBean = ManagementFactory.getOperatingSystemMXBean()
        val memoryBean = ManagementFactory.getMemoryMXBean()

        val cpuPercent = when (osBean) {
            is com.sun.management.OperatingSystemMXBean -> osBean.cpuLoad * 100.0
            else -> -1.0
        }

        val used = memoryBean.heapMemoryUsage.used.toDouble()
        val max = memoryBean.heapMemoryUsage.max.toDouble().takeIf { it > 0 } ?: used
        val memoryPercent = if (max > 0) used / max * 100.0 else -1.0

        val loadAverage = osBean.systemLoadAverage.takeIf { it >= 0 } ?: 0.0
        val cores = osBean.availableProcessors.coerceAtLeast(1)
        val quality = (loadAverage / cores).coerceIn(0.0, 1.0)

        val state = when {
            cpuPercent < 0 || memoryPercent < 0 -> InstanceMetadata.InstanceState.ACCEPTING
            quality >= notAcceptingQuality || memoryPercent >= notAcceptingMemoryPercent ->
                InstanceMetadata.InstanceState.NOT_ACCEPTING_JOBS
            quality >= nearCapacityQuality || memoryPercent >= nearCapacityMemoryPercent ->
                InstanceMetadata.InstanceState.NEAR_CAPACITY
            else -> InstanceMetadata.InstanceState.ACCEPTING
        }

        val metadata = InstanceMetadata(
            instanceId,
            quality,
            cpuPercent,
            memoryPercent,
            state,
            Set.copyOf(hostedDeployments)
        )

        val previous = lastMetadata
        lastMetadata = metadata

        if (previous != metadata) {
            logger.debug("Instance metadata changed: {}", metadata)
            sessions.forEach { push(it) }
        }

    }

    /**
     * Pushes the current metadata to one session (the {@code METADATA_REQUEST} answer path).
     */
    fun pushTo(session: Session) = push(session)

    private fun push(session: Session) {
        try {
            session.asyncRemote.sendObject(InstanceMetadataEnvelope(lastMetadata))
        } catch (ex: Exception) {
            logger.debug("Failed to push metadata to session {}", session.id, ex)
        }
    }

    private fun onRuntimeEvent(event: Event) {
        when (event.eventName) {
            ElementRuntimeService.RUNTIME_LOADED -> {
                val record = event.eventArguments.firstOrNull() as? ElementRuntimeService.RuntimeRecord
                if (record != null) {
                    hostedDeployments.add(DeploymentId.forUniqueName(record.deployment().id()))
                    refresh()
                }
            }
            ElementRuntimeService.RUNTIME_UNLOADED -> {
                val deploymentId = event.eventArguments.firstOrNull() as? String
                if (deploymentId != null) {
                    hostedDeployments.remove(DeploymentId.forUniqueName(deploymentId))
                    refresh()
                }
            }
        }
    }

    override fun close() {
        runtimeEventSubscription.unsubscribe()
        sessions.clear()
    }

}
