package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class DeployConfigHardeningTest {

    @Test
    void nginxConfigHasTlsFallbackAndKybUploadLimit() throws Exception {
        String nginx = Files.readString(Path.of("deploy/edge/nginx.conf"));
        assertThat(nginx)
                .contains("ssl_protocols TLSv1.3;")
                .contains("ssl_ecdh_curve X25519MLKEM768:X25519:prime256v1;")
                .contains("client_max_body_size 1m;")
                .contains("location ~ ^/v1/merchants/[^/]+/kyb/documents$")
                .contains("client_max_body_size 8m;");
    }

    @Test
    void prodComposeExposesPostQuantumTokenAndCryptoEnvVars() throws Exception {
        String compose = Files.readString(Path.of("deploy/docker-compose.prod.yml"));
        assertThat(compose)
                .contains("ELEPAY_AUTH_TOKEN_ALGORITHM")
                .contains("ELEPAY_AUTH_TOKEN_PREVIOUS_ALGORITHM")
                .contains("ELEPAY_AUTH_TOKEN_KEY_ID")
                .contains("ELEPAY_AUTH_TOKEN_PREVIOUS_KEY_ID")
                .contains("ELEPAY_CRYPTO_SIGNATURE_SUITE")
                .contains("ELEPAY_CRYPTO_KEM_SUITE")
                .contains("ELEPAY_CRYPTO_TLS_PROVIDER")
                .contains("ELEPAY_CRYPTO_TLS_NAMED_GROUPS")
                .contains("ELEPAY_CRYPTO_DENIED_SUITES")
                .contains("ELEPAY_CALLBACKS_WINDOW_SECONDS");
    }

    @Test
    void prodComposeExposesUssdEnvVarsWithSafeDefaults() throws Exception {
        String compose = Files.readString(Path.of("deploy/docker-compose.prod.yml"));
        assertThat(compose)
                .contains("ELEPAY_USSD_ENABLED: ${ELEPAY_USSD_ENABLED:-false}")
                .contains("ELEPAY_USSD_GENERIC_SECRET: ${ELEPAY_USSD_GENERIC_SECRET:-}")
                .contains("ELEPAY_USSD_MERCHANT_BILLS_ENABLED: ${ELEPAY_USSD_MERCHANT_BILLS_ENABLED:-false}")
                .contains("ELEPAY_USSD_MERCHANT_SHORT_CODE: ${ELEPAY_USSD_MERCHANT_SHORT_CODE:-}")
                .contains("ELEPAY_USSD_MERCHANT_GATEWAY_SECRET: ${ELEPAY_USSD_MERCHANT_GATEWAY_SECRET:-}")
                .contains("ELEPAY_USSD_MERCHANT_DIRECT_DIAL_VERIFIED: ${ELEPAY_USSD_MERCHANT_DIRECT_DIAL_VERIFIED:-false}");
    }
}
