package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.elepay.common.ApiException;
import java.util.List;
import org.junit.jupiter.api.Test;

class NameVerificationsTest {
    private static NameVerification verifier(String rail, NameVerification.Result result) {
        return verifier(rail, java.util.Set.of(), result);
    }

    private static NameVerification verifier(String rail, java.util.Set<String> networks, NameVerification.Result result) {
        return new NameVerification() {
            public String rail() { return rail; }
            public java.util.Set<String> networks() { return networks; }
            public Result verify(String network, String account) { return result; }
        };
    }

    @Test void rejectsDuplicateRailProvidersInsteadOfSilentlyChoosingOne() {
        var provider = verifier("bank", NameVerification.Result.unavailable("test"));
        assertThatThrownBy(() -> new NameVerifications(List.of(provider, provider), null, false, 1))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void routesIndependentDirectConnectionsByNetworkRatherThanBeanOrder() {
        var first = verifier("momo", java.util.Set.of("operator-a"),
                new NameVerification.Result(NameVerification.Outcome.VERIFIED, "First Holder", "first"));
        var second = verifier("momo", java.util.Set.of("operator-b"),
                new NameVerification.Result(NameVerification.Outcome.VERIFIED, "Second Holder", "second"));
        var bank = verifier("bank", java.util.Set.of("bank-code"),
                new NameVerification.Result(NameVerification.Outcome.VERIFIED, "Bank Holder", "bank"));
        var routed = new NameVerifications(List.of(second, bank, first), null, false, 1);
        assertThat(routed.verify("momo", "operator-a", "123456").name()).isEqualTo("First Holder");
        assertThat(routed.verify("momo", "operator-b", "123456").name()).isEqualTo("Second Holder");
        assertThat(routed.verify("bank", "bank-code", "123456").name()).isEqualTo("Bank Holder");
        assertThat(routed.configured("momo", "bank-code")).isFalse();
        assertThat(routed.verify("momo", "bank-code", "123456").outcome()).isEqualTo(NameVerification.Outcome.UNAVAILABLE);
        var wildcard = verifier("momo", NameVerification.Result.unavailable("test"));
        assertThatThrownBy(() -> new NameVerifications(List.of(first, wildcard), null, false, 1))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new NameVerifications(List.of(first, first), null, false, 1))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void validatesCustomProvidersBeforeAnyFinancialConsumerReceivesAResult() {
        var bad = verifier("bank", new NameVerification.Result(NameVerification.Outcome.VERIFIED, "   ", "test"));
        var verifications = new NameVerifications(List.of(bad), null, false, 1);
        assertThat(verifications.verify("bank", "code", "00123456").outcome()).isEqualTo(NameVerification.Outcome.UNAVAILABLE);
    }

    @Test void previewBudgetIsPerSubjectAndSharedAcrossRails() {
        var bank = verifier("bank", NameVerification.Result.unavailable("test"));
        var momo = verifier("momo", NameVerification.Result.unavailable("test"));
        var verifications = new NameVerifications(List.of(bank, momo), null, false, 1);
        for (int i = 0; i < 20; i++) verifications.verifyPreview("merchant", i % 2 == 0 ? "bank" : "momo", "code", "00123456");
        assertThatThrownBy(() -> verifications.verifyPreview("merchant", "bank", "code", "00123456"))
                .isInstanceOf(ApiException.class);
        assertThat(verifications.verifyPreview("different-person", "bank", "code", "00123456").outcome())
                .isEqualTo(NameVerification.Outcome.UNAVAILABLE);
    }

    @Test void previewFailsClosedWhenSharedLimiterIsRequiredButUnavailable() {
        var verifications = new NameVerifications(List.of(), null, true, 1);
        assertThatThrownBy(() -> verifications.verifyPreview("merchant", "bank", "code", "123456"))
                .isInstanceOf(ApiException.class);
    }
}
