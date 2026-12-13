package com.elepay.identity;

import com.elepay.common.ApiException;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Public allowlisted schema, packaged only in the sandbox image. */
@RestController
@Profile("sandbox & !prod & !production & !pilot")
class SandboxOpenApi {
    private final Environment env;
    SandboxOpenApi(Environment env) { this.env = env; }

    @GetMapping(value = "/v3/api-docs", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Resource> sandboxContract() {
        if (!NativeAuthService.sandboxPasswordEnabled(env)) {
            throw ApiException.notFound("Sandbox API reference is not enabled");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new ClassPathResource("sandbox-public-openapi.json"));
    }
}
