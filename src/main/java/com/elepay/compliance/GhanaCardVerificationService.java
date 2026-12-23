package com.elepay.compliance;

import com.elepay.common.ApiException;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Ghana Card matching engine (Algorithm 040).
 * Connects to the National Identification Authority (NIA) verification channel,
 * distinguishes simulated from live verification, validates format and check digits,
 * and records auditable verification status.
 */
@Service
public class GhanaCardVerificationService {

    private static final Pattern GHANA_CARD_PATTERN = Pattern.compile("^GHA-(\\d{9})-(\\d)$");

    public enum Status {
        VERIFIED,
        MISMATCHED,
        UNAVAILABLE,
        FAILED
    }

    public record GhanaCardVerificationResult(
            UUID id,
            UUID customerId,
            String idNumber,
            String fullName,
            LocalDate dateOfBirth,
            String gender,
            Status status,
            double confidenceScore,
            boolean simulated,
            String simulationProvider,
            String details
    ) {}

    public interface NiaClient {
        NiaResponse queryNia(String idNumber, String fullName, LocalDate dateOfBirth);
        boolean isSimulated();
        String getProviderName();
    }

    public record NiaResponse(
            Status status,
            double matchScore,
            String nationalRegistryName,
            LocalDate nationalRegistryDob,
            String message
    ) {}

    private final JdbcClient db;
    private final NiaClient niaClient;

    public GhanaCardVerificationService(JdbcClient db) {
        this(db, null);
    }

    @Autowired
    public GhanaCardVerificationService(JdbcClient db, @Autowired(required = false) NiaClient niaClient) {
        this.db = db;
        this.niaClient = niaClient != null ? niaClient : new UnconfiguredNiaClient();
    }

    public static boolean isValidFormat(String idNumber) {
        return com.elepay.common.GhanaCardFormat.isValidFormat(idNumber);
    }

    public GhanaCardVerificationResult verify(UUID customerId, String idNumber, String fullName, LocalDate dateOfBirth, String gender) {
        Objects.requireNonNull(customerId, "customerId cannot be null");
        Objects.requireNonNull(idNumber, "idNumber cannot be null");
        Objects.requireNonNull(fullName, "fullName cannot be null");

        String normalizedId = idNumber.trim().toUpperCase();
        if (!isValidFormat(normalizedId)) {
            throw ApiException.badRequest("invalid_ghana_card_format", "Invalid Ghana Card number format or check digit");
        }

        NiaResponse response = niaClient.queryNia(normalizedId, fullName, dateOfBirth);
        UUID verificationId = UUID.randomUUID();
        boolean isSimulated = niaClient.isSimulated();
        String provider = niaClient.getProviderName();

        GhanaCardVerificationResult result = new GhanaCardVerificationResult(
                verificationId,
                customerId,
                normalizedId,
                fullName,
                dateOfBirth,
                gender,
                response.status(),
                response.matchScore(),
                isSimulated,
                provider,
                response.message()
        );

        if (db != null) {
            try {
                db.sql("""
                    INSERT INTO ghana_card_verification
                    (id, customer_id, id_number, full_name, date_of_birth, gender, status, confidence_score, simulated, simulation_provider, verification_response, verified_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now())
                    """)
                    .params(
                            result.id(),
                            result.customerId(),
                            result.idNumber(),
                            result.fullName(),
                            result.dateOfBirth(),
                            result.gender(),
                            result.status().name(),
                            result.confidenceScore(),
                            result.simulated(),
                            result.simulationProvider(),
                            result.details()
                    )
                    .update();
            } catch (RuntimeException failure) {
                throw new IllegalStateException("Unable to persist identity verification", failure);
            }
        }

        return result;
    }

    /** A registry answer for an account-holder check: the registry's own name, never the name typed in. */
    public record Lookup(Status status, String registryName, boolean simulated, String provider) {}

    /** Queries the registry without writing a customer record. Fails closed (UNAVAILABLE) on any client error. */
    public Lookup lookup(String idNumber, String fullName, LocalDate dateOfBirth) {
        try {
            NiaResponse r = niaClient.queryNia(idNumber, fullName, dateOfBirth);
            Status status = r == null || r.status() == null ? Status.UNAVAILABLE : r.status();
            return new Lookup(status, r == null ? null : r.nationalRegistryName(), niaClient.isSimulated(),
                    niaClient.getProviderName());
        } catch (RuntimeException e) {
            return new Lookup(Status.UNAVAILABLE, null, niaClient.isSimulated(), niaClient.getProviderName());
        }
    }

    public static int calculateLuhnCheckDigit(String number) {
        return com.elepay.common.GhanaCardFormat.calculateLuhnCheckDigit(number);
    }

    /**
     * Production fallback when an official NIA client bean or credentials are not configured.
     * Always fails closed with {@link Status#UNAVAILABLE}.
     */
    public static class UnconfiguredNiaClient implements NiaClient {
        @Override
        public NiaResponse queryNia(String idNumber, String fullName, LocalDate dateOfBirth) {
            return new NiaResponse(
                    Status.UNAVAILABLE,
                    0.0,
                    null,
                    null,
                    "Official National Identification Authority (NIA) client bean or credentials not configured; verification unavailable"
            );
        }

        @Override
        public boolean isSimulated() {
            return false;
        }

        @Override
        public String getProviderName() {
            return "UNCONFIGURED_NIA";
        }
    }

}
