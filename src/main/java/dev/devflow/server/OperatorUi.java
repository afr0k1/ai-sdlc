package dev.devflow.server;

import java.util.Map;
import java.util.Set;

import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("server")
class OperatorUi {
    private static final Set<String> ROUTES = Set.of("/operator", "/operator/", "/operator/app.js", "/operator/app.css", "/operator/access-mode");
    private static final String POLICY = "default-src 'none'; script-src 'self'; style-src 'self'; "
            + "connect-src 'self'; img-src 'self' data:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

    private final PilotAuthentication authentication;

    OperatorUi(PilotAuthentication authentication) {
        this.authentication = authentication;
    }

    @GetMapping("/operator/access-mode")
    ResponseEntity<Map<String, Boolean>> accessMode() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("localOperator", authentication.localOperator()));
    }

    static boolean serves(String path) {
        return ROUTES.contains(path);
    }

    @GetMapping({"/operator", "/operator/"})
    ResponseEntity<Resource> screen() {
        return asset("index.html", "text/html;charset=UTF-8");
    }

    @GetMapping("/operator/app.js")
    ResponseEntity<Resource> script() {
        return asset("app.js", "text/javascript;charset=UTF-8");
    }

    @GetMapping("/operator/app.css")
    ResponseEntity<Resource> styles() {
        return asset("app.css", "text/css;charset=UTF-8");
    }

    private static ResponseEntity<Resource> asset(String name, String contentType) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(contentType))
                .cacheControl(CacheControl.noStore())
                .header("Content-Security-Policy", POLICY)
                .header("Referrer-Policy", "no-referrer")
                .header("X-Content-Type-Options", "nosniff")
                .body(new ClassPathResource("devflow-ui/" + name));
    }
}
