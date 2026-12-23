package dev.getelements.elements.cluster.client;

import dev.getelements.elements.sdk.cluster.remote.service.local.InstanceHostInfo;

import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import java.util.Objects;
import java.util.SortedSet;
import java.util.TreeSet;

import static java.lang.String.format;

/**
 * An {@link InstanceHostInfo} parsed from a single DNS SRV record, ordered by target, port, priority, and weight.
 */
public class JndiInstanceHostInfo implements InstanceHostInfo, Comparable<JndiInstanceHostInfo> {

    private final int priority;

    private final int weight;

    private final int port;

    private final String target;

    private final String connectAddress;

    public JndiInstanceHostInfo(final String scheme, final String record) {
        this(scheme, record, DEFAULT_ENDPOINT_PATH);
    }

    public JndiInstanceHostInfo(final String scheme, final String record, final String endpointPath) {

        final var attrs = record.split("\\s+");
        if (attrs.length != 4) throw new IllegalArgumentException("Invalid SRV Record:" + record);

        priority = Integer.parseInt(attrs[0]);
        weight = Integer.parseInt(attrs[1]);
        port = Integer.parseInt(attrs[2]);
        target = attrs[3];

        final var host = target.endsWith(".") ? target.substring(0, target.length() - 1) : target;
        final var normalizedPath = endpointPath.startsWith("/") ? endpointPath : "/" + endpointPath;

        connectAddress = format("%s://%s:%s%s",
            scheme,
            host,
            port,
            normalizedPath);

    }

    /**
     * The fabric's endpoint path appended to every discovered address (resolved 2026-11-30:
     * {@code /cluster/v1}).
     */
    public static final String DEFAULT_ENDPOINT_PATH = dev.getelements.elements.cluster.common.Constants.ENDPOINT_PATH;

    @Override
    public String toString() {
        return format("SRV (JNDI) Record %s:%d %d %d", target, port, priority, weight);
    }

    @Override
    public String address() {
        return connectAddress;
    }

    @Override
    public int compareTo(final JndiInstanceHostInfo o) {
        return !target.equals(o.target) ? target.compareTo(o.target) :
               port != o.port           ? port - o.port              :
               priority != o.priority   ? priority - o.priority
                                        : weight - o.weight;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        JndiInstanceHostInfo that = (JndiInstanceHostInfo) o;
        return Objects.equals(address(), that.address());
    }

    @Override
    public int hashCode() {
        return Objects.hash(address());
    }

    public static SortedSet<JndiInstanceHostInfo> parse(final String protocol, final Attribute attribute) {
        try {

            final var enumeration = attribute.getAll();

            try {

                final SortedSet<JndiInstanceHostInfo> result = new TreeSet<>();

                while (enumeration.hasMore()) {
                    final var record = enumeration.next().toString();
                    result.add(new JndiInstanceHostInfo(protocol, record));
                }

                return result;

            } finally {
                enumeration.close();
            }

        } catch (NamingException ex) {
            throw new IllegalArgumentException(ex);
        }
    }

}
