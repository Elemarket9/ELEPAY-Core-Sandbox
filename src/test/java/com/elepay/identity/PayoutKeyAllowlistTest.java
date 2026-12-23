package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.ApiException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A payout key's IP allowlist must name the merchant's servers, not the whole internet (audit 2026-12-20, KEY-1). */
class PayoutKeyAllowlistTest {

    @Test
    void wideBlocksAreRefusedForPayoutKeys() {
        for (String wide : List.of("0.0.0.0/0", "196.0.0.0/8", "203.0.113.0/23", "::/0", "2001:db8::/32")) {
            assertThatThrownBy(() -> ApiKeys.requirePayoutAllowlist("payout", List.of("203.0.113.10/32", wide)))
                    .as(wide).isInstanceOf(ApiException.class)
                    .satisfies(e -> org.assertj.core.api.Assertions.assertThat(((ApiException) e).code()).isEqualTo("invalid_allowed_ip"));
        }
    }

    @Test
    void narrowBlocksAndSingleAddressesAreAccepted() {
        assertThatCode(() -> ApiKeys.requirePayoutAllowlist("payout",
                List.of("203.0.113.10", "203.0.113.10/32", "198.51.100.0/24", "2001:db8:1:2::/64"))).doesNotThrowAnyException();
        // Other key types keep their optional allowlist as before.
        assertThatCode(() -> ApiKeys.requirePayoutAllowlist("secret", List.of("0.0.0.0/0"))).doesNotThrowAnyException();
    }

    @Test
    void aPayoutKeyStillNeedsAnAllowlist() {
        assertThatThrownBy(() -> ApiKeys.requirePayoutAllowlist("payout", List.of()))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aWideEntryStoredBeforeTheRuleNoLongerLetsAPayoutKeyIn() {
        // Audit 2026-12-20, G3: the creation rule did not reach keys whose wide allowlist was already stored.
        var keys = new ApiKeys((org.springframework.jdbc.core.simple.JdbcClient) null);
        var stored = List.of("0.0.0.0/0", "203.0.113.10/32");
        org.assertj.core.api.Assertions.assertThat(keys.isIpAllowed(key("payout", stored), "198.51.100.7")).isFalse();
        org.assertj.core.api.Assertions.assertThat(keys.isIpAllowed(key("payout", stored), "203.0.113.10")).isTrue();
        org.assertj.core.api.Assertions.assertThat(keys.isIpAllowed(key("payout", List.of("::/0")), "2001:db8::1")).isFalse();
        // Other key types keep honouring the allowlist they were given.
        org.assertj.core.api.Assertions.assertThat(keys.isIpAllowed(key("secret", stored), "198.51.100.7")).isTrue();
    }

    private static ApiKeyAuthentication key(String type, List<String> ips) {
        return new ApiKeyAuthentication(java.util.UUID.randomUUID(), java.util.UUID.randomUUID(),
                java.util.Set.of("payouts"), null, type, ips);
    }
}
