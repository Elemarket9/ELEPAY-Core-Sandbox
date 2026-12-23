package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import com.elepay.operations.DeviceEvents;
import com.elepay.common.Idempotency;
import com.elepay.merchant.MerchantAccess;
import com.elepay.merchanttools.MerchantToolAccess;
import com.elepay.merchanttools.restaurant.RestaurantTableService;
import static com.elepay.merchanttools.MerchantToolAccess.Resource.*;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/pos")
public class PosController {
    private final MerchantToolAccess access;
    private final Idempotency idempotency;
    private final PosTerminalService terminalService;
    private final PosCashierService cashierService;
    private final PosTenderPolicy tenderPolicy;
    private final PosCartService cartService;
    private final PosOrderService orderService;
    private final PosVoidDiscountService voidDiscountService;
    private final PosSplitBillService splitBillService;
    private final PosReceiptService receiptService;
    private final PosOfflineSyncService syncService;
    private final DeviceEvents deviceEvents;
    private final MerchantAccess merchants;
    private final RestaurantTableService tableService;
    private final com.elepay.common.Audit audit;

    public PosController(
            MerchantToolAccess access,
            Idempotency idempotency,
            PosTerminalService terminalService,
            PosCashierService cashierService,
            PosTenderPolicy tenderPolicy,
            PosCartService cartService,
            PosOrderService orderService,
            PosVoidDiscountService voidDiscountService,
            PosSplitBillService splitBillService,
            PosReceiptService receiptService,
            PosOfflineSyncService syncService,
            DeviceEvents deviceEvents,
            MerchantAccess merchants,
            RestaurantTableService tableService,
            com.elepay.common.Audit audit
    ) {
        this.access = access;
        this.idempotency = idempotency;
        this.terminalService = terminalService;
        this.cashierService = cashierService;
        this.tenderPolicy = tenderPolicy;
        this.cartService = cartService;
        this.orderService = orderService;
        this.voidDiscountService = voidDiscountService;
        this.splitBillService = splitBillService;
        this.receiptService = receiptService;
        this.syncService = syncService;
        this.deviceEvents = deviceEvents;
        this.merchants = merchants;
        this.tableService = tableService;
        this.audit = audit;
    }

    private static String actor() {
        return com.elepay.identity.Actor.current().subject();
    }

    // Terminal endpoints
    public record RegisterTerminalRequest(UUID merchantId, UUID branchId, String serialNumber, String model,
                                          String city, String region, String country, String address, String location,
                                          String latitude, String longitude, String connectionType, String manufacturer,
                                          Integer manufactureYear, String deviceName, String deviceDescription) {}

    @PostMapping("/terminals/register")
    public PosTerminalService.RegisteredTerminal registerTerminal(@RequestBody RegisterTerminalRequest req) {
        access.manage(req.merchantId());
        access.branch(req.merchantId(), req.branchId());
        return terminalService.registerTerminalWithPairingCode(req.merchantId(), req.branchId(), req.serialNumber(), req.model(),
                new PosTerminalService.RegulatoryProfile(req.city(), req.region(), req.country(), req.address(),
                        req.location(), req.latitude(), req.longitude(), req.connectionType(), req.manufacturer(),
                        req.manufactureYear(), req.deviceName(), req.deviceDescription()));
    }

    public record DeviceEventRequest(String health, String status, String description) {}

    @PostMapping("/terminals/{terminalId}/events")
    public DeviceEvents.Event terminalEvent(@PathVariable UUID terminalId, @RequestBody DeviceEventRequest req) {
        // Paired terminals (pos_live keys, COLLECT scope) report their own health: operate, not manage.
        var caller = access.operateAccess(com.elepay.merchanttools.MerchantToolAccess.Resource.TERMINAL, terminalId);
        access.requireTerminal(caller, terminalId);
        var terminal = terminalService.getTerminal(terminalId).orElseThrow(() -> ApiException.notFound("Terminal not found"));
        access.requireBranch(caller, terminal.branchId());
        return deviceEvents.record(terminalId, terminal.id().toString(), req.health(), req.status(),
                req.description(), null);
    }

    @PutMapping("/terminals/{terminalId}/regulatory")
    public PosTerminalService.PosTerminal saveRegulatory(@PathVariable UUID terminalId,
                                                         @RequestBody PosTerminalService.RegulatoryProfile profile) {
        access.manage(com.elepay.merchanttools.MerchantToolAccess.Resource.TERMINAL, terminalId);
        return terminalService.saveRegulatory(terminalId, profile);
    }

    public record PairTerminalRequest(
            String serialNumber,
            String pairingCode,
            String hardwareFingerprint,
            String merchantCode,
            String attestationPublicKey,
            String attestationChallenge,
            String attestationSignature,
            String keyAlgorithm
    ) {
        public PairTerminalRequest(String serialNumber, String pairingCode, String hardwareFingerprint) {
            this(serialNumber, pairingCode, hardwareFingerprint, null, null, null, null, null);
        }
    }

    @PostMapping("/terminals/pair")
    public PosTerminalService.PairingResult pairTerminal(@RequestBody PairTerminalRequest req) {
        var terminal = terminalService.findBySerialNumber(req.serialNumber()).orElseThrow(() -> ApiException.notFound("Terminal not found"));
        access.manage(terminal.merchantId());
        boolean hasAttestation = (req.attestationPublicKey() != null && !req.attestationPublicKey().isBlank())
                || (req.attestationSignature() != null && !req.attestationSignature().isBlank())
                || (req.attestationChallenge() != null && !req.attestationChallenge().isBlank())
                || (req.keyAlgorithm() != null && !req.keyAlgorithm().isBlank());
        if (hasAttestation) {
            String merchantCode = (req.merchantCode() != null && !req.merchantCode().isBlank())
                    ? req.merchantCode().trim()
                    : merchants.find(terminal.merchantId()).map(MerchantAccess.Merchant::merchantCode).orElse(null);
            String expectedChallenge = "pos-pair:" + merchantCode + ":" + req.serialNumber() + ":" + (req.pairingCode() == null ? "" : req.pairingCode());
            if (req.attestationChallenge() != null && !req.attestationChallenge().isBlank()
                    && !expectedChallenge.equals(req.attestationChallenge())) {
                throw ApiException.badRequest("invalid_attestation_challenge", "Attestation challenge does not match expected pairing payload");
            }
            return terminalService.pairTerminal(
                    merchantCode,
                    req.serialNumber(),
                    req.pairingCode(),
                    req.hardwareFingerprint(),
                    req.attestationPublicKey(),
                    req.keyAlgorithm(),
                    req.attestationSignature()
            );
        }
        return terminalService.pairTerminal(req.serialNumber(), req.pairingCode(), req.hardwareFingerprint());
    }

    /** New pairing code for an expired or locked code, or to move the till to a replacement device. */
    @PostMapping("/terminals/{terminalId}/pairing-code")
    public PosTerminalService.RegisteredTerminal reissuePairingCode(@PathVariable UUID terminalId) {
        UUID merchantId = access.manage(com.elepay.merchanttools.MerchantToolAccess.Resource.TERMINAL, terminalId);
        return terminalService.reissuePairingCode(merchantId, terminalId);
    }

    /** Retires a lost, broken or replaced till. */
    @PostMapping("/terminals/{terminalId}/retire")
    public PosTerminalService.PosTerminal retireTerminal(@PathVariable UUID terminalId) {
        UUID merchantId = access.manage(com.elepay.merchanttools.MerchantToolAccess.Resource.TERMINAL, terminalId);
        return terminalService.retire(merchantId, terminalId);
    }

    @GetMapping("/terminals/merchant/{merchantId}")
    public List<PosTerminalService.PosTerminal> listTerminals(@PathVariable UUID merchantId) {
        var caller = access.viewAccess(merchantId);
        List<PosTerminalService.PosTerminal> terminals = terminalService.listTerminals(merchantId);
        if (caller.branchScoped()) {
            return terminals.stream()
                    .filter(t -> java.util.Objects.equals(caller.branchId(), t.branchId()))
                    .toList();
        }
        return terminals;
    }

    // Cashier & Shift endpoints
    public record RegisterCashierRequest(UUID merchantId, String name, String pin, String badgeNumber,
                                         String role, Boolean isManager) {
        public RegisterCashierRequest(UUID merchantId, String name, String pin, String badgeNumber) {
            this(merchantId, name, pin, badgeNumber, null, null);
        }
    }

    @GetMapping("/cashiers/merchant/{merchantId}")
    public List<PosCashierService.CashierRosterEntry> listCashierRoster(@PathVariable UUID merchantId) {
        access.manage(merchantId);
        return cashierService.cashierRoster(merchantId);
    }

    @PostMapping("/cashiers/register")
    public PosCashierService.Cashier registerCashier(@RequestBody RegisterCashierRequest req) {
        access.manage(req.merchantId());
        var cashier = cashierService.registerCashier(req.merchantId(), req.name(), req.pin(), req.badgeNumber(),
                req.role(), Boolean.TRUE.equals(req.isManager())).withoutSecret();
        audit.record(actor(), "pos.cashier_registered", "pos_cashier:" + cashier.id(),
                Map.of("merchantId", req.merchantId(), "role", cashier.role(), "manager", cashier.isManager()));
        return cashier;
    }

    public record UpdateCashierRoleRequest(String role, Boolean isManager) {}

    @PutMapping("/cashiers/{cashierId}/role")
    public PosCashierService.Cashier updateCashierRole(@PathVariable UUID cashierId,
                                                       @RequestBody UpdateCashierRoleRequest req) {
        UUID merchantId = access.manage(CASHIER, cashierId);
        var before = cashierService.getCashier(cashierId).orElseThrow(() -> ApiException.notFound("Cashier not found"));
        var after = cashierService.updateCashierRole(merchantId, cashierId, req.role(), Boolean.TRUE.equals(req.isManager()));
        audit.record(actor(), "pos.cashier_role_changed", "pos_cashier:" + cashierId,
                Map.of("merchantId", merchantId, "fromRole", before.role(), "toRole", after.role(),
                        "manager", after.isManager()));
        return after;
    }

    public record CashierActiveRequest(Boolean active) {}

    /** Turns a cashier off when they leave, so their badge and PIN stop working, or back on. */
    @PutMapping("/cashiers/{cashierId}/active")
    public PosCashierService.Cashier setCashierActive(@PathVariable UUID cashierId, @RequestBody CashierActiveRequest req) {
        UUID merchantId = access.manage(CASHIER, cashierId);
        if (req == null || req.active() == null) throw ApiException.badRequest("active_required", "Say whether the cashier is active");
        var cashier = cashierService.setActive(merchantId, cashierId, req.active());
        audit.record(actor(), req.active() ? "pos.cashier_reactivated" : "pos.cashier_deactivated",
                "pos_cashier:" + cashierId, Map.of("merchantId", merchantId));
        return cashier;
    }

    public record CashierPinRequest(String pin) {}

    /** Gives a cashier a new PIN (forgotten or shared) and clears any lockout. */
    @PutMapping("/cashiers/{cashierId}/pin")
    public PosCashierService.Cashier resetCashierPin(@PathVariable UUID cashierId, @RequestBody CashierPinRequest req) {
        UUID merchantId = access.manage(CASHIER, cashierId);
        var cashier = cashierService.resetPin(merchantId, cashierId, req == null ? null : req.pin());
        audit.record(actor(), "pos.cashier_pin_reset", "pos_cashier:" + cashierId, Map.of("merchantId", merchantId));
        return cashier;
    }

    public record UpdatePosSettingsRequest(long discountPinThresholdPesewas, Integer discountPinThresholdBps) {}

    @GetMapping("/settings/{merchantId}")
    public PosVoidDiscountService.MerchantPosSettings getPosSettings(@PathVariable UUID merchantId) {
        access.view(merchantId);
        return voidDiscountService.getSettings(merchantId);
    }

    @PutMapping("/settings/{merchantId}")
    public PosVoidDiscountService.MerchantPosSettings updatePosSettings(@PathVariable UUID merchantId,
                                                                        @RequestBody UpdatePosSettingsRequest req) {
        access.manage(merchantId);
        var settings = voidDiscountService.updateSettings(merchantId, req.discountPinThresholdPesewas(),
                req.discountPinThresholdBps());
        var details = new java.util.HashMap<String, Object>();
        details.put("merchantId", merchantId);
        details.put("discountPinThresholdPesewas", req.discountPinThresholdPesewas());
        details.put("discountPinThresholdBps", req.discountPinThresholdBps());
        audit.record(actor(), "pos.settings_changed", "merchant:" + merchantId, details);
        return settings;
    }

    public record TableTaxRequest(Integer taxBps) {}

    @PutMapping("/settings/{merchantId}/table-tax")
    public PosVoidDiscountService.MerchantPosSettings updateTableTax(@PathVariable UUID merchantId,
                                                                     @RequestBody TableTaxRequest req) {
        access.manage(merchantId);
        var settings = voidDiscountService.setTableTax(merchantId, req.taxBps());
        var details = new java.util.HashMap<String, Object>();
        details.put("merchantId", merchantId);
        details.put("tableTaxBps", req.taxBps());
        audit.record(actor(), "pos.table_tax_changed", "merchant:" + merchantId, details);
        return settings;
    }

    public record AuthenticateCashierRequest(UUID merchantId, String badgeNumber, String pin) {}

    @PostMapping("/cashiers/auth")
    public ResponseEntity<PosCashierService.Cashier> authenticateCashier(@RequestBody AuthenticateCashierRequest req) {
        access.operateAccess(req.merchantId());
        boolean valid = cashierService.authenticateCashier(req.merchantId(), req.badgeNumber(), req.pin());
        if (!valid) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        PosCashierService.Cashier cashier = cashierService.findByBadge(req.merchantId(), req.badgeNumber())
                .map(PosCashierService.Cashier::withoutSecret)
                .orElseThrow(() -> new com.elepay.common.ApiException(HttpStatus.NOT_FOUND, "not_found", "Cashier not found"));
        return ResponseEntity.ok(cashier);
    }

    public record OpenShiftRequest(UUID terminalId, UUID cashierId, UUID merchantId, long openingBalancePesewas, String notes,
                                   String cashierPin) {
        public OpenShiftRequest(UUID terminalId, UUID cashierId, UUID merchantId, long openingBalancePesewas, String notes) {
            this(terminalId, cashierId, merchantId, openingBalancePesewas, notes, null);
        }
    }

    @PostMapping("/shifts/open")
    public PosCashierService.Shift openShift(@RequestBody OpenShiftRequest req) {
        var caller = access.operateAccess(req.merchantId());
        access.belongs(req.merchantId(), TERMINAL, req.terminalId());
        access.requireTerminal(caller, req.terminalId());
        requireNotRetired(terminalService.getTerminal(req.terminalId()).orElseThrow(() -> ApiException.notFound("Terminal not found")));
        access.belongs(req.merchantId(), CASHIER, req.cashierId());
        var terminal = terminalService.getTerminal(req.terminalId())
                .orElseThrow(() -> ApiException.notFound("Terminal not found"));
        access.requireBranch(caller, terminal.branchId());
        // A drawer is opened in a cashier's name only with that cashier's own PIN (audit 2026-12-20, R1).
        cashierService.verifyCashierPin(req.merchantId(), req.cashierId(), req.cashierPin());
        var shift = cashierService.openShift(req.terminalId(), req.cashierId(), req.merchantId(), req.openingBalancePesewas(), req.notes());
        audit.record(actor(), "pos.shift_opened", "pos_shift:" + shift.id(),
                Map.of("terminalId", req.terminalId(), "cashierId", req.cashierId(),
                        "openingBalancePesewas", req.openingBalancePesewas()));
        return shift;
    }

    public record CloseShiftRequest(long closingBalancePesewas, String notes, String cashierPin,
                                    String managerBadgeNumber, String managerPin) {
        public CloseShiftRequest(long closingBalancePesewas, String notes) {
            this(closingBalancePesewas, notes, null, null, null);
        }
    }

    @PostMapping("/shifts/{shiftId}/close")
    public PosCashierService.Shift closeShift(@PathVariable UUID shiftId, @RequestBody CloseShiftRequest req) {
        var caller = access.operateAccess(SHIFT, shiftId);
        var shift = cashierService.getShift(shiftId)
                .orElseThrow(() -> ApiException.notFound("Shift not found"));
        access.requireTerminal(caller, shift.terminalId());
        var terminal = terminalService.getTerminal(shift.terminalId())
                .orElseThrow(() -> ApiException.notFound("Terminal not found"));
        access.requireBranch(caller, terminal.branchId());
        // The count is recorded against the shift's cashier, so it needs their PIN, a manager's PIN, or an
        // owner or admin signed in (audit 2026-12-20, R1).
        String approvedBy;
        boolean ownerOrAdmin = caller != null && ("owner".equals(caller.role()) || "admin".equals(caller.role()));
        if (req.cashierPin() != null && !req.cashierPin().isBlank()) {
            cashierService.verifyCashierPin(shift.merchantId(), shift.cashierId(), req.cashierPin());
            approvedBy = "cashier";
        } else if (req.managerPin() != null && !req.managerPin().isBlank()) {
            approvedBy = "manager:" + cashierService.verifyManagerPin(shift.merchantId(), req.managerBadgeNumber(), req.managerPin()).id();
        } else if (ownerOrAdmin) {
            approvedBy = caller.role();
        } else {
            throw ApiException.forbidden("cashier_pin_required",
                    "Closing a shift needs the cashier's own PIN or a manager's PIN");
        }
        var closed = cashierService.closeShift(shiftId, req.closingBalancePesewas(), req.notes());
        audit.record(actor(), "pos.shift_closed", "pos_shift:" + shiftId,
                Map.of("cashierId", shift.cashierId(), "approvedBy", approvedBy,
                        "closingBalancePesewas", req.closingBalancePesewas(),
                        "discrepancyPesewas", closed.cashDiscrepancyPesewas() == null ? 0L : closed.cashDiscrepancyPesewas()));
        return closed;
    }

    @GetMapping("/shifts/active/{terminalId}")
    public ResponseEntity<PosCashierService.Shift> getActiveShift(@PathVariable UUID terminalId) {
        var caller = access.viewAccess(TERMINAL, terminalId);
        access.requireTerminal(caller, terminalId);
        var terminal = terminalService.getTerminal(terminalId)
                .orElseThrow(() -> ApiException.notFound("Terminal not found"));
        access.requireBranch(caller, terminal.branchId());
        return cashierService.getActiveShift(terminalId)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    // Held Cart endpoints
    public record HoldCartRequest(UUID terminalId, UUID cashierId, UUID merchantId, String customerName, String cartPayloadJson, long totalPesewas) {}

    @PostMapping("/carts/hold")
    public PosCartService.HeldCart holdCart(@RequestBody HoldCartRequest req) {
        var caller = access.operateAccess(req.merchantId());
        access.belongs(req.merchantId(), TERMINAL, req.terminalId());
        access.requireTerminal(caller, req.terminalId());
        access.belongs(req.merchantId(), CASHIER, req.cashierId());
        var terminal = terminalService.getTerminal(req.terminalId())
                .orElseThrow(() -> ApiException.notFound("Terminal not found"));
        access.requireBranch(caller, terminal.branchId());
        return cartService.holdCart(req.terminalId(), req.cashierId(), req.merchantId(), req.customerName(), req.cartPayloadJson(), req.totalPesewas());
    }

    @GetMapping("/carts/held/{terminalId}")
    public List<PosCartService.HeldCart> listHeldCarts(@PathVariable UUID terminalId) {
        var caller = access.viewAccess(TERMINAL, terminalId);
        access.requireTerminal(caller, terminalId);
        var terminal = terminalService.getTerminal(terminalId)
                .orElseThrow(() -> ApiException.notFound("Terminal not found"));
        access.requireBranch(caller, terminal.branchId());
        return cartService.listHeldCarts(terminalId);
    }

    @PostMapping("/carts/held/{cartId}/recall")
    public PosCartService.HeldCart recallHeldCart(@PathVariable UUID cartId) {
        var caller = access.operateAccess(CART, cartId);
        var cart = cartService.getHeldCart(cartId)
                .orElseThrow(() -> ApiException.notFound("Held cart not found"));
        access.requireTerminal(caller, cart.terminalId());
        var terminal = terminalService.getTerminal(cart.terminalId())
                .orElseThrow(() -> ApiException.notFound("Terminal not found"));
        access.requireBranch(caller, terminal.branchId());
        return cartService.recallHeldCart(cartId);
    }

    // Order & Tender Payment endpoints
    public record CreateOrderRequest(
            UUID merchantId, UUID branchId, UUID terminalId, UUID cashierId, UUID customerId,
            List<PosOrderService.OrderItemInput> items, long discountPesewas, long taxPesewas,
            long tipPesewas, String orderType,
            String discountReason, String managerBadgeNumber, String managerPin,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            @io.swagger.v3.oas.annotations.media.Schema(description = "Required for DINE_IN; must be an available table for this branch.")
            UUID tableId,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            @io.swagger.v3.oas.annotations.media.Schema(description = "Order tax rate in basis points (0 to 5000). When sent, the server works out the tax and recalculates it whenever the bill changes; taxPesewas is then ignored.")
            Integer taxBps
    ) {
        public CreateOrderRequest(
                UUID merchantId, UUID branchId, UUID terminalId, UUID cashierId, UUID customerId,
                List<PosOrderService.OrderItemInput> items, long discountPesewas, long taxPesewas,
                long tipPesewas, String orderType
        ) {
            this(merchantId, branchId, terminalId, cashierId, customerId, items,
                    discountPesewas, taxPesewas, tipPesewas, orderType, null, null, null, null, null);
        }
    }

    @PostMapping("/orders")
    @Transactional
    public PosOrderService.PosOrder createOrder(
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody CreateOrderRequest req) {
        var caller = access.operateAccess(req.merchantId());
        access.requireBranch(caller, req.branchId());
        if (req.terminalId() != null) access.requireTerminal(caller, req.terminalId());
        verifyOrderInputs(req.merchantId(), req.branchId(), req.terminalId(), req.cashierId(), req.customerId(), req.items());
        if (req.taxBps() != null && (req.taxBps() < 0 || req.taxBps() > 5000)) {
            throw ApiException.badRequest("invalid_tax_rate", "Tax rate must be between 0 and 5000 basis points");
        }
        String actor = com.elepay.identity.Actor.current().subject();
        return idempotency.execute("pos-order:" + req.merchantId(), key, req,
                PosOrderService.PosOrder.class,
                () -> {
                    boolean dineIn = "DINE_IN".equalsIgnoreCase(req.orderType());
                    if (dineIn && req.tableId() == null) {
                        throw ApiException.badRequest("table_required", "Choose a table for this dine-in order");
                    }
                    if (!dineIn && req.tableId() != null) {
                        throw ApiException.badRequest("table_not_applicable", "Only dine-in orders can start at a table");
                    }
                    PosOrderService.PosOrder order = orderService.createOrder(
                            req.merchantId(), req.branchId(), req.terminalId(), req.cashierId(), req.customerId(),
                            req.items(), req.discountPesewas(), req.taxBps() != null ? 0L : req.taxPesewas(),
                            req.tipPesewas(), dineIn ? "DINE_IN" : req.orderType()
                    );
                    if (req.taxBps() != null) {
                        // A rate, not a fixed amount: voids, discounts and added rounds then recalculate the tax.
                        order = orderService.setOrderTaxRate(order.id(), req.taxBps());
                    }
                    boolean hasDiscount = req.discountPesewas() > 0 || (req.items() != null
                            && req.items().stream().anyMatch(i -> i.discountPesewas() > 0));
                    if (hasDiscount) {
                        voidDiscountService.validateAndLogInitialDiscounts(
                                order, req.discountPesewas(), req.items(),
                                req.discountReason(), req.managerBadgeNumber(), req.managerPin(), actor);
                    }
                    if (dineIn) {
                        // The table claim and the idempotent order are committed or rolled back together.
                        tableService.claimPosTable(req.merchantId(), req.branchId(), req.tableId(), order.id(),
                                caller == null || !caller.branchScoped());
                    }
                    return order;
                });
    }

    @GetMapping("/orders/{orderId}")
    public ResponseEntity<PosOrderService.PosOrder> getOrder(@PathVariable UUID orderId) {
        verifyOrder(orderId);
        return orderService.getOrder(orderId)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/orders/{orderId}/items")
    public List<PosOrderService.PosOrderItem> listOrderItems(@PathVariable UUID orderId) {
        var caller = access.viewAccess(ORDER, orderId);
        var order = orderService.getOrder(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found"));
        access.requireBranch(caller, order.branchId());
        if (order.terminalId() != null) access.requireTerminal(caller, order.terminalId());
        return orderService.listOrderItems(orderId);
    }

    public record AddItemsRequest(List<PosOrderService.OrderItemInput> items) {}

    @PostMapping("/orders/{orderId}/items")
    @Transactional
    public PosOrderService.PosOrder addItems(
            @PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody AddItemsRequest req) {
        var order = verifyOrder(orderId);
        if (req == null || req.items() == null || req.items().isEmpty()) {
            throw ApiException.badRequest("items_required", "Order items required");
        }
        req.items().forEach(item -> {
            if (item.discountPesewas() > 0) {
                throw ApiException.badRequest(
                        "use_discount_endpoint",
                        "Item discounts must be applied via POST /v1/pos/orders/{orderId}/discount with a reason and manager approval");
            }
            if (item.variantId() != null) access.belongs(order.merchantId(), VARIANT, item.variantId());
        });
        return idempotency.execute("pos-order-items:" + order.merchantId() + ":" + orderId, key, req,
                PosOrderService.PosOrder.class,
                () -> orderService.addItemsToOrder(orderId, req.items()));
    }

    public record FireKdsRequest(UUID tableId, String serverName, String notes) {}

    @PostMapping("/orders/{orderId}/fire-kds")
    public ResponseEntity<com.elepay.merchanttools.restaurant.KdsService.KdsTicket> fireKds(
            @PathVariable UUID orderId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody(required = false) FireKdsRequest req) {
        var caller = access.operateAccess(ORDER, orderId);
        var order = verifyOrder(orderId);
        UUID tableId = req == null ? null : req.tableId();
        if (tableId != null) {
            access.belongs(order.merchantId(), TABLE, tableId);
            if (caller != null && caller.branchScoped()) {
                UUID tableBranchId = tableService.tableBranchId(tableId);
                access.requireBranch(caller, tableBranchId);
            }
        }
        return orderService.fireUnfiredItemsToKds(
                        orderId,
                        tableId,
                        req == null ? null : req.serverName(),
                        req == null ? null : req.notes())
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.noContent().build());
    }

    public record VoidItemRequest(String reason, String managerBadgeNumber, String managerPin) {}

    @PostMapping("/orders/{orderId}/items/{itemId}/void")
    public PosOrderService.PosOrder voidOrderItem(
            @PathVariable UUID orderId,
            @PathVariable UUID itemId,
            @RequestBody(required = false) VoidItemRequest req) {
        var order = verifyOrder(orderId);
        access.belongs(order.merchantId(), ORDER_ITEM, itemId);
        return voidDiscountService.voidOrderItem(
                orderId,
                itemId,
                req == null ? null : req.reason(),
                req == null ? null : req.managerBadgeNumber(),
                req == null ? null : req.managerPin(),
                com.elepay.identity.Actor.current().subject());
    }

    public record VoidOrderRequest(String reason, String managerBadgeNumber, String managerPin, Boolean refundPayments) {}

    @PostMapping("/orders/{orderId}/void")
    public PosOrderService.PosOrder voidOrder(
            @PathVariable UUID orderId,
            @RequestBody(required = false) VoidOrderRequest req) {
        var caller = access.operateAccess(ORDER, orderId);
        var order = verifyOrder(orderId);
        boolean refundPayments = req != null && Boolean.TRUE.equals(req.refundPayments());
        if (refundPayments && orderService.hasAppliedDigitalCheckout(orderId)) {
            caller = merchants.require(order.merchantId(), MerchantAccess.Permission.REFUND);
        }
        return voidDiscountService.voidOrderWithControl(
                orderId,
                req == null ? null : req.reason(),
                req == null ? null : req.managerBadgeNumber(),
                req == null ? null : req.managerPin(),
                refundPayments,
                caller,
                com.elepay.identity.Actor.current().subject());
    }

    public record ApplyDiscountRequest(
            UUID orderItemId,
            long discountPesewas,
            String reason,
            String managerBadgeNumber,
            String managerPin
    ) {}

    @PostMapping("/orders/{orderId}/discount")
    public PosOrderService.PosOrder applyDiscount(
            @PathVariable UUID orderId,
            @RequestBody ApplyDiscountRequest req) {
        var order = verifyOrder(orderId);
        if (req == null) {
            throw ApiException.badRequest("discount_required", "Discount details are required");
        }
        if (req.orderItemId() != null) {
            access.belongs(order.merchantId(), ORDER_ITEM, req.orderItemId());
        }
        return voidDiscountService.applyDiscount(
                orderId,
                req.orderItemId(),
                req.discountPesewas(),
                req.reason(),
                req.managerBadgeNumber(),
                req.managerPin(),
                com.elepay.identity.Actor.current().subject());
    }

    @GetMapping("/orders/{orderId}/voids")
    public List<PosVoidDiscountService.VoidLogEntry> listOrderVoids(@PathVariable UUID orderId) {
        var caller = access.viewAccess(ORDER, orderId);
        access.requireOrderBranch(caller, orderId);
        return voidDiscountService.listVoids(orderId);
    }

    @GetMapping("/orders/{orderId}/discounts")
    public List<PosVoidDiscountService.DiscountLogEntry> listOrderDiscounts(@PathVariable UUID orderId) {
        var caller = access.viewAccess(ORDER, orderId);
        access.requireOrderBranch(caller, orderId);
        return voidDiscountService.listDiscounts(orderId);
    }

    public record TenderPaymentRequest(TenderType tenderType, long amountPesewas, String reference, String splitKey) {
        public TenderPaymentRequest(TenderType tenderType, long amountPesewas, String reference) {
            this(tenderType, amountPesewas, reference, null);
        }
    }

    @PostMapping("/orders/{orderId}/payments")
    @Transactional
    public PosOrderService.PosOrder addPayment(@PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody TenderPaymentRequest req) {
        var order = verifyOrder(orderId);
        if (req == null || req.tenderType() == null) {
            throw ApiException.badRequest("tender_type_required", "Tender type is required");
        }
        if (!req.tenderType().isDirectPosTender())
            throw ApiException.unprocessable("digital_payment_use_tenders",
                    "Use POST /v1/pos/orders/{orderId}/tenders (mobile money/GhQR/Card) or /nfc-tap for ELEPAY digital payments");
        tenderPolicy.require(req.tenderType());
        return idempotency.execute("pos-cash:" + order.merchantId() + ":" + orderId, key, req,
                PosOrderService.PosOrder.class, () -> {
                    requireOpenDrawerForCash(order, req.tenderType());
                    return orderService.addTenderPayment(orderId, req.tenderType(), req.amountPesewas(),
                            req.reference(), req.splitKey());
                });
    }

    public record RegisterCashRequest(UUID terminalId, UUID cashierId, long amountPesewas, String splitKey) {
        public RegisterCashRequest(UUID terminalId, UUID cashierId, long amountPesewas) {
            this(terminalId, cashierId, amountPesewas, null);
        }
    }

    @PostMapping("/orders/{orderId}/register-cash")
    @Transactional
    public PosOrderService.PosOrder takeTableCash(@PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody RegisterCashRequest req) {
        var order = verifyOrder(orderId);
        if (req == null || req.terminalId() == null || req.cashierId() == null || req.amountPesewas() <= 0) {
            throw ApiException.badRequest("register_cash_input", "Choose a terminal and cashier and enter cash received");
        }
        var caller = access.operateAccess(ORDER, orderId);
        access.belongs(order.merchantId(), TERMINAL, req.terminalId());
        access.requireTerminal(caller, req.terminalId());
        access.belongs(order.merchantId(), CASHIER, req.cashierId());
        var terminal = terminalService.getTerminal(req.terminalId())
                .orElseThrow(() -> ApiException.notFound("Terminal not found"));
        access.requireBranch(caller, terminal.branchId());
        if (!java.util.Objects.equals(terminal.branchId(), order.branchId())
                || !"ACTIVE".equals(terminal.status())) {
            throw ApiException.conflict("incorrect_register", "Choose an active terminal for this branch");
        }
        tenderPolicy.require(TenderType.CASH);
        return idempotency.execute("pos-register-cash:" + order.merchantId() + ":" + orderId, key, req,
                PosOrderService.PosOrder.class,
                () -> orderService.takeTableCash(orderId, req.terminalId(), req.cashierId(), req.amountPesewas(),
                        req.splitKey()));
    }

    @PostMapping("/orders/{orderId}/tenders")
    @Transactional
    public PosOrderService.TenderResult initiateTender(
            @PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody PosOrderService.TenderRequest req) {
        var order = verifyOrder(orderId);
        if (req == null || req.tenderType() == null) {
            throw ApiException.badRequest("tender_required", "Tender type is required");
        }
        tenderPolicy.require(req.tenderType());
        String actor = com.elepay.identity.Actor.current().subject();
        return idempotency.execute("pos-tender:" + order.merchantId() + ":" + orderId, key, req,
                PosOrderService.TenderResult.class, () -> {
                    requireOpenDrawerForCash(order, req.tenderType());
                    return orderService.initiateTender(orderId, req, actor);
                });
    }

    private void requireOpenDrawerForCash(PosOrderService.PosOrder order, TenderType type) {
        // Only a new request needs an open drawer; a saved replay returns its committed result.
        // The order service checks again when the new tender actually updates the drawer.
        if (type == TenderType.CASH && order.terminalId() != null
                && cashierService.getActiveShift(order.terminalId()).isEmpty()) {
            throw ApiException.conflict("shift_required", "Open a cashier shift on this terminal before taking cash");
        }
        requireTillForTableCash(order, type);
    }

    /**
     * Cash for a table bill goes into a cashier's drawer: it is taken at a till with an open shift
     * (POST /orders/{id}/register-cash), never on a bill that no till holds (restaurant audit 2026-12-20).
     */
    static void requireTillForTableCash(PosOrderService.PosOrder order, TenderType type) {
        if (type == TenderType.CASH && order.terminalId() == null
                && !PosOrderService.OFFLINE_ORDER_TYPE.equals(order.orderType())) {
            throw ApiException.conflict("till_required",
                    "Take cash at a till with an open shift (register cash)");
        }
    }

    @PostMapping("/orders/{orderId}/digital-checkout")
    public PosOrderService.DigitalCheckout startDigital(@PathVariable UUID orderId) {
        verifyOrder(orderId);
        tenderPolicy.requireElepay();
        return orderService.startDigital(orderId, com.elepay.identity.Actor.current().subject());
    }

    @PostMapping("/orders/{orderId}/digital-checkout/ussd")
    public PosOrderService.DigitalCheckout startUssdBill(@PathVariable UUID orderId,
            @RequestParam(required = false) String splitKey) {
        verifyOrder(orderId);
        tenderPolicy.requireElepay();
        return orderService.startUssdSplit(orderId, splitKey, com.elepay.identity.Actor.current().subject());
    }

    @PostMapping("/orders/{orderId}/digital-checkout/confirm")
    public PosOrderService.PosOrder confirmDigital(
            @PathVariable UUID orderId,
            @RequestParam(required = false) String splitKey) {
        verifyOrder(orderId);
        return orderService.confirmDigital(orderId, splitKey);
    }

    @PostMapping("/orders/{orderId}/digital-checkout/cancel")
    public ResponseEntity<Void> cancelDigital(
            @PathVariable UUID orderId,
            @RequestParam(required = false) String splitKey) {
        verifyOrder(orderId);
        orderService.cancelDigital(orderId, splitKey, com.elepay.identity.Actor.current().subject());
        return ResponseEntity.noContent().build();
    }

    // Split Bills
    @PostMapping("/orders/{orderId}/split/even")
    public PosSplitBillService.EvenSplitResult splitBillEven(@PathVariable UUID orderId, @RequestParam int count) {
        verifyOrder(orderId);
        return splitBillService.splitBillEven(orderId, count);
    }

    @PostMapping("/orders/{orderId}/split/seats")
    public PosSplitBillService.SeatSplitResult splitBillBySeats(@PathVariable UUID orderId) {
        verifyOrder(orderId);
        return splitBillService.splitBillBySeats(orderId);
    }

    // Receipts
    @PostMapping("/orders/{orderId}/receipt")
    public PosReceiptService.PosReceipt generateReceipt(@PathVariable UUID orderId) {
        var order = verifyOrder(orderId);
        if (!"PAID".equals(order.status())) throw ApiException.conflict("order_unpaid", "Payment is not complete");
        return receiptService.generateReceipt(orderId);
    }

    @GetMapping("/orders/{orderId}/receipt")
    public ResponseEntity<PosReceiptService.PosReceipt> getReceipt(@PathVariable UUID orderId) {
        verifyOrder(orderId);
        return receiptService.findByOrderId(orderId)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    /** Payment methods the till may offer right now; the POS apps show only these buttons. */
    @GetMapping("/tenders/available")
    public PosTenderPolicy.AvailableTenders availableTenders() {
        com.elepay.identity.Actor.current();
        return tenderPolicy.available(orderService.offersUssdBill());
    }

    // Offline Sync
    @PostMapping("/sync")
    public PosOfflineSyncService.SyncResult syncOfflineOrder(@RequestBody PosOfflineSyncService.OfflineOrderPayload payload) {
        // Offline order replay comes from paired terminals / cashiers: operate scope, branch-bound.
        var caller = access.operateAccess(payload.merchantId());
        access.requireBranch(caller, payload.branchId());
        if (payload.terminalId() != null) access.requireTerminal(caller, payload.terminalId());
        verifyOrderInputs(payload.merchantId(), payload.branchId(), payload.terminalId(), payload.cashierId(), payload.customerId(), payload.items());
        return syncService.syncOfflineOrder(payload);
    }
    private void verifyOrderInputs(UUID merchant, UUID branch, UUID terminal, UUID cashier, UUID customer,
            List<PosOrderService.OrderItemInput> items) {
        access.branch(merchant, branch);
        if (terminal != null) {
            access.belongs(merchant, TERMINAL, terminal);
            var device = terminalService.getTerminal(terminal).orElseThrow();
            if (!java.util.Objects.equals(branch, device.branchId()))
                throw ApiException.notFound("Terminal not found in branch");
            requireNotRetired(device);
        }
        if (cashier != null) access.belongs(merchant, CASHIER, cashier);
        if (customer != null) throw ApiException.badRequest("customer_link_unverified", "POS customer linking is not enabled");
        if (items == null || items.isEmpty()) throw ApiException.badRequest("items_required", "Order items required");
        items.forEach(item -> { if (item.variantId() != null) access.belongs(merchant, VARIANT, item.variantId()); });
    }

    /** A retired till takes no more sales or shifts, online or synced (restaurant audit 2026-12-20). */
    private static void requireNotRetired(PosTerminalService.PosTerminal device) {
        if ("REVOKED".equals(device.status())) {
            throw ApiException.conflict("terminal_retired", "This till has been retired");
        }
    }

    private PosOrderService.PosOrder verifyOrder(UUID id) {
        var caller = access.operateAccess(ORDER, id);
        var order = orderService.getOrder(id).orElseThrow(() -> ApiException.notFound("Order not found"));
        access.requireBranch(caller, order.branchId());
        access.branch(order.merchantId(), order.branchId());
        if (order.terminalId() != null) {
            access.belongs(order.merchantId(), TERMINAL, order.terminalId());
            access.requireTerminal(caller, order.terminalId());
        }
        if (order.cashierId() != null) access.belongs(order.merchantId(), CASHIER, order.cashierId());
        orderService.listOrderItems(id).forEach(item -> {
            if (item.variantId() != null) access.belongs(order.merchantId(), VARIANT, item.variantId());
        });
        return order;
    }
}
