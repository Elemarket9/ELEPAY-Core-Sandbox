package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.elepay.common.ApiException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

class KillSwitchAndEdgeHardeningTest {

    @Test
    void edgeProtectionGrantsLargerLimitOnlyForKybDocumentUploads() {
        var filter = new EdgeProtectionFilter(
                true, 1_048_576L, 2048, 100, 1000, 10, 0,
                new AbusePenaltyBox(true, 60, 600L, List.of(), null), null, null, "");
        filter.setKybMaxBodyBytes(8L * 1024L * 1024L);

        UUID id = UUID.randomUUID();
        assertThat(filter.effectiveMaxBodyBytes("POST", "/v1/merchants/" + id + "/kyb/documents"))
                .isEqualTo(8L * 1024L * 1024L);
        assertThat(filter.effectiveMaxBodyBytes("GET", "/v1/merchants/" + id + "/kyb/documents"))
                .isEqualTo(1_048_576L);
        assertThat(filter.effectiveMaxBodyBytes("POST", "/v1/merchants/" + id + "/checkouts"))
                .isEqualTo(1_048_576L);
        assertThat(filter.effectiveMaxBodyBytes("POST", "/v1/merchants/" + id + "/kyb/documents/extra"))
                .isEqualTo(1_048_576L);
    }

    @Test
    void killSwitchRejectsUnknownKeysAndNonCanonicalAliases() {
        var ks = new KillSwitchService(null, null, null, null, true, true, true, true, true, true);
        ReflectionTestUtils.setField(ks, "controlsUnreadable", false);

        assertThat(ks.isValidModuleKey("bill-payments")).isTrue();
        assertThat(ks.isValidModuleKey("agent-banking")).isTrue();
        assertThat(ks.isValidModuleKey("pos")).isTrue();
        assertThat(ks.isValidModuleKey("bills")).isFalse();
        assertThat(ks.isValidModuleKey("agents")).isFalse();
        assertThat(ks.isValidModuleKey("nonexistent_qa_mod")).isFalse();
        assertThat(ks.isModuleLoadedForKillSwitch("bills")).isFalse();
        assertThat(ks.isModuleLoadedForKillSwitch("agents")).isFalse();
        assertThat(ks.isModuleLoadedForKillSwitch("nonexistent_qa_mod")).isFalse();

        assertThatThrownBy(() -> ks.setModuleEnabled("bills", true, "alias", "ops-1"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("invalid_module"));
        assertThatThrownBy(() -> ks.setModuleEnabled("nonexistent_qa_mod", true, "bad", "ops-1"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("invalid_module"));
    }

    @Test
    void toggleGlobalAndMerchantCheckSelfUnfreezeBeforeCreatingDualControlProposal() {
        var ks = new KillSwitchService(null, null, null, null, true, true, true, true, true, true);
        ReflectionTestUtils.setField(ks, "controlsUnreadable", false);
        UUID merchantId = UUID.randomUUID();
        ks.setGlobalFrozen(true, "incident", "ops-admin-1");
        ks.setMerchantFrozen(merchantId, true, "incident", "ops-admin-1");

        // Pass null db so if propose(...) were called first it would NPE instead of throwing 403 maker_checker_self_approval!
        var controller = new KillSwitchController(ks, mock(ApiKeys.class), null, true);

        Jwt jwt = Jwt.withTokenValue("tok").header("alg", "ES256")
                .subject("ops-admin-1").claim("roles", List.of("ops_admin")).build();
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_ops_admin")), "ops-admin-1"));
        try {
            assertThatThrownBy(() -> controller.toggleGlobal(
                    new KillSwitchController.GlobalKillSwitchRequest(false, false, true, "unfreeze", null, null)))
                    .isInstanceOf(ApiException.class)
                    .satisfies(e -> {
                        ApiException ae = (ApiException) e;
                        assertThat(ae.status()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ae.code()).isEqualTo("maker_checker_self_approval");
                    });

            assertThatThrownBy(() -> controller.toggleMerchant(merchantId,
                    new KillSwitchController.MerchantKillSwitchRequest(false, false, true, "unfreeze")))
                    .isInstanceOf(ApiException.class)
                    .satisfies(e -> {
                        ApiException ae = (ApiException) e;
                        assertThat(ae.status()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ae.code()).isEqualTo("maker_checker_self_approval");
                    });

            assertThatThrownBy(() -> controller.toggleModule("bills",
                    new KillSwitchController.ModuleKillSwitchRequest(true, true, "alias bypass")))
                    .isInstanceOf(ApiException.class)
                    .satisfies(e -> {
                        ApiException ae = (ApiException) e;
                        assertThat(ae.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                        assertThat(ae.code()).isEqualTo("invalid_module");
                    });
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
