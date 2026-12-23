package com.elepay.compliance;

import com.elepay.common.AccountHolderName;
import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.common.SecretCodeHasher;
import com.elepay.common.TokenBucketRateLimiter;
import com.elepay.common.VerifiedIdentityName;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ghana Card checks for a person's own sign-in account (e.g. a merchant's founding owner).
 *
 * <p>A registry "VERIFIED" answer only proves the card matches the name typed in, not that the card belongs to
 * this account. So a check counts only when every word of the account's sign-up name (fixed at registration)
 * appears in the registry name, and the first verified card is the account's: a different card afterwards is
 * refused. Otherwise someone who took over an account could verify their own card and have their own name
 * approved for payouts. Simulated checks are recorded but never count.
 */
@Service
public class AccountIdentityVerifications implements VerifiedIdentityName {
    static final String HASH_PURPOSE = "identity-document";

    /** What the person sees: never the card number, and the registry name only masked. */
    public record IdentityStatus(String status, String maskedName, String documentLast3, OffsetDateTime verifiedAt) {}

    private final JdbcClient db;
    private final GhanaCardVerificationService ghanaCards;
    private final SecretCodeHasher hasher;
    private final List<AccountHolderName> accountNames;
    private final TokenBucketRateLimiter attempts;
    private final boolean sharedRequired;

    AccountIdentityVerifications(JdbcClient db, GhanaCardVerificationService ghanaCards, SecretCodeHasher hasher,
                                 List<AccountHolderName> accountNames, StringRedisTemplate redis,
                                 @Value("${elepay.rate-limits.shared-required:false}") boolean sharedRequired) {
        this.db = db;
        this.ghanaCards = ghanaCards;
        this.hasher = hasher;
        this.accountNames = List.copyOf(accountNames);
        // Registry lookups cost money and must not be usable to probe card numbers: 5 per hour per person.
        this.attempts = TokenBucketRateLimiter.perMinute(5, 5.0 / 60.0, redis);
        this.sharedRequired = sharedRequired;
    }

    @Transactional
    public IdentityStatus verifyGhanaCard(String subject, String idNumber, String fullName, LocalDate dateOfBirth) {
        String key = "identity-check:" + Idempotency.sha256(subject);
        if (!(sharedRequired ? attempts.tryAcquireShared(key) : attempts.tryAcquire(key))) {
            throw ApiException.tooManyRequests("Too many identity checks. Try again later.");
        }
        String number = idNumber == null ? "" : idNumber.strip().toUpperCase(Locale.ROOT);
        if (!GhanaCardVerificationService.isValidFormat(number)) {
            throw ApiException.badRequest("invalid_ghana_card_format", "Enter a Ghana Card number such as GHA-123456789-0");
        }
        String accountName = accountNames.stream().map(n -> n.accountHolderName(subject))
                .flatMap(Optional::stream).findFirst()
                .orElseThrow(() -> ApiException.forbidden("Identity checks need an active, verified ELEPAY account"));
        // Serialise one person's checks so two concurrent first checks cannot both become "the" identity.
        db.sql("SELECT pg_advisory_xact_lock(hashtext(:k))::text").param("k", "identity:" + subject).query(String.class).single();

        String documentHash = hasher.hash(HASH_PURPOSE, "ghana_card", number);
        var existing = firstLiveVerified(subject);
        if (existing.isPresent()) {
            if (hasher.matches(existing.get().documentHash(), HASH_PURPOSE, "ghana_card", number, null)) {
                return view(existing.get());
            }
            throw ApiException.conflict("identity_already_verified",
                    "This account already has a verified Ghana Card. Contact support to change it.");
        }

        var nia = ghanaCards.lookup(number, fullName, dateOfBirth);
        String registryName = clean(nia.registryName());
        String status = nia.status().name();
        if ("VERIFIED".equals(status) && (registryName == null || !nameBelongsToAccount(accountName, registryName))) {
            // The card is real but it is not this account holder's (or the registry gave no usable name).
            status = "MISMATCHED";
            registryName = null;
        }
        if (!"VERIFIED".equals(status)) registryName = null;
        var row = new Row(UUID.randomUUID(), subject, documentHash, number.substring(number.length() - 5, number.length() - 2),
                status, registryName, nia.simulated(), nia.provider(), OffsetDateTime.now());
        db.sql("""
                INSERT INTO account_identity_verification
                    (id, subject, document_type, document_hash, document_last3, status, registry_name, simulated, provider, verified_at)
                VALUES (:id, :s, 'ghana_card', :h, :l3, :st, :name, :sim, :p, :at)""")
                .param("id", row.id()).param("s", subject).param("h", documentHash).param("l3", row.documentLast3())
                .param("st", status).param("name", registryName).param("sim", row.simulated())
                .param("p", row.provider()).param("at", row.verifiedAt()).update();
        // Kept as evidence (no exception, which would roll the record back). The card is genuine but it is not
        // this account holder's, so the person is told the names do not match.
        if (nia.status() == GhanaCardVerificationService.Status.VERIFIED && !"VERIFIED".equals(status)) {
            return new IdentityStatus("name_mismatch", null, row.documentLast3(), row.verifiedAt());
        }
        return view(row);
    }

    /** The person's current identity status, for their own dashboard. */
    public IdentityStatus current(String subject) {
        return firstLiveVerified(subject).map(this::view).orElseGet(() -> db.sql("""
                SELECT id, subject, document_hash, document_last3, status, registry_name, simulated, provider, verified_at
                FROM account_identity_verification WHERE subject = :s ORDER BY verified_at DESC LIMIT 1""")
                .param("s", subject).query(AccountIdentityVerifications::row).optional()
                .map(this::view).orElse(new IdentityStatus("not_started", null, null, null)));
    }

    @Override
    public Optional<String> verifiedIdentityName(String subject) {
        return firstLiveVerified(subject).map(Row::registryName).filter(n -> !"REDACTED".equals(n));
    }

    private Optional<Row> firstLiveVerified(String subject) {
        return db.sql("""
                SELECT id, subject, document_hash, document_last3, status, registry_name, simulated, provider, verified_at
                FROM account_identity_verification
                WHERE subject = :s AND status = 'VERIFIED' AND NOT simulated
                ORDER BY verified_at, id LIMIT 1""")
                .param("s", subject).query(AccountIdentityVerifications::row).optional();
    }

    /** Every word of the sign-up name appears in the registry name (registry names often add middle names). */
    static boolean nameBelongsToAccount(String accountName, String registryName) {
        Set<String> registry = words(registryName);
        Set<String> account = words(accountName);
        return !account.isEmpty() && registry.containsAll(account);
    }

    private static Set<String> words(String name) {
        String n = Normalizer.normalize(name == null ? "" : name, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        return Arrays.stream(n.split("[^\\p{L}\\p{N}']+")).filter(w -> !w.isBlank()).collect(Collectors.toSet());
    }

    private static String clean(String name) {
        if (name == null) return null;
        String n = name.replaceAll("(?U)\\s+", " ").strip();
        if (n.isEmpty() || n.length() > 160 || n.codePoints().anyMatch(Character::isISOControl)
                || n.codePoints().noneMatch(Character::isLetter)) return null;
        return n;
    }

    private IdentityStatus view(Row r) {
        String masked = r.registryName() == null || "REDACTED".equals(r.registryName()) ? null
                : Arrays.stream(r.registryName().split(" "))
                    .map(p -> new String(Character.toChars(p.codePointAt(0))) + "***").collect(Collectors.joining(" "));
        String status = "VERIFIED".equals(r.status()) && r.simulated() ? "simulated" : r.status().toLowerCase(Locale.ROOT);
        return new IdentityStatus(status, masked, r.documentLast3(), r.verifiedAt());
    }

    private record Row(UUID id, String subject, String documentHash, String documentLast3, String status,
                       String registryName, boolean simulated, String provider, OffsetDateTime verifiedAt) {}

    private static Row row(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getString("subject"), rs.getString("document_hash"),
                rs.getString("document_last3"), rs.getString("status"), rs.getString("registry_name"),
                rs.getBoolean("simulated"), rs.getString("provider"), rs.getObject("verified_at", OffsetDateTime.class));
    }
}
