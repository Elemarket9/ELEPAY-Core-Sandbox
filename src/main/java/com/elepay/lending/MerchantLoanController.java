package com.elepay.lending;

import com.elepay.common.ApiException;
import com.elepay.merchant.MerchantAccess;
import java.util.List;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/**
 * Merchant working-capital loans. The merchant owner applies, then reads and accepts the exact terms; staff
 * review, approve and disburse. Behind the main-admin {@code lending} switch, and disbursement also needs live
 * lending enabled in the database, which is off until the lending licence is in place.
 */
@RestController
@RequestMapping("/v1/lending/merchants/{merchantId}")
class MerchantLoanController {
    private final MerchantAccess merchants;
    private final LoanProductService products;
    private final LoanApplicationService applications;
    private final LoanContractService contracts;
    private final RepaymentSweepService sweeps;

    MerchantLoanController(MerchantAccess merchants, LoanProductService products, LoanApplicationService applications,
                           LoanContractService contracts, RepaymentSweepService sweeps) {
        this.merchants = merchants;
        this.products = products;
        this.applications = applications;
        this.contracts = contracts;
        this.sweeps = sweeps;
    }

    record ApplyRequest(UUID productId, Long amountPesewas, Integer tenorDays, String purpose,
                        Long monthlyTurnoverPesewas, String invoiceReference) {}

    record Terms(LoanContractService.LoanContract contract, List<LoanContractService.Installment> schedule,
                 String termsText, String termsSha256, boolean accepted) {}

    record AcceptRequest(String termsSha256) {}

    @GetMapping("/loan-products")
    public List<LoanProductService.LoanProduct> listMerchantLoanProducts(@PathVariable UUID merchantId) {
        merchants.require(merchantId, MerchantAccess.Permission.FINANCE_VIEW);
        // Repayment is collected as a share of sales; a product with no sales sweep has no way to be repaid yet.
        return products.listActiveProducts().stream().filter(p -> p.dailySweepBps() > 0).toList();
    }

    @PostMapping("/loan-applications")
    public LoanApplicationService.LoanApplication applyForLoan(@PathVariable UUID merchantId, @RequestBody ApplyRequest req) {
        owner(merchantId);
        if (req.productId() == null || req.amountPesewas() == null || req.tenorDays() == null || req.monthlyTurnoverPesewas() == null) {
            throw ApiException.badRequest("missing_fields", "Choose a product and give the amount, tenor and monthly turnover");
        }
        var product = products.getProductById(req.productId())
                .filter(p -> "ACTIVE".equals(p.status()) && p.dailySweepBps() > 0)
                .orElseThrow(() -> ApiException.notFound("Loan product not found"));
        String purpose = req.purpose() == null ? null : req.purpose().strip();
        if (purpose == null || purpose.isEmpty() || purpose.length() > 500) {
            throw ApiException.badRequest("invalid_purpose", "Say what the loan is for, in up to 500 characters");
        }
        if (req.invoiceReference() != null && req.invoiceReference().length() > 128) {
            throw ApiException.badRequest("invalid_invoice", "Invoice reference is too long");
        }
        if (!applications.listApplications(merchantId, "REVIEW_REQUIRED").isEmpty()) {
            throw ApiException.conflict("application_pending", "An application is already waiting for review");
        }
        return applications.submitAndEvaluate(new LoanApplicationService.ApplicationSubmission(merchantId, "MERCHANT",
                product.id(), req.amountPesewas(), req.tenorDays(), purpose, req.monthlyTurnoverPesewas(),
                req.invoiceReference()));
    }

    @GetMapping("/loan-applications")
    public List<LoanApplicationService.LoanApplication> listMerchantLoanApplications(@PathVariable UUID merchantId) {
        merchants.require(merchantId, MerchantAccess.Permission.FINANCE_VIEW);
        return applications.listApplications(merchantId, null);
    }

    @GetMapping("/loans")
    public List<LoanContractService.LoanContract> listMerchantLoans(@PathVariable UUID merchantId) {
        merchants.require(merchantId, MerchantAccess.Permission.FINANCE_VIEW);
        return contracts.contractsFor(merchantId);
    }

    @GetMapping("/loans/{contractId}")
    public Terms getMerchantLoan(@PathVariable UUID merchantId, @PathVariable UUID contractId) {
        merchants.require(merchantId, MerchantAccess.Permission.FINANCE_VIEW);
        var c = contract(merchantId, contractId);
        String text = contracts.termsText(c);
        return new Terms(c, contracts.getSchedule(contractId), text, LoanContractService.sha256(text), contracts.accepted(contractId));
    }

    /** The owner accepts the exact terms shown (by their SHA-256), which also authorises repayment from sales. */
    @PostMapping("/loans/{contractId}/acceptance")
    @Transactional
    public Terms acceptLoanTerms(@PathVariable UUID merchantId, @PathVariable UUID contractId, @RequestBody AcceptRequest req) {
        var access = owner(merchantId);
        contract(merchantId, contractId);
        var accepted = contracts.acceptTerms(contractId, access.actor().subject(), req == null ? null : req.termsSha256());
        sweeps.authorizeSweep(contractId, "accepted-terms:" + LoanContractService.sha256(contracts.termsText(accepted)));
        return getMerchantLoan(merchantId, contractId);
    }

    private MerchantAccess.Access owner(UUID merchantId) {
        var access = merchants.require(merchantId, MerchantAccess.Permission.MANAGE);
        access.actor().requireUser();
        if (!"owner".equals(access.role())) throw ApiException.forbidden("Only the business owner can do this");
        return access;
    }

    private LoanContractService.LoanContract contract(UUID merchantId, UUID contractId) {
        return contracts.getContract(contractId).filter(c -> c.borrowerId().equals(merchantId))
                .orElseThrow(() -> ApiException.notFound("Loan not found"));
    }
}
