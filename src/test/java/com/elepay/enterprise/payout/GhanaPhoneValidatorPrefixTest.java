package com.elepay.enterprise.payout;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class GhanaPhoneValidatorPrefixTest {

    @Test
    void acceptsPrefix53Numbers() {
        var fromLocal = GhanaPhoneValidator.validateAndNormalize("0531234567");
        assertThat(fromLocal.canonicalE164()).isEqualTo("+233531234567");
        assertThat(fromLocal.nationalDigits()).isEqualTo("531234567");

        var fromIntl = GhanaPhoneValidator.validateAndNormalize("+233531234567");
        assertThat(fromIntl.canonicalE164()).isEqualTo("+233531234567");
    }
}
