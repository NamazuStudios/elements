package dev.getelements.elements.jetty.security;

import dev.getelements.elements.sdk.model.exception.UnauthorizedException;
import dev.getelements.elements.sdk.service.auth.MachineTokenService;
import dev.getelements.elements.sdk.service.auth.SessionService;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.Map;
import java.util.function.Function;

import static dev.getelements.elements.sdk.model.Headers.SESSION_SECRET;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.fail;

/**
 * Unit tests for the cluster handshake authenticator's credential contract: a valid machine
 * token or session secret proceeds; missing or invalid credentials throw
 * {@link UnauthorizedException} — which the Jetty handler translates into the HTTP 401 that
 * rejects the upgrade before the socket is accepted.
 */
public class ClusterHandshakeAuthenticatorTest {

    private ClusterHandshakeAuthenticator authenticator;

    private MachineTokenService machineTokenService;

    private SessionService sessionService;

    private final Map<String, String> headers = new java.util.HashMap<>();

    private final Function<String, String> headerSupplier = headers::get;

    @BeforeMethod
    public void setUp() {

        machineTokenService = mock(MachineTokenService.class);
        sessionService = mock(SessionService.class);

        authenticator = new ClusterHandshakeAuthenticator();
        authenticator.setMachineTokenService(machineTokenService);
        authenticator.setSessionService(sessionService);
        authenticator.setMachineTokenAudience("elements-cluster");

        headers.clear();

    }

    @Test
    public void validMachineTokenProceeds() {

        headers.put(ClusterHandshakeAuthenticator.AUTHORIZATION_HEADER, "Bearer test-token");
        when(machineTokenService.verify("test-token", "elements-cluster"))
                .thenReturn(mock(dev.getelements.elements.sdk.model.auth.MachineTokenClaims.class));

        authenticator.authenticate(headerSupplier);

        verify(sessionService, never()).checkAndRefreshSessionIfNecessary(anyString());

    }

    @Test
    public void revokedOrInvalidMachineTokenRejected() {

        headers.put(ClusterHandshakeAuthenticator.AUTHORIZATION_HEADER, "Bearer bad-token");
        when(machineTokenService.verify("bad-token", "elements-cluster"))
                .thenThrow(new UnauthorizedException("Invalid machine token audience."));

        assertUnauthorized();
        verify(sessionService, never()).checkAndRefreshSessionIfNecessary(anyString());

    }

    @Test
    public void missingCredentialsRejected() {
        assertUnauthorized();
    }

    @Test
    public void validSessionSecretProceeds() {

        headers.put(SESSION_SECRET, "secret-123");
        when(sessionService.checkAndRefreshSessionIfNecessary("secret-123"))
                .thenReturn(mock(dev.getelements.elements.sdk.model.session.Session.class));

        authenticator.authenticate(headerSupplier);

        verify(machineTokenService, never()).verify(anyString(), anyString());

    }

    @Test
    public void invalidSessionSecretRejected() {

        headers.put(SESSION_SECRET, "bogus");
        when(sessionService.checkAndRefreshSessionIfNecessary("bogus"))
                .thenThrow(new UnauthorizedException("Session not valid."));

        assertUnauthorized();

    }

    @Test
    public void machineTokenTakesPrecedenceOverSessionSecret() {

        headers.put(ClusterHandshakeAuthenticator.AUTHORIZATION_HEADER, "Bearer test-token");
        headers.put(SESSION_SECRET, "ignored-when-bearer-present");
        when(machineTokenService.verify("test-token", "elements-cluster"))
                .thenReturn(mock(dev.getelements.elements.sdk.model.auth.MachineTokenClaims.class));

        authenticator.authenticate(headerSupplier);

        verify(sessionService, never()).checkAndRefreshSessionIfNecessary(anyString());

    }

    private void assertUnauthorized() {
        try {
            authenticator.authenticate(headerSupplier);
            fail("The handshake must be rejected.");
        } catch (final UnauthorizedException expected) {
            assertEquals(expected.getClass(), UnauthorizedException.class);
        }
    }

}
