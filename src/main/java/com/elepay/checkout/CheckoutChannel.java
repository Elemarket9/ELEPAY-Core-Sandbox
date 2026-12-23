package com.elepay.checkout;

import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.identity.KillSwitchService;
import com.elepay.merchant.MerchantAccess;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Merchant-code payments from a wallet for channels such as USSD. */
@Service
public class CheckoutChannel {
    private final CheckoutService checkouts;
    private final MerchantAccess merchants;
    private final Idempotency idempotency;
    private final TransactionTemplate tx;
    private final KillSwitchService switches;

    CheckoutChannel(CheckoutService checkouts, MerchantAccess merchants, Idempotency idempotency,
                    PlatformTransactionManager tm, KillSwitchService switches) {
        this.checkouts = checkouts;
        this.merchants = merchants;
        this.idempotency = idempotency;
        this.tx = new TransactionTemplate(tm);
        this.switches = switches;
    }

    public record Payment(String reference, String merchant, long subtotal, long fee, long total, String status) {}

    /** The name behind a merchant code, refused while operations has checkout switched off. */
    public Optional<String> payableMerchantName(String code) {
        requireCheckoutOn();
        return merchants.findByCode(code).filter(m -> m.status().equals("active")).map(MerchantAccess.Merchant::tradingName);
    }

    public long walletFee(long amount) {
        return checkouts.customerFee("wallet", amount);
    }

    /**
     * The web and app checkout routes are stopped by URL when operations switches checkout off. A channel does not
     * use those URLs, so it has to ask.
     */
    private void requireCheckoutOn() {
        if (!switches.isModuleEnabled(KillSwitchService.CHECKOUT)) {
            throw ApiException.conflict("payment_unavailable", "Merchant payments are unavailable right now. You were not charged.");
        }
    }

    /**
     * Creates and pays a merchant-code checkout exactly once per idempotency key. {@code approvedTotal} is what the
     * customer was shown; if the fee has changed since, nothing is charged.
     */
    public Payment payMerchantCode(UUID customer, String channelSubject, String code, long amount, long approvedTotal,
                                   String key) {
        var merchant = merchants.findByCode(code).filter(m -> m.status().equals("active"))
                .orElseThrow(() -> ApiException.notFound("No active merchant uses this code"));
        return tx.execute(s -> idempotency.execute("channel-merchant-pay:" + customer, key,
                Map.of("code", code, "amount", amount), Payment.class, () -> {
                    requireCheckoutOn();
                    long expectedTotal = Math.addExact(amount, walletFee(amount));
                    if (expectedTotal != approvedTotal) {
                        throw ApiException.conflict("amount_changed", "The total changed. Dial again to review it.");
                    }
                    var c = checkouts.create(merchant.id(), null, null,
                            List.of(new CheckoutService.AllocationRequest(merchant.id(), "sale", amount, "USSD payment")),
                            "USSD payment", 15, channelSubject);
                    checkouts.noteChannel(c.reference(), "MOBILE_USSD");
                    var paid = checkouts.payWithWallet(c.reference(), customer);
                    if (paid.total() != approvedTotal) {
                        throw ApiException.conflict("amount_changed", "The total changed. Dial again to review it.");
                    }
                    return new Payment(c.reference(), merchant.tradingName(), paid.subtotal(), paid.fee(), paid.total(), paid.status());
                }));
    }
}
