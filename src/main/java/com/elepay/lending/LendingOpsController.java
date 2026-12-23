package com.elepay.lending;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/**
 * Staff side of lending. Only the main administrator sets up products. Risk reviews applications (approval
 * needs verified evidence and creates the contract for the borrower to accept). Finance disburses once the
 * borrower has accepted, and must be a different person from the approver. Finance also collects repayments
 * from verified settlements.
 */
@RestController
@RequestMapping("/v1/ops/lending")
class LendingOpsController {
    private static final java.util.Set<String> TYPES = java.util.Set.of("SME_WORKING_CAPITAL", "MERCHANT_CASH_ADVANCE", "INVOICE_FACTORING");

    private final LoanProductService products;
    private final LoanApplicationService applications;
    private final LoanContractService contracts;
    private final RepaymentSweepService sweeps;
    private final Audit audit;

    LendingOpsController(LoanProductService products, LoanApplicationService applications, LoanContractService contracts,
                         RepaymentSweepService sweeps, Audit audit) {
        this.products = products;
        this.applications = applications;
        this.contracts = contracts;
        this.sweeps = sweeps;
        this.audit = audit;
    }

    record ProductRequest(String code, String name, String productType, Long minAmountPesewas, Long maxAmountPesewas,
                          Integer minTenorDays, Integer maxTenorDays, Integer interestRateBps, Integer originationFeeBps,
                          Integer penaltyRateBps, Integer dailySweepBps) {}

    record EvidenceRequest(String evidenceReference) {}

    record ReasonRequest(String reason) {}

    record SweepRequest(UUID settlementTransactionId, Long salesAmountPesewas) {}

    record ContractView(LoanContractService.LoanContract contract, List<LoanContractService.Installment> schedule, boolean accepted) {}

    @PostMapping("/products")
    public LoanProductService.LoanProduct createLoanProduct(@RequestBody ProductRequest r) {
        Actor actor = Actor.current();
        actor.requireMainAdmin();
        if (r.code() == null || !r.code().matches("[A-Z0-9_-]{2,32}")) throw ApiException.badRequest("invalid_code", "Code: 2 to 32 capital letters, digits, _ or -");
        if (r.name() == null || r.name().isBlank() || r.name().length() > 128) throw ApiException.badRequest("invalid_name", "Give a name of up to 128 characters");
        if (r.productType() == null || !TYPES.contains(r.productType())) throw ApiException.badRequest("invalid_type", "Type must be one of " + TYPES);
        long min = nz(r.minAmountPesewas()), max = nz(r.maxAmountPesewas());
        int minT = nzi(r.minTenorDays()), maxT = nzi(r.maxTenorDays());
        if (min <= 0 || max < min) throw ApiException.badRequest("invalid_amounts", "Amounts must be positive with max at least min");
        if (minT <= 0 || maxT < minT || maxT > 730) throw ApiException.badRequest("invalid_tenor", "Tenor must be 1 to 730 days with max at least min");
        int rate = nzi(r.interestRateBps()), fee = nzi(r.originationFeeBps()), penalty = nzi(r.penaltyRateBps()), sweep = nzi(r.dailySweepBps());
        if (rate < 0 || rate > 10_000 || fee < 0 || fee > 1_000 || penalty < 0 || penalty > 1_000 || sweep <= 0 || sweep > 5_000) {
            throw ApiException.badRequest("invalid_pricing", "Interest 0-100%, fee and penalty 0-10%, and a sales sweep of 0.01-50%");
        }
        try {
            var p = products.createProduct(r.code(), r.name().strip(), r.productType(), min, max, minT, maxT, rate, fee, penalty, sweep);
            audit.record(actor.subject(), "lending.product_created", p.id().toString(), Map.of("code", r.code()));
            return p;
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw ApiException.conflict("product_code_exists", "A product with this code already exists");
        }
    }

    @GetMapping("/products")
    public List<LoanProductService.LoanProduct> listLoanProducts() {
        Actor.current().require(Duty.RISK, Duty.VIEW_RISK, Duty.FINANCE, Duty.VIEW_FINANCE);
        return products.listActiveProducts();
    }

    @GetMapping("/applications")
    public List<LoanApplicationService.LoanApplication> listLoanApplications(@RequestParam(required = false) String status) {
        Actor.current().require(Duty.RISK, Duty.VIEW_RISK, Duty.FINANCE);
        return applications.listApplications(null, status == null ? null : status.toUpperCase(java.util.Locale.ROOT));
    }

    /** Approve with verified evidence (for example, the bank statements checked) and create the contract. */
    @PostMapping("/applications/{applicationId}/approval")
    @Transactional
    public ContractView approveLoanApplication(@PathVariable UUID applicationId, @RequestBody EvidenceRequest r) {
        Actor actor = Actor.current();
        applications.approveReviewed(applicationId, r == null ? null : r.evidenceReference());
        var contract = contracts.generateContract(applicationId);
        audit.record(actor.subject(), "lending.application_approved", applicationId.toString(), Map.of("contract", contract.id().toString()));
        return view(contract.id());
    }

    @PostMapping("/applications/{applicationId}/decline")
    public LoanApplicationService.LoanApplication declineLoanApplication(@PathVariable UUID applicationId, @RequestBody ReasonRequest r) {
        var declined = applications.decline(applicationId, r == null ? null : r.reason());
        audit.record(Actor.current().subject(), "lending.application_declined", applicationId.toString(), Map.of());
        return declined;
    }

    @GetMapping("/contracts/{contractId}")
    public ContractView getLoanContract(@PathVariable UUID contractId) {
        Actor.current().require(Duty.RISK, Duty.VIEW_RISK, Duty.FINANCE, Duty.VIEW_FINANCE);
        return view(contractId);
    }

    @PostMapping("/contracts/{contractId}/disbursement")
    public ContractView disburseLoan(@PathVariable UUID contractId) {
        contracts.disburse(contractId, false);
        audit.record(Actor.current().subject(), "lending.disbursed", contractId.toString(), Map.of());
        return view(contractId);
    }

    /** Collect the agreed share of a verified settlement. The same settlement is never swept twice. */
    @PostMapping("/contracts/{contractId}/repayment-sweeps")
    public RepaymentSweepService.SweepResult sweepLoanRepayment(@PathVariable UUID contractId, @RequestBody SweepRequest r) {
        Actor.current().require(Duty.FINANCE);
        if (r == null || r.settlementTransactionId() == null || r.salesAmountPesewas() == null) {
            throw ApiException.badRequest("missing_fields", "Give the settlement transaction and its sales amount");
        }
        return sweeps.executeSweep(contractId, r.salesAmountPesewas(), r.settlementTransactionId().toString());
    }

    private ContractView view(UUID contractId) {
        var c = contracts.getContract(contractId).orElseThrow(() -> ApiException.notFound("Loan not found"));
        return new ContractView(c, contracts.getSchedule(contractId), contracts.accepted(contractId));
    }

    private static long nz(Long v) { return v == null ? 0 : v; }

    private static int nzi(Integer v) { return v == null ? 0 : v; }
}
