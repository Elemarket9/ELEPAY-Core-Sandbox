package com.elepay.checkout;

import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.common.MomoNetworks;
import com.elepay.common.References;
import com.elepay.identity.KillSwitchService;
import com.elepay.ledger.Ledger;
import com.elepay.merchant.MerchantAccess;
import com.elepay.rails.RailTransactions;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Bill-specific USSD entry to the normal checkout rail, not a second settlement path. */
@Service
public class UssdBillPayments {
    private final CheckoutService checkouts;
    private final MerchantAccess merchants;
    private final RailTransactions rails;
    private final KillSwitchService switches;
    private final JdbcClient db;
    private final Idempotency idempotency;
    private final TransactionTemplate tx;
    private final boolean enabled;
    private final String shortCode;
    private final String publicBase;
    private final Set<String> networks;

    UssdBillPayments(CheckoutService checkouts, MerchantAccess merchants, RailTransactions rails,
                     KillSwitchService switches, JdbcClient db, Idempotency idempotency,
                     PlatformTransactionManager transactions,
                     @Value("${elepay.ussd.merchant-bills.enabled:false}") boolean enabled,
                     @Value("${elepay.ussd.merchant-bills.short-code:}") String shortCode,
                     @Value("${elepay.ussd.merchant-bills.secret:}") String gatewaySecret,
                     @Value("${elepay.public-base-url}") String publicBase,
                     @Value(MomoNetworks.COLLECTION) String networks) {
        this.checkouts = checkouts;
        this.merchants = merchants;
        this.rails = rails;
        this.switches = switches;
        this.db = db;
        this.idempotency = idempotency;
        this.tx = new TransactionTemplate(transactions);
        this.enabled = enabled;
        this.shortCode = shortCode.trim();
        this.publicBase = publicBase;
        this.networks = MomoNetworks.parse(networks);
        if (enabled && (!this.shortCode.matches("[0-9]{3,6}") || gatewaySecret.isBlank())) {
            throw new IllegalArgumentException("Merchant bill USSD requires a 3–6 digit shortcode and its gateway secret");
        }
    }

    /**
     * What the till shows or prints: the dial code, merchant and bill codes, the full direct-dial string the
     * gateway can accept, and when the bill stops being payable by USSD.
     */
    public record DialDetails(String billCode, String merchantExtension, String dialCode, String directDial,
                              OffsetDateTime payableUntil) {}

    private CheckoutConfigService config = new CheckoutConfigService();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setConfig(CheckoutConfigService config) { this.config = config; }

    /** Show the direct-dial string only after every enabled carrier has been verified to pass it through. */
    @Value("${elepay.ussd.merchant-bills.direct-dial-verified:false}")
    private boolean directDialVerified;
    public record Bill(String merchant, long subtotal, long fee, long total, String status) {}

    public boolean enabled() { return enabled; }

    public List<String> availableNetworks() {
        return networks.stream().filter(n -> rails.available("charge", "momo", n)).toList();
    }

    private boolean newPaymentsAllowed() {
        return enabled && switches.isOptionalModuleLoaded("ussd") && switches.isModuleEnabled("ussd")
                && switches.isModuleEnabled("pos") && switches.isModuleEnabled(KillSwitchService.POS_ELEPAY_TENDERS)
                && switches.isModuleEnabled(KillSwitchService.CHECKOUT)
                && switches.isModuleEnabled(KillSwitchService.MOBILE_MONEY_COLLECTIONS);
    }

    public boolean offeredAtTill() { return newPaymentsAllowed() && !availableNetworks().isEmpty(); }

    /** Called inside the authorized whole-bill POS transaction; never creates a second checkout. */
    public DialDetails issue(String reference, UUID merchantId) {
        if (!offeredAtTill()) return null;
        return tx.execute(s -> {
            var merchant = merchants.find(merchantId).filter(m -> "active".equals(m.status())).orElse(null);
            if (merchant == null || merchant.merchantCode() == null || !merchant.merchantCode().matches("[0-9]{6}")) return null;
            var c = checkouts.load(reference, true);
            if (!merchantId.equals(c.collectorId()) || !Ledger.GHS.equals(c.currency())) return null;
            var existing = db.sql("SELECT bill_code FROM ussd_pos_bill_code WHERE checkout_id = :id")
                    .param("id", c.id()).query(String.class).optional();
            if (!"open".equals(c.status()) || !c.expiresAt().isAfter(OffsetDateTime.now())) {
                return existing.map(code -> dial(code, merchant.merchantCode(), c.expiresAt())).orElse(null);
            }
            // A bill code may be printed and paid at the table later, so keep the bill payable for the USSD window.
            OffsetDateTime until = db.sql("""
                    UPDATE checkout SET expires_at = GREATEST(expires_at, now() + make_interval(mins => :minutes))
                    WHERE id = :id AND status = 'open' RETURNING expires_at""")
                    .param("minutes", config.ussdBillExpiryMinutes()).param("id", c.id())
                    .query(OffsetDateTime.class).optional().orElse(c.expiresAt());
            if (existing.isPresent()) return dial(existing.get(), merchant.merchantCode(), until);
            for (int attempts = 0; attempts < 5; attempts++) {
                String code = References.digits(12);
                if (db.sql("INSERT INTO ussd_pos_bill_code(checkout_id,bill_code) VALUES (:id,:c) ON CONFLICT DO NOTHING")
                        .param("id", c.id()).param("c", code).update() == 1) return dial(code, merchant.merchantCode(), until);
            }
            throw new IllegalStateException("Unable to allocate a bill code");
        });
    }

    private DialDetails dial(String code, String extension, OffsetDateTime until) {
        // The till leads with the root dial code; the direct string is shown as a shortcut once carriers pass it through.
        return new DialDetails(code, extension, "*" + shortCode + "#",
                directDialVerified ? "*" + shortCode + "*" + extension + "*" + code + "#" : null, until);
    }

    /** The configured shortcode, so a gateway's full dial string can be told apart from the codes in it. */
    public String shortCode() { return shortCode; }

    public Bill lookup(String extension, String billCode) {
        var c = matchingCheckout(extension, billCode, false);
        return view(c);
    }

    private CheckoutService.Checkout matchingCheckout(String extension, String billCode, boolean lock) {
        if (!enabled || extension == null || !extension.matches("[0-9]{6}")
                || billCode == null || !billCode.matches("[1-9][0-9]{11}")) throw unavailable();
        var merchant = merchants.findByCode(extension).filter(m -> "active".equals(m.status())).orElseThrow(UssdBillPayments::unavailable);
        var id = db.sql("""
                SELECT c.id FROM ussd_pos_bill_code b JOIN checkout c ON c.id=b.checkout_id
                WHERE b.bill_code=:code AND c.collector_id=:merchant
                """).param("code", billCode).param("merchant", merchant.id()).query(UUID.class)
                .optional().orElseThrow(UssdBillPayments::unavailable);
        return checkouts.load(id, lock);
    }

    private static ApiException unavailable() {
        return ApiException.notFound("Bill not found. Check both codes and dial again.");
    }

    private Bill view(CheckoutService.Checkout c) {
        long fee = "paid".equals(c.status()) || "processing".equals(c.status())
                ? c.customerFee() : checkouts.customerFee("momo", c.subtotal());
        String status = "open".equals(c.status()) && !c.expiresAt().isAfter(OffsetDateTime.now()) ? "expired" : c.status();
        return new Bill(c.collectorName(), c.subtotal(), fee, Math.addExact(c.subtotal(), fee), status);
    }

    public Bill pay(String extension, String billCode, String phone, String network, long approvedTotal, String key) {
        String msisdn = References.msisdn(phone);
        record Started(String reference, UUID railTx) {}
        Started started = tx.execute(s -> {
            var c = matchingCheckout(extension, billCode, true);
            if (!"open".equals(c.status())) return new Started(c.reference(), null);
            if (!newPaymentsAllowed() || !availableNetworks().contains(network)) {
                throw ApiException.conflict("payment_unavailable", "This mobile money option is unavailable. No new charge was started.");
            }
            if (view(c).total() != approvedTotal) {
                throw ApiException.conflict("amount_changed", "The total changed. Dial again to review it.");
            }
            var payment = idempotency.execute("ussd-bill:" + c.id(), key,
                    Map.of("phone", msisdn, "network", network, "total", approvedTotal),
                    CheckoutService.PaymentResult.class, () -> {
                        checkouts.noteChannel(c.reference(), "MOBILE_USSD");
                        return checkouts.startQuotedMomoPayment(c.reference(), msisdn, network,
                                publicBase + "/pay/" + c.reference(), approvedTotal);
                    });
            return new Started(c.reference(), payment.attemptId() == null ? null : checkouts.railTxOf(payment.attemptId()));
        });
        if (started.railTx() != null) {
            try {
                rails.submit(started.railTx());
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(UssdBillPayments.class).warn(
                        "USSD bill rail submit deferred for checkout {} (railTx={}): {}",
                        started.reference(), started.railTx(), e.getMessage());
            }
        }
        return view(checkouts.load(started.reference(), false));
    }
}
