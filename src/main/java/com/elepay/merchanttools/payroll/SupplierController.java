package com.elepay.merchanttools.payroll;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import com.elepay.merchanttools.MerchantToolAccess;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import static com.elepay.merchanttools.MerchantToolAccess.Resource.SUPPLIER_BILL;

/**
 * The merchant's suppliers and the bills it owes them. Preparing a payment run only lists what is due; paying a
 * supplier goes through the merchant's normal, separately approved payout flow.
 */
@RestController
@RequestMapping("/v1/suppliers")
public class SupplierController {
    private static final long MAX_PESEWAS = 1_000_000_000_00L;

    private final MerchantToolAccess access;
    private final SupplierManagementService suppliers;
    private volatile String defaultCurrency = "GHS";

    public SupplierController(MerchantToolAccess access, SupplierManagementService suppliers) {
        this.access = access;
        this.suppliers = suppliers;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDefaultCurrency(@org.springframework.beans.factory.annotation.Value("${elepay.currency.default:GHS}") String currency) {
        if (currency != null && !currency.isBlank()) {
            this.defaultCurrency = currency.strip().toUpperCase(java.util.Locale.ROOT);
        }
    }

    @GetMapping("/merchant/{merchantId}")
    public List<Map<String, Object>> listSuppliers(@PathVariable UUID merchantId) {
        access.manage(merchantId);
        return suppliers.listSuppliers(merchantId);
    }

    @PostMapping
    @Transactional
    public SupplierManagementService.SupplierRecord registerSupplier(@RequestBody SupplierManagementService.CreateSupplierCommand cmd) {
        access.manage(cmd.merchantId());
        if (cmd.name() == null || cmd.name().isBlank() || cmd.name().length() > 200) {
            throw ApiException.badRequest("name_required", "Enter the supplier's name (up to 200 characters)");
        }
        if (cmd.supplierCode() == null || !cmd.supplierCode().matches("[A-Za-z0-9_-]{1,32}")) {
            throw ApiException.badRequest("invalid_code", "Supplier code is 1 to 32 letters, digits, - or _");
        }
        if (cmd.paymentTermsDays() < 0 || cmd.paymentTermsDays() > 365) {
            throw ApiException.badRequest("invalid_terms", "Payment terms are 0 to 365 days");
        }
        if (cmd.tin() != null && !cmd.tin().isBlank() && !cmd.tin().strip().matches("[A-Za-z0-9-]{8,20}")) {
            throw ApiException.badRequest("invalid_tin", "Enter the supplier's GRA TIN or Ghana Card number");
        }
        if (cmd.bankAccountNumber() != null && !cmd.bankAccountNumber().isBlank() && !cmd.bankAccountNumber().matches("[0-9]{6,34}")) {
            throw ApiException.badRequest("invalid_account", "Enter the full bank account number");
        }
        try {
            return suppliers.registerSupplier(cmd);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw ApiException.conflict("supplier_exists", "A supplier with this code already exists");
        }
    }

    @GetMapping("/merchant/{merchantId}/bills")
    public List<Map<String, Object>> listSupplierBills(@PathVariable UUID merchantId) {
        access.manage(merchantId);
        return suppliers.listBills(merchantId);
    }

    @PostMapping("/bills")
    @Transactional
    public SupplierManagementService.SupplierBillSummary createSupplierBill(@RequestBody SupplierManagementService.CreateBillCommand cmd) {
        access.manage(cmd.merchantId());
        if (cmd.supplierId() == null) throw ApiException.badRequest("supplier_required", "Choose the supplier");
        if (cmd.billNumber() == null || cmd.billNumber().isBlank() || cmd.billNumber().length() > 64) {
            throw ApiException.badRequest("bill_number_required", "Enter the bill number");
        }
        if (cmd.billDate() == null || cmd.dueDate() == null || cmd.dueDate().isBefore(cmd.billDate())) {
            throw ApiException.badRequest("invalid_dates", "The due date cannot be before the bill date");
        }
        if (cmd.currency() != null && !defaultCurrency.equals(cmd.currency())) {
            throw ApiException.badRequest("currency_unsupported", "Supplier bills are in " + defaultCurrency);
        }
        if (cmd.items() == null || cmd.items().isEmpty() || cmd.items().size() > 200) {
            throw ApiException.badRequest("items_required", "Add 1 to 200 bill lines");
        }
        for (var item : cmd.items()) {
            if (item.description() == null || item.description().isBlank() || item.quantity() == null
                    || item.quantity().signum() <= 0 || item.unitPricePesewas() < 0 || item.unitPricePesewas() > MAX_PESEWAS) {
                throw ApiException.badRequest("invalid_item", "Each line needs a description, a positive quantity and a price");
            }
        }
        try {
            return suppliers.createBill(cmd);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw ApiException.conflict("bill_exists", "A bill with this number already exists");
        }
    }

    @PostMapping("/bills/{billId}/approve")
    @Transactional
    public SupplierManagementService.SupplierBillSummary approveSupplierBill(@PathVariable UUID billId) {
        UUID merchantId = access.manage(SUPPLIER_BILL, billId);
        return suppliers.approveBill(merchantId, billId, Actor.current().subject());
    }

    /** Lists approved bills due on or before the date and reserves them for one payment run. No money moves. */
    @PostMapping("/merchant/{merchantId}/payment-runs")
    @Transactional
    public SupplierManagementService.PaymentRunSummary prepareSupplierPaymentRun(@PathVariable UUID merchantId,
            @RequestParam(required = false) LocalDate dueOnOrBefore) {
        access.manage(merchantId);
        return suppliers.prepareSupplierPaymentRun(merchantId, dueOnOrBefore == null ? LocalDate.now() : dueOnOrBefore);
    }
}
