package com.elepay.merchant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.SecretCodeHasher;
import com.elepay.identity.Actor;
import com.elepay.security.MasterKeyRing;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

class MerchantKybHardeningTest {

    @Test
    void extensionMatchesContentTypeAcceptsValidPairsAndRejectsMismatches() {
        assertThat(MerchantKyb.extensionMatchesContentType("certificate.pdf", "application/pdf")).isTrue();
        assertThat(MerchantKyb.extensionMatchesContentType("ID_CARD.PDF", "application/pdf")).isTrue();
        assertThat(MerchantKyb.extensionMatchesContentType("scan.jpg", "image/jpeg")).isTrue();
        assertThat(MerchantKyb.extensionMatchesContentType("scan.jpeg", "image/jpeg")).isTrue();
        assertThat(MerchantKyb.extensionMatchesContentType("logo.png", "image/png")).isTrue();

        assertThat(MerchantKyb.extensionMatchesContentType("evil.exe", "application/pdf")).isFalse();
        assertThat(MerchantKyb.extensionMatchesContentType("page.html", "image/png")).isFalse();
        assertThat(MerchantKyb.extensionMatchesContentType("fake.png", "application/pdf")).isFalse();
        assertThat(MerchantKyb.extensionMatchesContentType("noext", "application/pdf")).isFalse();
        assertThat(MerchantKyb.extensionMatchesContentType(null, "application/pdf")).isFalse();
    }

    @Test
    void luhnCheckRejectsInvalidGhanaCardPinAndPersonId() {
        UUID merchantId = UUID.randomUUID();
        var access = mock(MerchantAccess.class);
        var actor = new Actor("owner-1", java.util.Set.of("user"), null, java.util.Set.of());
        when(access.require(merchantId, MerchantAccess.Permission.MANAGE))
                .thenReturn(new MerchantAccess.Access(merchantId, "owner", null, actor));
        var db = mock(org.springframework.jdbc.core.simple.JdbcClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        when(db.sql(any(String.class)).param(any()).query(String.class).single()).thenReturn("DRAFT");

        var kyb = new MerchantKyb(db, access, mock(MasterKeyRing.class), mock(SecretCodeHasher.class), mock(Audit.class), null, true);

        Jwt jwt = Jwt.withTokenValue("t").header("alg", "ES256").subject("owner-1").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, List.of(), "owner-1"));
        try {
            // Invalid Luhn check digit on Sole Prop personal TIN
            var badTin = new MerchantKyb.Profile("SOLE_PROPRIETORSHIP", "BN123456789", "GHA-123456789-8",
                    null, "GENERAL_RETAIL", "Shop", null, "GA-183-8164", null, "Accra", "Greater Accra",
                    100_000L, 1_000L, null);
            assertThatThrownBy(() -> kyb.saveKybProfile(merchantId, badTin))
                    .isInstanceOf(ApiException.class)
                    .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("invalid_tin"));

            // Invalid Luhn check digit on GH person ID
            var badPerson = new MerchantKyb.PersonRequest("Yaw Asante", true, 6000,
                    LocalDate.of(1985, 4, 12), "GH", "GHA-123456789-0", false, null, false);
            assertThatThrownBy(() -> kyb.addKybPerson(merchantId, badPerson))
                    .isInstanceOf(ApiException.class)
                    .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("invalid_ghana_card"));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
