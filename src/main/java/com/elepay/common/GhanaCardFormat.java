package com.elepay.common;

import java.util.regex.Pattern;

/**
 * Pure format and Luhn check-digit validator for Ghana Card numbers ({@code GHA-XXXXXXXXX-X}).
 * Lives in {@code common} so both {@code compliance} and {@code merchant} can validate IDs
 * without introducing a module dependency cycle.
 */
public final class GhanaCardFormat {
    private static final Pattern GHANA_CARD_PATTERN = Pattern.compile("^GHA-(\\d{9})-(\\d)$");

    private GhanaCardFormat() {}

    public static boolean isValidFormat(String idNumber) {
        if (idNumber == null) return false;
        var matcher = GHANA_CARD_PATTERN.matcher(idNumber.trim());
        if (!matcher.matches()) return false;

        String digits = matcher.group(1);
        int expectedCheck = Integer.parseInt(matcher.group(2));
        return calculateLuhnCheckDigit(digits) == expectedCheck;
    }

    public static int calculateLuhnCheckDigit(String number) {
        int sum = 0;
        boolean alternate = true;
        for (int i = number.length() - 1; i >= 0; i--) {
            int n = Integer.parseInt(number.substring(i, i + 1));
            if (alternate) {
                n *= 2;
                if (n > 9) n = (n % 10) + 1;
            }
            sum += n;
            alternate = !alternate;
        }
        return (sum * 9) % 10;
    }
}
