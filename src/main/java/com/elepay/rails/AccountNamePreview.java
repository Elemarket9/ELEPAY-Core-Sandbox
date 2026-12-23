package com.elepay.rails;

/** A display-only result; not proof of ownership or authority to move money. */
public record AccountNamePreview(String status, String registeredName) {
    public static AccountNamePreview disabled() {
        return new AccountNamePreview("disabled", null);
    }

    public static AccountNamePreview unavailable() {
        return new AccountNamePreview("unavailable", null);
    }

    public static AccountNamePreview unconfirmed() {
        return new AccountNamePreview("unconfirmed", null);
    }

    public static String registeredName(NameVerification.Result result) {
        if (result == null || result.outcome() != NameVerification.Outcome.VERIFIED || result.name() == null) return null;
        String name = result.name().replaceAll("(?U)\\s+", " ").strip();
        return name.isEmpty() || name.length() > 150 || !name.codePoints().anyMatch(Character::isLetterOrDigit)
                || result.name().codePoints().anyMatch(cp -> Character.isISOControl(cp)
                        || Character.getType(cp) == Character.FORMAT
                        || Character.getType(cp) == Character.SURROGATE)
                ? null : name;
    }

    /** Unlike the payout risk score, this is an exact full-name comparison, not token-set similarity. */
    public static boolean matchesLegalName(String legalName, String providerName) {
        return legalName != null && providerName != null
                && canonical(legalName).equals(canonical(providerName));
    }

    private static String canonical(String name) {
        return java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC)
                .replaceAll("(?U)\\s+", " ").strip().toLowerCase(java.util.Locale.ROOT);
    }

    public static AccountNamePreview masked(String name) {
        String masked = java.util.Arrays.stream(name.split("\\s+"))
                .map(part -> new String(Character.toChars(part.codePointAt(0))) + "***")
                .collect(java.util.stream.Collectors.joining(" "));
        return new AccountNamePreview("verified", masked);
    }
}
