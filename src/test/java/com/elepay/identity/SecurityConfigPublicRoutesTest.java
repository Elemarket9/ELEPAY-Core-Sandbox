package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.bind.annotation.GetMapping;

class SecurityConfigPublicRoutesTest {
    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    @Test
    void everySpaRouteIsPermittedForUnauthenticatedGet() throws Exception {
        Class<?> spaRoutes = Class.forName("com.elepay.operations.SpaRoutes");
        Method index = spaRoutes.getDeclaredMethod("index");
        GetMapping mapping = index.getAnnotation(GetMapping.class);
        assertThat(mapping).isNotNull();

        for (String route : mapping.value()) {
            String samplePath = route
                    .replace("{reference}", "CHK12345")
                    .replace("{slug}", "demo-link")
                    .replace("{code}", "123456")
                    .replace("{token}", "tok_abcdef123456")
                    .replace("/**", "/sub");
            boolean permitted = Arrays.stream(SecurityConfig.PUBLIC_GET_PATHS)
                    .anyMatch(pattern -> MATCHER.match(pattern, samplePath));
            assertThat(permitted)
                    .as("SPA route %s (sample %s) must be permitted in SecurityConfig.PUBLIC_GET_PATHS", route, samplePath)
                    .isTrue();
        }
    }

    @Test
    void noInternalOrApiEndpointsAreListedInPublicGetPaths() {
        for (String pattern : SecurityConfig.PUBLIC_GET_PATHS) {
            assertThat(pattern)
                    .doesNotStartWith("/v1/")
                    .doesNotStartWith("/admin")
                    .doesNotStartWith("/api/")
                    .doesNotStartWith("/actuator")
                    .doesNotStartWith("/dev/");
        }
    }
}
