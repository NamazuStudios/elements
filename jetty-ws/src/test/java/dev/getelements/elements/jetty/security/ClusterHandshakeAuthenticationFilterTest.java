package dev.getelements.elements.jetty.security;

import dev.getelements.elements.sdk.model.exception.UnauthorizedException;
import dev.getelements.elements.sdk.service.auth.MachineTokenService;
import dev.getelements.elements.sdk.service.auth.SessionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import jakarta.servlet.FilterChain;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.fail;

/**
 * Unit tests for the cluster handshake authentication filter's credential contract: a valid
 * machine token or session secret proceeds; missing or invalid credentials are rejected with
 * HTTP 401 before the upgrade.
 */
public class ClusterHandshakeAuthenticationFilterTest {

    private ClusterHandshakeAuthenticationFilter filter;

    private MachineTokenService machineTokenService;

    private SessionService sessionService;

    private HttpServletRequest request;

    private HttpServletResponse response;

    private FilterChain chain;

    @BeforeMethod
    public void setUp() {

        machineTokenService = mock(MachineTokenService.class);
        sessionService = mock(SessionService.class);

        filter = new ClusterHandshakeAuthenticationFilter();
        filter.setMachineTokenService(machineTokenService);
        filter.setSessionService(sessionService);
        filter.setMachineTokenAudience("elements-cluster");

        request = mock(HttpServletRequest.class);
        response = mock(HttpServletResponse.class);
        chain = mock(FilterChain.class);

        try {
            when(response.getWriter()).thenReturn(new java.io.PrintWriter(new java.io.StringWriter()));
        } catch (final java.io.IOException e) {
            throw new AssertionError(e);
        }

    }

    @Test
    public void validMachineTokenProceeds() throws Exception {

        when(request.getHeader(ClusterHandshakeAuthenticationFilter.AUTHORIZATION_HEADER)).thenReturn("Bearer test-token");
        when(machineTokenService.verify("test-token", "elements-cluster"))
                .thenReturn(mock(dev.getelements.elements.sdk.model.auth.MachineTokenClaims.class));

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);

    }

    @Test
    public void revokedOrInvalidMachineTokenRejected() throws Exception {

        when(request.getHeader(ClusterHandshakeAuthenticationFilter.AUTHORIZATION_HEADER)).thenReturn("Bearer bad-token");
        when(machineTokenService.verify("bad-token", "elements-cluster"))
                .thenThrow(new UnauthorizedException("Invalid machine token audience."));

        filter.doFilter(request, response, chain);

        verify(response).setStatus(401);
        verify(chain, org.mockito.Mockito.never()).doFilter(request, response);

    }

    @Test
    public void missingCredentialsRejected() throws Exception {

        when(request.getHeader(ClusterHandshakeAuthenticationFilter.AUTHORIZATION_HEADER)).thenReturn(null);
        when(request.getHeader("Elements-SessionSecret")).thenReturn(null);

        filter.doFilter(request, response, chain);

        verify(response).setStatus(401);
        verify(chain, org.mockito.Mockito.never()).doFilter(request, response);

    }

    @Test
    public void validSessionSecretProceeds() throws Exception {

        when(request.getHeader(ClusterHandshakeAuthenticationFilter.AUTHORIZATION_HEADER)).thenReturn(null);
        when(request.getHeader("Elements-SessionSecret")).thenReturn("secret-123");
        when(sessionService.checkAndRefreshSessionIfNecessary("secret-123"))
                .thenReturn(mock(dev.getelements.elements.sdk.model.session.Session.class));

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);

    }

    @Test
    public void invalidSessionSecretRejected() throws Exception {

        when(request.getHeader(ClusterHandshakeAuthenticationFilter.AUTHORIZATION_HEADER)).thenReturn(null);
        when(request.getHeader("Elements-SessionSecret")).thenReturn("bogus");
        when(sessionService.checkAndRefreshSessionIfNecessary("bogus"))
                .thenThrow(new UnauthorizedException("Session not valid."));

        filter.doFilter(request, response, chain);

        verify(response).setStatus(401);
        verify(chain, org.mockito.Mockito.never()).doFilter(request, response);

    }

}
