package dev.devflow.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.filter.OncePerRequestFilter;

final class PilotAuthentication extends OncePerRequestFilter {
    static final String CI_PATH = "/api/ci/evidence";
    private static final String ROLE = PilotAuthentication.class.getName() + ".role";
    private enum Role { OPERATOR, CI }

    private final byte[] operator;
    private final byte[] ci;
    private final boolean localOperator;

    PilotAuthentication(String operator, String ci, boolean localOperator, String bindAddress, String forwarded) {
        if (localOperator && (!"127.0.0.1".equals(bindAddress) || !"none".equalsIgnoreCase(forwarded))) {
            throw new IllegalArgumentException("Tokenless operator mode requires 127.0.0.1 and disabled forwarded headers");
        }
        if (!localOperator) validate(operator, "DEVFLOW_API_TOKEN");
        if (!ci.isEmpty()) {
            validate(ci, "DEVFLOW_CI_TOKEN");
            if (!localOperator && ci.equals(operator)) {
                throw new IllegalArgumentException("The operator and CI tokens must be distinct");
            }
        }
        this.localOperator = localOperator;
        this.operator = localOperator ? null : bearer(operator);
        this.ci = ci.isEmpty() ? null : bearer(ci);
    }

    boolean localOperator() {
        return localOperator;
    }

    boolean requiresEvidenceForNewRuns() {
        return ci != null;
    }

    static void requireCi(HttpServletRequest request) {
        if (request.getAttribute(ROLE) != Role.CI) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return request.getMethod().equals("GET") && (path.equals("/health") || OperatorUi.serves(path));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws IOException, ServletException {
        response.setHeader("Cache-Control", "no-store");
        boolean submission = request.getMethod().equals("POST") && pathIs(request, CI_PATH);
        if (localOperator && !submission) {
            if (!isLocalOperatorRequest(request)) {
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                return;
            }
            request.setAttribute(ROLE, Role.OPERATOR);
            chain.doFilter(request, response);
            return;
        }
        byte[] expected = submission ? ci : operator;
        var headers = request.getHeaders("Authorization");
        String supplied = headers.hasMoreElements() ? headers.nextElement() : null;
        if (expected == null || supplied == null || headers.hasMoreElements()
                || !MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
            response.setHeader("WWW-Authenticate", "Bearer");
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        request.setAttribute(ROLE, submission ? Role.CI : Role.OPERATOR);
        chain.doFilter(request, response);
    }

    private static boolean isLocalOperatorRequest(HttpServletRequest request) {
        // Both socket addresses and the Host are checked; a loopback connection alone
        // does not establish that the browser addressed this application directly.
        if (!"127.0.0.1".equals(request.getLocalAddr()) || !"127.0.0.1".equals(request.getRemoteAddr())
                || request.getHeader("Forwarded") != null || request.getHeader("X-Forwarded-For") != null
                || request.getHeader("X-Forwarded-Host") != null || request.getHeader("X-Forwarded-Proto") != null) {
            return false;
        }
        String host = singleHeader(request, "Host");
        int port = request.getLocalPort();
        String scheme = request.isSecure() ? "https" : "http";
        int defaultPort = request.isSecure() ? 443 : 80;
        if (host == null || !(host.equals("127.0.0.1:" + port) || host.equals("localhost:" + port)
                || (port == defaultPort && (host.equals("127.0.0.1") || host.equals("localhost"))))) return false;
        // A browser on another origin cannot set this header without a successful CORS preflight.
        return "1".equals(singleHeader(request, "X-DevFlow-Local"))
                && (!request.getHeaders("Origin").hasMoreElements()
                    || (scheme + "://" + host).equals(singleHeader(request, "Origin")));
    }

    private static String singleHeader(HttpServletRequest request, String name) {
        var headers = request.getHeaders(name);
        if (!headers.hasMoreElements()) return null;
        String value = headers.nextElement();
        return headers.hasMoreElements() ? null : value;
    }

    private static boolean pathIs(HttpServletRequest request, String path) {
        return request.getRequestURI().equals(request.getContextPath() + path);
    }

    private static byte[] bearer(String token) {
        return ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    }

    private static void validate(String token, String name) {
        if (!token.matches("[A-Za-z0-9_-]{32,128}")) {
            throw new IllegalArgumentException("Configure " + name + " with 32–128 token characters");
        }
    }
}
