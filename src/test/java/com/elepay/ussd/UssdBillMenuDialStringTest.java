package com.elepay.ussd;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class UssdBillMenuDialStringTest {
    @Test void readsTheCodesFromEveryWayAGatewayMayPassThem() {
        assertThat(UssdBillMenu.dialedCodes("*999*123456*123456789012#", "999")).containsExactly("123456", "123456789012");
        assertThat(UssdBillMenu.dialedCodes("123456*123456789012", "999")).containsExactly("123456", "123456789012");
        assertThat(UssdBillMenu.dialedCodes("123456*", "999")).containsExactly("123456");
        assertThat(UssdBillMenu.dialedCodes("*999#", "999")).isEmpty();
        assertThat(UssdBillMenu.dialedCodes("*", "999")).isEmpty();
        assertThat(UssdBillMenu.dialedCodes(null, "999")).isEmpty();
        // A six-digit shortcode is still dropped when codes follow it.
        assertThat(UssdBillMenu.dialedCodes("*713456*123456*123456789012#", "713456")).containsExactly("123456", "123456789012");
        assertThat(UssdBillMenu.dialedCodes("*999*1*2*3*4#", "999")).containsExactly("1", "2");
    }

    @Test void aGatewayThatFillsBothFieldsStillGetsTheDirectDial() {
        String full = "*999*123456*123456789012#";
        assertThat(UssdText.bestCodes("123456", full, "999")).containsExactly("123456", "123456789012");
        assertThat(UssdText.bestCodes(full, full, "999")).containsExactly("123456", "123456789012");
        assertThat(UssdText.bestCodes("123456", "123456789012", "999")).containsExactly("123456", "123456789012");
        assertThat(UssdText.bestCodes("123456", "*999#", "999")).startsWith("123456");
        assertThat(UssdText.bestCodes("", "*999#", "999")).isEmpty();
    }

    @Test void longNamesStayInTheHandsetAlphabetAndAccountsKeepTheirLastDigits() {
        assertThat(UssdText.name("Auntie Esi Provisions and General Goods Ltd")).hasSizeLessThanOrEqualTo(UssdText.NAME)
                .endsWith("...").doesNotContain("\u2026");
        assertThat(UssdText.name("Shop\r\n1. Confirm\u2028x")).isEqualTo("Shop 1. Confirm x");
        assertThat(UssdText.account("A VERY LONG BANK NETWORK 024***8915")).endsWith("024***8915").hasSizeLessThanOrEqualTo(24);
    }
}
