package dev.getelements.elements.jetty.security;

import dev.getelements.elements.sdk.model.exception.InvalidDataException;
import dev.getelements.elements.sdk.model.exception.UnauthorizedException;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;

/**
 * Gates the cluster fabric's WebSocket surface at the <em>handler</em> level: every request
 * routed to the cluster context must carry valid handshake credentials, or it is rejected with
 * HTTP 401 before the upgrade is ever attempted.
 *
 * <p>Jetty 12 leaves no other correct place for this check:
 * {@code WebSocketUpgradeFilter.ensureFilter()} — installed by the websocket servlet-container
 * initializer — <strong>prepends</strong> itself to the front of the filter chain, so a
 * servlet-level authentication filter registered on the endpoint path is always bypassed by the
 * upgrade. A {@link Handler.Wrapper} in front of the cluster {@code ServletContextHandler} runs
 * before all servlet machinery, which restores the designed behavior: reject the uncredentialed
 * handshake with 401, and never accept the socket.</p>
 */
public class ClusterHandshakeAuthenticationHandler extends Handler.Wrapper {

    private final ClusterHandshakeAuthenticator authenticator;

    public ClusterHandshakeAuthenticationHandler(final ClusterHandshakeAuthenticator authenticator) {
        this.authenticator = authenticator;
    }

    @Override
    public boolean handle(final Request request, final Response response, final org.eclipse.jetty.util.Callback callback)
            throws Exception {

        try {
            authenticator.authenticate(name -> request.getHeaders().get(name));
        } catch (final UnauthorizedException | InvalidDataException ex) {
            // Both credential-shaped failures — an UnauthorizedException (bad/expired session or
            // token) and the InvalidDataException family the real session validation throws for a
            // malformed secret (BadSessionSecretException) — mean "these credentials do not get
            // you in" and must reject with 401, never 500. Anything else (a genuine
            // infrastructure failure inside validation) still propagates.
            response.getHeaders().put(HttpHeader.WWW_AUTHENTICATE, "Bearer");
            Response.writeError(request, response, callback, HttpStatus.UNAUTHORIZED_401, ex.getMessage());
            return true;
        }

        return super.handle(request, response, callback);

    }

    public ClusterHandshakeAuthenticator getAuthenticator() {
        return authenticator;
    }

}
