package com.elepay.compliance;

import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Test-only national registry. Reports itself as a live (not simulated) client so the production code path is
 * exercised; each test registers the registry name for the card numbers it uses. Unknown cards are MISMATCHED.
 */
@Configuration
@ConditionalOnProperty(name = "elepay.test.nia-registry", havingValue = "true")
public class TestNiaRegistry {
    public static final Map<String, String> NAMES = new ConcurrentHashMap<>();
    public static volatile boolean simulated = false;

    @Bean
    GhanaCardVerificationService.NiaClient testNiaClient() {
        return new GhanaCardVerificationService.NiaClient() {
            @Override
            public GhanaCardVerificationService.NiaResponse queryNia(String idNumber, String fullName, LocalDate dob) {
                String name = NAMES.get(idNumber);
                return name == null
                        ? new GhanaCardVerificationService.NiaResponse(GhanaCardVerificationService.Status.MISMATCHED, 0, null, null, "unknown")
                        : new GhanaCardVerificationService.NiaResponse(GhanaCardVerificationService.Status.VERIFIED, 100, name, dob, "ok");
            }
            @Override public boolean isSimulated() { return simulated; }
            @Override public String getProviderName() { return "TEST_NIA"; }
        };
    }

    /** A Ghana Card number with a valid check digit, built from nine digits. */
    public static String card(String nineDigits) {
        return "GHA-" + nineDigits + "-" + GhanaCardVerificationService.calculateLuhnCheckDigit(nineDigits);
    }
}
