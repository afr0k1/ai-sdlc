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

    PilotAuthentication(String operator, String ci) {
        validate(operator, "DEVFLOW_API_TOKEN");
        if (!ci.isEmpty()) {
            validate(ci, "DEVFLOW_CI_TOKEN");
            if (ci.equals(operator)) {
                throw new IllegalArgumentException("The operator and CI tokens must be distinct");
            }
        }
        this.operator = bearer(operator);
        this.ci = ci.isEmpty() ? null : bearer(ci);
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
