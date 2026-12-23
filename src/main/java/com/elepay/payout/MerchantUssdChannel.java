package com.elepay.payout;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.CustodyMode;
import com.elepay.common.MerchantDailySalesProvider;
import com.elepay.common.PaymentCustody;
import com.elepay.common.References;
import com.elepay.ledger.Ledger;
import com.elepay.merchant.MerchantAccess;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Single-SIM bound merchant earnings and withdrawal operations for the USSD channel.
 *
 * <p>Every operation strictly re-verifies that the merchant is {@code active}, the caller
 * holds the {@code owner} role, and the dialing SIM matches {@code merchant.ussd_withdrawal_phone}.
 * Withdrawals reuse {@link MerchantPayouts#executeWithdrawal} and therefore inherit verified
 * settlement destination allowlisting, OOB confirmation, 24-hour destination cooling-off,
 * velocity ceilings, kill switches, ledger reservation, and idempotency.
 */
@Service
public class MerchantUssdChannel {
    private static final String DEFAULT_TIMEZONE = "Africa/Accra";
    private static final String DEFAULT_COUNTRY_CODE = "233";
    private static final int DEFAULT_NATIONAL_LENGTH = 9;
    private static final ZoneId DEFAULT_ZONE = ZoneId.of(DEFAULT_TIMEZONE);
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("dd MMM HH:mm");
    public static final String NON_CUSTODIAL_NOTICE =
            "Non-custodial stores settle directly to your own mobile money or bank account.";

    private final List<MerchantDailySalesProvider> dailySalesProviders;
    private final MerchantAccess merchantAccess;
    private final MerchantPayouts merchantPayouts;
    private final Payouts payouts;
    private final Ledger ledger;
    private final Audit audit;
    private final PaymentCustody paymentCustody;

    private volatile ZoneId businessZone = DEFAULT_ZONE;
    private volatile String phoneCountryCode = DEFAULT_COUNTRY_CODE;
    private volatile int phoneNationalLength = DEFAULT_NATIONAL_LENGTH;
    private volatile String currencyCode = Ledger.GHS;

    @Autowired(required = false)
    void setLocaleConfig(
            @Value("${elepay.business.timezone:" + DEFAULT_TIMEZONE + "}") String timezone,
            @Value("${elepay.phone.country-code:" + DEFAULT_COUNTRY_CODE + "}") String phoneCountryCode,
            @Value("${elepay.phone.national-length:" + DEFAULT_NATIONAL_LENGTH + "}") int phoneNationalLength,
            @Value("${elepay.currency.default:" + Ledger.GHS + "}") String currencyCode) {
        if (timezone != null && !timezone.isBlank()) {
            this.businessZone = ZoneId.of(timezone.strip());
        }
        if (phoneCountryCode != null && !phoneCountryCode.isBlank()) {
            this.phoneCountryCode = phoneCountryCode.strip();
        }
        if (phoneNationalLength > 0) {
            this.phoneNationalLength = phoneNationalLength;
        }
        if (currencyCode != null && !currencyCode.isBlank()) {
            this.currencyCode = currencyCode.strip().toUpperCase(Locale.ROOT);
        }
    }

    MerchantUssdChannel(List<MerchantDailySalesProvider> dailySalesProviders, MerchantAccess merchantAccess,
                        MerchantPayouts merchantPayouts, Payouts payouts, Ledger ledger, Audit audit,
                        PaymentCustody paymentCustody) {
        this.dailySalesProviders = dailySalesProviders == null ? List.of() : List.copyOf(dailySalesProviders);
        this.merchantAccess = merchantAccess;
        this.merchantPayouts = merchantPayouts;
        this.payouts = payouts;
        this.ledger = ledger;
        this.audit = audit;
        this.paymentCustody = paymentCustody;
    }

    public record BoundMerchant(UUID id, String tradingName, String merchantCode,
                                OffsetDateTime coolingOffUntil, CustodyMode custodyMode) {
        public boolean isCoolingOff(OffsetDateTime now) {
            return coolingOffUntil != null && coolingOffUntil.isAfter(now);
        }

        public boolean isNonCustodial() {
            return custodyMode != null && !custodyMode.isCustodial();
        }
    }

    public record EarningsSummary(UUID merchantId, String tradingName, long availablePesewas,
                                  long pendingPesewas, long reservedPesewas, long todaySalesPesewas,
                                  int todaySalesCount, boolean nonCustodial) {}

    public record VerifiedDestination(UUID id, String type, String network, String accountName,
                                      String maskedAccount, String displayLabel) {}

    public record RecentWithdrawal(String reference, long amountPesewas, String status,
                                   String maskedDestination, OffsetDateTime createdAt) {}

    public record WithdrawalResult(String reference, long amountPesewas, String status,
                                   String maskedDestination) {}

    /**
     * Lists ONLY active merchants where {@code ussd_withdrawal_phone == msisdn} AND {@code subject}
     * holds the {@code owner} role.
     */
    public List<BoundMerchant> listBoundMerchants(String subject, String msisdn) {
        String normalized = safeMsisdn(msisdn);
        if (subject == null || subject.isBlank() || normalized == null) {
            return List.of();
        }
        return merchantAccess.activeUssdBoundMerchants(subject, normalized).stream()
                .map(m -> new BoundMerchant(m.id(), m.tradingName(), m.merchantCode(),
                        m.coolingOffUntil(), paymentCustody.modeFor(m.id())))
                .toList();
    }

    /** Current threshold (in minor units) at or above which payouts require dual control in web/app. */
    public long largePayoutThresholdPesewas() {
        return merchantPayouts.largePayoutPesewas();
    }

    /** The merchant's payouts on every channel in the large payout window, which the USSD cap counts against. */
    public long ussdDailyUsedPesewas(UUID merchantId) {
        return merchantPayouts.recentOutflowPesewas(merchantId);
    }

    /** Re-verifies single-SIM + active owner binding and returns balances plus business-day today's sales. */
    public EarningsSummary earningsSummary(UUID merchantId, String subject, String msisdn) {
        var bound = requireBoundMerchant(merchantId, subject, msisdn);
        boolean nonCustodial = !paymentCustody.isCustodial(merchantId);
        long available = ledger.balance(Ledger.code("merchant", merchantId, "available", currencyCode));
        long pending = ledger.balance(Ledger.code("merchant", merchantId, "pending", currencyCode));
        long reserved = ledger.balance(Ledger.code("merchant", merchantId, "reserved", currencyCode));

        ZoneId zone = businessZone;
        LocalDate today = LocalDate.now(zone);
        OffsetDateTime dayStart = today.atStartOfDay(zone).toOffsetDateTime();
        OffsetDateTime dayEnd = today.plusDays(1).atStartOfDay(zone).toOffsetDateTime();

        long todayTotal = 0L;
        int todayCount = 0;
        for (MerchantDailySalesProvider provider : dailySalesProviders) {
            MerchantDailySalesProvider.DailySales part = provider.paidSales(merchantId, dayStart, dayEnd);
            todayTotal = Math.addExact(todayTotal, part.amountPesewas());
            todayCount = Math.addExact(todayCount, part.count());
        }

        return new EarningsSummary(merchantId, bound.tradingName(), available, pending, reserved,
                todayTotal, todayCount, nonCustodial);
    }

    /**
     * Re-verifies binding and returns ONLY destinations that are active, verified, OOB-confirmed,
     * and past their 24-hour cooling-off period.
     */
    public List<VerifiedDestination> verifiedDestinations(UUID merchantId, String subject, String msisdn) {
        requireBoundMerchant(merchantId, subject, msisdn);
        String cc = phoneCountryCode;
        int nl = phoneNationalLength;
        return merchantAccess.verifiedDestinations(merchantId).stream()
                .map(d -> {
                    String masked = maskAccountNumber(d.type(), d.accountNumber(), cc, nl);
                    String name = (d.verifiedName() != null && !d.verifiedName().isBlank())
                            ? d.verifiedName() : d.accountName();
                    return new VerifiedDestination(d.id(), d.type(), d.network(), name, masked,
                            formatDestinationLabel(d.network(), masked));
                })
                .toList();
    }

    /** Re-verifies binding and returns the last {@code limit} merchant withdrawals. */
    public List<RecentWithdrawal> recentWithdrawals(UUID merchantId, String subject, String msisdn, int limit) {
        requireBoundMerchant(merchantId, subject, msisdn);
        int capped = Math.max(1, Math.min(limit, 10));
        String cc = phoneCountryCode;
        int nl = phoneNationalLength;
        return payouts.withdrawalsForOwner("merchant", merchantId).stream()
                .limit(capped)
                .map(p -> new RecentWithdrawal(
                        p.reference(),
                        p.amount(),
                        p.status(),
                        formatDestinationLabel(p.destination().network(),
                                maskAccountNumber(p.destination().type(), p.destination().accountNumber(), cc, nl)),
                        p.createdAt()))
                .toList();
    }

    /**
     * Executes a single-SIM owner-bound merchant withdrawal through {@link MerchantPayouts#executeWithdrawal}.
     */
    public WithdrawalResult withdraw(UUID merchantId, String subject, String msisdn,
                                     UUID destinationId, long amountPesewas, String idempotencyKey) {
        var bound = requireBoundMerchant(merchantId, subject, msisdn);
        if (bound.coolingOffUntil() != null && bound.coolingOffUntil().isAfter(OffsetDateTime.now())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ussd_sim_cooling_off",
                    "USSD withdrawals are locked during SIM change cooling-off until "
                            + formatBusinessTime(bound.coolingOffUntil()) + ".");
        }
        if (!paymentCustody.isCustodial(merchantId)) {
            throw ApiException.unprocessable(PaymentCustody.ERROR_CODE, NON_CUSTODIAL_NOTICE);
        }
        if (amountPesewas <= 0) {
            throw ApiException.badRequest("invalid_amount", "Withdrawal amount must be positive.");
        }
        long largePayout = merchantPayouts.largePayoutPesewas();
        if (amountPesewas >= largePayout) {
            throw new ApiException(HttpStatus.FORBIDDEN, "large_payout_requires_web_approval",
                    "Withdrawals of " + formatAmount(largePayout)
                            + " or more require approval in the ELEPAY app or web dashboard.");
        }
        Payouts.Batch batch = merchantPayouts.executeWithdrawal(
                merchantId,
                idempotencyKey,
                new MerchantPayouts.Withdrawal(amountPesewas, destinationId),
                "ussd:" + subject);
        if (batch.items() == null || batch.items().isEmpty()) {
            throw ApiException.conflict("withdrawal_failed", "Withdrawal could not be created.");
        }
        Payouts.Payout item = batch.items().get(0);
        String maskedDest = formatDestinationLabel(item.destination().network(),
                maskAccountNumber(item.destination().type(), item.destination().accountNumber(),
                        phoneCountryCode, phoneNationalLength));
        audit.record("ussd:" + subject, "merchant.ussd_withdrawal", "merchant:" + merchantId, Map.of(
                "payout", item.reference(),
                "batch", batch.reference(),
                "amount", amountPesewas,
                "destinationId", destinationId.toString(),
                "status", item.status()));
        return new WithdrawalResult(item.reference(), item.amount(), item.status(), maskedDest);
    }

    private MerchantAccess.UssdBoundMerchant requireBoundMerchant(UUID merchantId, String subject, String msisdn) {
        String normalized = safeMsisdn(msisdn);
        if (normalized == null) {
            throw ApiException.forbidden("This phone is not authorized for this business.");
        }
        return merchantAccess.findActiveUssdBoundMerchant(merchantId, subject, normalized)
                .orElseThrow(() -> ApiException.forbidden("This phone is not authorized for this business."));
    }

    private static String safeMsisdn(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return References.msisdn(raw);
        } catch (ApiException e) {
            return null;
        }
    }

    public static String maskAccountNumber(String type, String accountNumber) {
        return maskAccountNumber(type, accountNumber, DEFAULT_COUNTRY_CODE, DEFAULT_NATIONAL_LENGTH);
    }

    public static String maskAccountNumber(String type, String accountNumber, String countryCode, int nationalLength) {
        if (accountNumber == null || accountNumber.isBlank()) {
            return "****";
        }
        String digits = accountNumber.strip();
        if ("momo".equalsIgnoreCase(type)
                && countryCode != null && !countryCode.isBlank()
                && nationalLength >= 6
                && digits.startsWith(countryCode)
                && digits.length() == countryCode.length() + nationalLength) {
            String local = "0" + digits.substring(countryCode.length());
            return local.substring(0, 3) + "***" + local.substring(local.length() - 4);
        }
        if (digits.length() <= 4) {
            return "****";
        }
        if (digits.length() <= 7) {
            return "***" + digits.substring(digits.length() - 4);
        }
        return digits.substring(0, 3) + "***" + digits.substring(digits.length() - 4);
    }

    public static String formatDestinationLabel(String network, String maskedAccount) {
        String net = network == null ? "" : network.strip().toUpperCase(Locale.ROOT);
        return net.isEmpty() ? maskedAccount : net + " " + maskedAccount;
    }

    public String formatBusinessTime(OffsetDateTime time) {
        return formatTime(time, businessZone);
    }

    public static String formatAccraTime(OffsetDateTime time) {
        return formatTime(time, DEFAULT_ZONE);
    }

    private static String formatTime(OffsetDateTime time, ZoneId zone) {
        var zoned = time.atZoneSameInstant(zone);
        return zoned.format(TIME_FORMAT) + " " + zoned.format(DateTimeFormatter.ofPattern("z"));
    }

    private String formatAmount(long minorUnits) {
        return "%s %d.%02d".formatted(currencyCode, minorUnits / 100, minorUnits % 100);
    }
}
