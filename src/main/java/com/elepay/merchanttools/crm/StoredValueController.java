package com.elepay.merchanttools.crm;

import com.elepay.common.ApiException;
import com.elepay.identity.KillSwitchService;
import com.elepay.merchanttools.MerchantToolAccess;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import static com.elepay.merchanttools.MerchantToolAccess.Resource.CUSTOMER;

/**
 * Gift cards and store credit hold customer money (stored value). They stay off until the Bank of Ghana confirms
 * ELEPAY's e-money position and the main administrator turns on the "stored-value" licensed module. The route gate
 * blocks these paths while it is off; every handler checks again so no other route can reach them.
 */
@RestController
public class StoredValueController {
    private static final long MAX_PESEWAS = 1_000_000_00L; // GHS 1m per card or credit entry

    private final MerchantToolAccess access;
    private final GiftCardService giftCards;
    private final StoreCreditService storeCredit;
    private final KillSwitchService killSwitches;
    private volatile String defaultCurrency = "GHS";

    public StoredValueController(MerchantToolAccess access, GiftCardService giftCards, StoreCreditService storeCredit,
                                 KillSwitchService killSwitches) {
        this.access = access;
        this.giftCards = giftCards;
        this.storeCredit = storeCredit;
        this.killSwitches = killSwitches;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDefaultCurrency(@org.springframework.beans.factory.annotation.Value("${elepay.currency.default:GHS}") String currency) {
        if (currency != null && !currency.isBlank()) {
            this.defaultCurrency = currency.strip().toUpperCase(java.util.Locale.ROOT);
        }
    }

    private void requireStoredValue() {
        if (!killSwitches.isModuleEnabled("stored-value")) {
            throw ApiException.forbidden("Gift cards and store credit are not available yet");
        }
    }

    public record IssueGiftCardRequest(String cardCode, String pin, long amountPesewas, String recipientName,
                                       String recipientPhone, OffsetDateTime expiresAt) {}

    @PostMapping("/v1/gift-cards/merchant/{merchantId}")
    @Transactional
    public GiftCardService.GiftCardSummary issueGiftCard(@PathVariable UUID merchantId, @RequestBody IssueGiftCardRequest req) {
        requireStoredValue();
        access.manage(merchantId);
        if (req.cardCode() == null || !req.cardCode().matches("[A-Za-z0-9-]{6,32}")) {
            throw ApiException.badRequest("invalid_code", "Gift card code is 6 to 32 letters, digits or -");
        }
        if (req.pin() == null || !req.pin().matches("[0-9]{4,8}")) {
            throw ApiException.badRequest("invalid_pin", "The PIN is 4 to 8 digits");
        }
        if (req.amountPesewas() <= 0 || req.amountPesewas() > MAX_PESEWAS) {
            throw ApiException.badRequest("amount_invalid", "Enter a value between GHS 0.01 and GHS 1,000,000");
        }
        // Every card expires (the balance must be resolved), 12 months by default and at most 5 years out.
        OffsetDateTime expires = req.expiresAt() == null ? OffsetDateTime.now().plusMonths(12) : req.expiresAt();
        if (!expires.isAfter(OffsetDateTime.now()) || expires.isAfter(OffsetDateTime.now().plusYears(5))) {
            throw ApiException.badRequest("invalid_expiry", "The expiry must be in the future and within 5 years");
        }
        if (req.recipientName() != null && req.recipientName().length() > 128
                || req.recipientPhone() != null && req.recipientPhone().length() > 32) {
            throw ApiException.badRequest("invalid_recipient", "Recipient name or phone is too long");
        }
        try {
            return giftCards.issueGiftCard(merchantId, req.cardCode(), req.pin(), req.amountPesewas(), defaultCurrency,
                    req.recipientName(), req.recipientPhone(), expires);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw ApiException.conflict("gift_card_exists", "A gift card with this code already exists");
        }
    }

    public record RedeemGiftCardRequest(String cardCode, String pin, long amountPesewas) {}

    /**
     * Deliberately not @Transactional: the service commits a wrong-PIN count even though the call fails (that is what
     * locks the card after five tries). An outer transaction here would roll that count back and allow PIN guessing.
     */
    @PostMapping("/v1/gift-cards/merchant/{merchantId}/redeem")
    public GiftCardService.RedemptionResult redeemGiftCard(@PathVariable UUID merchantId, @RequestBody RedeemGiftCardRequest req) {
        requireStoredValue();
        access.operate(merchantId);
        if (req.cardCode() == null || !req.cardCode().matches("[A-Za-z0-9-]{6,32}") || req.pin() == null
                || !req.pin().matches("[0-9]{4,8}") || req.amountPesewas() <= 0 || req.amountPesewas() > MAX_PESEWAS) {
            throw ApiException.badRequest("invalid_request", "Enter the card code, PIN and a positive amount");
        }
        try {
            return giftCards.redeemGiftCard(merchantId, req.cardCode(), req.pin(), req.amountPesewas());
        } catch (GiftCardService.InvalidPinException e) {
            throw ApiException.badRequest("invalid_pin", "Wrong gift card PIN");
        } catch (GiftCardService.PinLockedException e) {
            throw new ApiException(org.springframework.http.HttpStatus.LOCKED, "gift_card_locked",
                    "Too many wrong PINs. The card is locked for a while.");
        }
    }

    @GetMapping("/v1/gift-cards/merchant/{merchantId}/{cardCode}")
    public GiftCardService.GiftCardSummary getGiftCard(@PathVariable UUID merchantId, @PathVariable String cardCode) {
        requireStoredValue();
        access.operate(merchantId);
        if (cardCode == null || !cardCode.matches("[A-Za-z0-9-]{6,32}")) throw ApiException.notFound("Gift card not found");
        return giftCards.getGiftCard(merchantId, cardCode)
                .orElseThrow(() -> ApiException.notFound("Gift card not found"));
    }

    @GetMapping("/v1/customers/{customerId}/store-credit")
    public StoreCreditService.StoreCreditSummary storeCreditBalance(@PathVariable UUID customerId) {
        requireStoredValue();
        UUID merchantId = access.operate(CUSTOMER, customerId);
        return storeCredit.getOrCreateAccount(merchantId, customerId);
    }

    public record StoreCreditRequest(long amountPesewas, String reference, String description) {}

    @PostMapping("/v1/customers/{customerId}/store-credit/credit")
    @Transactional
    public StoreCreditService.StoreCreditTransaction addStoreCredit(@PathVariable UUID customerId, @RequestBody StoreCreditRequest req) {
        requireStoredValue();
        UUID merchantId = access.manage(CUSTOMER, customerId);
        validate(req);
        return storeCredit.addCredit(merchantId, customerId, req.amountPesewas(), "CREDIT", req.reference(), req.description());
    }

    @PostMapping("/v1/customers/{customerId}/store-credit/debit")
    @Transactional
    public StoreCreditService.StoreCreditTransaction deductStoreCredit(@PathVariable UUID customerId, @RequestBody StoreCreditRequest req) {
        requireStoredValue();
        UUID merchantId = access.operate(CUSTOMER, customerId);
        validate(req);
        return storeCredit.deductCredit(merchantId, customerId, req.amountPesewas(), req.reference(), req.description());
    }

    private static void validate(StoreCreditRequest req) {
        if (req.amountPesewas() <= 0 || req.amountPesewas() > MAX_PESEWAS) {
            throw ApiException.badRequest("amount_invalid", "Enter a positive amount up to GHS 1,000,000");
        }
        if (req.reference() == null || req.reference().isBlank() || req.reference().length() > 64) {
            throw ApiException.badRequest("reference_required", "Enter a reference (up to 64 characters)");
        }
    }
}
