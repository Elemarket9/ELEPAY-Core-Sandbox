package com.elepay.merchanttools.crm;

import com.elepay.common.ApiException;
import com.elepay.merchanttools.MerchantToolAccess;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import static com.elepay.merchanttools.MerchantToolAccess.Resource.COUPON;

/**
 * Discount coupons. A coupon only lowers what the customer pays at the merchant; it holds no customer money,
 * so unlike gift cards and store credit it needs no stored-value approval.
 */
@RestController
@RequestMapping("/v1/coupons")
public class CouponController {
    private static final long MAX_PESEWAS = 1_000_000_000_00L; // GHS 1bn: far above any real basket

    private final MerchantToolAccess access;
    private final CouponEngineService coupons;

    public CouponController(MerchantToolAccess access, CouponEngineService coupons) {
        this.access = access;
        this.coupons = coupons;
    }

    @GetMapping("/merchant/{merchantId}")
    public List<CouponEngineService.CouponDefinition> listCoupons(@PathVariable UUID merchantId) {
        access.view(merchantId);
        return coupons.listCoupons(merchantId);
    }

    /**
     * @param discountValue basis points for PERCENTAGE (1-10000, 10000 = 100%), pesewas for FIXED_AMOUNT
     * @param usageLimit    total redemptions allowed; 0 for unlimited
     */
    public record CreateCouponRequest(UUID merchantId, String code, String discountType, Long discountValue,
                                      Long minOrderPesewas, Long maxDiscountPesewas, Integer usageLimit,
                                      OffsetDateTime startsAt, OffsetDateTime expiresAt) {
        long value() { return discountValue == null ? 0 : discountValue; }
        long minOrder() { return minOrderPesewas == null ? 0 : minOrderPesewas; }
        long maxDiscount() { return maxDiscountPesewas == null ? 0 : maxDiscountPesewas; }
        int limit() { return usageLimit == null ? 0 : usageLimit; }
    }

    @PostMapping
    @Transactional
    public CouponEngineService.CouponDefinition createCoupon(@RequestBody CreateCouponRequest req) {
        access.manage(req.merchantId());
        String code = req.code() == null ? "" : req.code().strip();
        if (!code.matches("[A-Za-z0-9_-]{3,32}")) {
            throw ApiException.badRequest("invalid_code", "Use 3 to 32 letters, digits, - or _ for the coupon code");
        }
        CouponEngineService.DiscountType type;
        try {
            type = CouponEngineService.DiscountType.valueOf(String.valueOf(req.discountType()).toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("invalid_discount_type", "Discount type must be PERCENTAGE or FIXED_AMOUNT");
        }
        if (type == CouponEngineService.DiscountType.PERCENTAGE && (req.value() < 1 || req.value() > 10_000)) {
            throw ApiException.badRequest("invalid_discount", "A percentage discount is 1 to 10000 basis points (0.01% to 100%)");
        }
        if (type == CouponEngineService.DiscountType.FIXED_AMOUNT && (req.value() < 1 || req.value() > MAX_PESEWAS)) {
            throw ApiException.badRequest("invalid_discount", "A fixed discount must be a positive amount in pesewas");
        }
        if (req.minOrder() < 0 || req.minOrder() > MAX_PESEWAS
                || req.maxDiscount() < 0 || req.maxDiscount() > MAX_PESEWAS || req.limit() < 0) {
            throw ApiException.badRequest("invalid_limits", "Minimum order, maximum discount and usage limit cannot be negative");
        }
        OffsetDateTime starts = req.startsAt() == null ? OffsetDateTime.now() : req.startsAt();
        if (req.expiresAt() == null || !req.expiresAt().isAfter(starts)) {
            throw ApiException.badRequest("invalid_dates", "The coupon must expire after it starts");
        }
        if (coupons.codeExists(req.merchantId(), code)) {
            throw ApiException.conflict("coupon_exists", "A coupon with this code already exists");
        }
        return coupons.createCoupon(req.merchantId(), code, type, req.value(), req.minOrder(),
                req.maxDiscount(), req.limit(), starts, req.expiresAt());
    }

    public record RedeemRequest(String code, long orderAmountPesewas) {}

    /** Applies a coupon to an order and counts one use. An invalid coupon returns isValid=false, not an error. */
    @PostMapping("/merchant/{merchantId}/redeem")
    @Transactional
    public CouponEngineService.CouponApplicationResult redeemCoupon(@PathVariable UUID merchantId, @RequestBody RedeemRequest req) {
        access.operate(merchantId);
        if (req.code() == null || req.code().isBlank() || req.code().length() > 32) {
            throw ApiException.badRequest("invalid_code", "Enter the coupon code");
        }
        if (req.orderAmountPesewas() <= 0 || req.orderAmountPesewas() > MAX_PESEWAS) {
            throw ApiException.badRequest("amount_invalid", "Order amount must be positive");
        }
        return coupons.applyCoupon(merchantId, req.code().strip(), req.orderAmountPesewas());
    }

    @PostMapping("/{couponId}/deactivate")
    @Transactional
    public Map<String, Object> deactivateCoupon(@PathVariable UUID couponId) {
        UUID merchantId = access.manage(COUPON, couponId);
        return Map.of("id", couponId, "active", !coupons.deactivate(merchantId, couponId));
    }
}
