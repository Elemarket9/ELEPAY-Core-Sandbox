package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.MoneyControlsReport;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class CriticalControlsCheckTest {

    private static MoneyControlsReport report(String name, String... missing) {
        return new MoneyControlsReport() {
            @Override public String moneyComponentName() { return name; }
            @Override public List<String> missingMoneyControls() { return List.of(missing); }
        };
    }

    @Test
    void aFullyWiredApplicationStarts() {
        assertThat(CriticalControlsCheck.problems(List.of(
                report("Wallets"),
                report("Payouts"),
                report("CheckoutCompletionService"),
                report("CheckoutRefundService")))).isEmpty();
    }

    @Test
    void aMissingControlIsReported() {
        assertThat(CriticalControlsCheck.problems(List.of(
                report("Wallets", "RiskEngineService"),
                report("Payouts", "KillSwitchService", "SanctionsScreener"),
                report("CheckoutCompletionService", "PaymentGate"),
                report("CheckoutRefundService", "KillSwitchService"))))
                .hasSize(5)
                .anyMatch(p -> p.startsWith("Wallets was built without RiskEngineService"))
                .anyMatch(p -> p.startsWith("Payouts was built without KillSwitchService"))
                .anyMatch(p -> p.startsWith("Payouts was built without SanctionsScreener"))
                .anyMatch(p -> p.startsWith("CheckoutCompletionService was built without PaymentGate"))
                .anyMatch(p -> p.startsWith("CheckoutRefundService was built without KillSwitchService"));
    }

    @Test
    void aMissingMoneyComponentIsReported() {
        assertThat(CriticalControlsCheck.problems(List.of(report("Wallets"))))
                .containsExactly(
                        "CheckoutCompletionService is not in the application context, so its controls cannot be verified",
                        "CheckoutRefundService is not in the application context, so its controls cannot be verified",
                        "Payouts is not in the application context, so its controls cannot be verified");
    }

    @Test
    void bootFailsWhenNothingReports() {
        var check = new CriticalControlsCheck(new StaticListableBeanFactory().getBeanProvider(MoneyControlsReport.class));
        assertThatThrownBy(check::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Wallets")
                .hasMessageContaining("Payouts")
                .hasMessageContaining("CheckoutCompletionService")
                .hasMessageContaining("CheckoutRefundService");
    }

    @Test
    void bootFailsWhenABeanReportsAMissingControl() {
        var beans = new StaticListableBeanFactory();
        beans.addBean("wallets", report("Wallets"));
        beans.addBean("payouts", report("Payouts", "SanctionsScreener"));
        beans.addBean("checkoutCompletion", report("CheckoutCompletionService"));
        beans.addBean("checkoutRefund", report("CheckoutRefundService"));
        var check = new CriticalControlsCheck(beans.getBeanProvider(MoneyControlsReport.class));
        assertThatThrownBy(check::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Payouts was built without SanctionsScreener");
    }
}
