package com.elepay.rails;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class AccountNamePreviewTest {
    @Test
    void showsMaskedNameFromVerifiedProviderResult() {
        var result = new NameVerification.Result(NameVerification.Outcome.VERIFIED, "  Aba Mensah  ", "test");
        var preview = AccountNamePreview.masked(AccountNamePreview.registeredName(result));
        assertThat(preview.status()).isEqualTo("verified");
        assertThat(preview.registeredName()).isEqualTo("A*** M***");
    }

    @Test
    void showsNoNameWhenProviderDidNotVerifyOrReturnsNoUsableName() {
        assertThat(AccountNamePreview.registeredName(NameVerification.Result.unavailable("test"))).isNull();
        assertThat(AccountNamePreview.registeredName(
                new NameVerification.Result(NameVerification.Outcome.VERIFIED, " ", "test"))).isNull();
        assertThat(AccountNamePreview.unconfirmed().registeredName()).isNull();
    }
    @Test
    void exactMerchantNameComparisonIsNotTheFuzzyPayoutScore() {
        assertThat(AccountNamePreview.matchesLegalName("  ELE Shop Ltd ", "ele shop LTD")).isTrue();
        assertThat(AccountNamePreview.matchesLegalName("ELE Shop Ltd", "Shop ELE Ltd")).isFalse();
        assertThat(AccountNamePreview.matchesLegalName("ELE Shop", "ELE Shop X")).isFalse();
        assertThat(AccountNamePreview.matchesLegalName("ELE Shop", "ELE Shop Ltd")).isFalse();
    }

    @Test
    void rejectsInvisibleControlsAndNormalizesOrdinaryUnicodeSpacing() {
        assertThat(AccountNamePreview.registeredName(new NameVerification.Result(
                NameVerification.Outcome.VERIFIED, "Aba\u202e Mensah", "test"))).isNull();
        assertThat(AccountNamePreview.registeredName(new NameVerification.Result(
                NameVerification.Outcome.VERIFIED, "Aba\u00a0Mensah", "test"))).isEqualTo("Aba Mensah");
        assertThat(AccountNamePreview.registeredName(null)).isNull();
    }
}
