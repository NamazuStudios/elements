package dev.getelements.elements.jetty;

/**
 * The cluster fabric's launch mode, selected by the {@code --mode} flag on {@code ElementsMain}.
 *
 * <ul>
 *     <li>{@link #external} (default) — today's behavior unchanged, plus the node is a real
 *     cluster <em>client</em>: it dials peers, resolves remote proxies, and participates in
 *     discovery, but does not serve the cluster endpoint.</li>
 *     <li>{@link #worker} — everything external does, plus the node serves
 *     {@code /cluster/v1} (with mandatory handshake authentication) and thereby hosts remote
 *     invocations of its elements.</li>
 * </ul>
 */
public enum ClusterMode {

    /**
     * Default: today's behavior unchanged, plus the cluster client bindings.
     */
    external,

    /**
     * Also serves the cluster endpoint at {@code /cluster/v1}.
     */
    worker

}
