package com.elepay.lending;

import com.elepay.ledger.Ledger;
import com.elepay.identity.Actor;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LoanContractService {

    private final JdbcClient db;
    private final LoanProductService productService;
    private final LendingConfigService configService;
    private final Ledger ledger;
    public static final String FUNDING = "system:lending_funding:GHS";
    /** Days an approved offer stays open; the schedule runs from approval, so an older offer is already overdue. */
    private int offerValidDays = 14;

    @org.springframework.beans.factory.annotation.Value("${elepay.lending.offer-valid-days:14}")
    void setOfferValidDays(int days) {
        this.offerValidDays = days;
    }

    private void requireOfferCurrent(LoanContract c) {
        LocalDate today = LocalDate.now();
        if (!c.maturityDate().isAfter(today) || c.startDate().isBefore(today.minusDays(offerValidDays))) {
            throw new IllegalStateException("This loan offer has expired; risk must approve a new one");
        }
    }


    public LoanContractService(JdbcClient db, LoanProductService productService, LendingConfigService configService, Ledger ledger) {
        this.db = db;
        this.productService = productService;
        this.configService = configService;
        this.ledger = ledger;
    }

    public record Installment(
            UUID id,
            UUID contractId,
            int installmentNumber,
            LocalDate dueDate,
            long principalDuePesewas,
            long interestDuePesewas,
            long feesDuePesewas,
            long principalPaidPesewas,
            long interestPaidPesewas,
            long feesPaidPesewas,
            long penaltyPaidPesewas,
            String status,
            OffsetDateTime paidAt
    ) {}

    public record LoanContract(
            UUID id,
            UUID applicationId,
            String contractReference,
            UUID borrowerId,
            UUID productId,
            long principalPesewas,
            long originationFeePesewas,
            long totalInterestPesewas,
            long totalRepaymentPesewas,
            long outstandingPrincipalPesewas,
            long outstandingInterestPesewas,
            long outstandingFeesPesewas,
            long outstandingPenaltiesPesewas,
            int tenorDays,
            int dailySweepBps,
            OffsetDateTime disbursedAt,
            LocalDate startDate,
            LocalDate maturityDate,
            String status,
            String delinquencyState,
            int daysPastDue,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {}

    record AppRow(UUID id, UUID applicantId, UUID productId, long approvedAmount, int tenorDays, String status) {}

    @Transactional
    public LoanContract generateContract(UUID applicationId) {
        var app = db.sql("""
            SELECT id, applicant_id, product_id, max_approved_pesewas, tenor_days, status
            FROM loan_application
            WHERE id = ? FOR UPDATE
        """).param(applicationId)
        .query((rs, rowNum) -> new AppRow(
                rs.getObject("id", UUID.class),
                rs.getObject("applicant_id", UUID.class),
                rs.getObject("product_id", UUID.class),
                rs.getLong("max_approved_pesewas"),
                rs.getInt("tenor_days"),
                rs.getString("status")
        )).optional().orElseThrow(() -> new IllegalArgumentException("Application not found: " + applicationId));

        if (!"APPROVED".equals(app.status())) {
            throw new IllegalStateException("Application is not approved: " + app.status());
        }

        if (db.sql("SELECT count(*) FROM loan_contract WHERE application_id = ?").param(applicationId).query(Long.class).single() != 0) {
            throw new IllegalStateException("A contract already exists for this application");
        }
        var product = productService.getProductById(app.productId())
                .orElseThrow(() -> new IllegalArgumentException("Product not found: " + app.productId()));

        long principal = app.approvedAmount();
        long originationFee = BigInteger.valueOf(principal)
                .multiply(BigInteger.valueOf(product.originationFeeBps()))
                .divide(BigInteger.valueOf(10000L)).longValueExact();

        long totalInterest;
        if ("MERCHANT_CASH_ADVANCE".equals(product.productType())) {
            totalInterest = BigInteger.valueOf(principal)
                    .multiply(BigInteger.valueOf(product.interestRateBps()))
                    .divide(BigInteger.valueOf(10000L)).longValueExact();
        } else {
            totalInterest = BigInteger.valueOf(principal)
                    .multiply(BigInteger.valueOf(product.interestRateBps()))
                    .multiply(BigInteger.valueOf(app.tenorDays()))
                    .divide(BigInteger.valueOf(3650000L)).longValueExact();
        }

        long totalRepayment = Math.addExact(Math.addExact(principal, totalInterest), originationFee);
        UUID contractId = UUID.randomUUID();
        String contractReference = "LN-" + System.currentTimeMillis() + "-" + contractId.toString().substring(0, 8).toUpperCase();
        LocalDate startDate = LocalDate.now();
        LocalDate maturityDate = startDate.plusDays(app.tenorDays());

        db.sql("""
            INSERT INTO loan_contract
            (id, application_id, contract_reference, borrower_id, product_id,
             principal_pesewas, origination_fee_pesewas, total_interest_pesewas,
             total_repayment_pesewas, outstanding_principal_pesewas,
             outstanding_interest_pesewas, outstanding_fees_pesewas,
             outstanding_penalties_pesewas, tenor_days, daily_sweep_bps,
             start_date, maturity_date, status, delinquency_state, days_past_due)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, 'ACTIVE', 'PERFORMING', 0)
        """).params(contractId, applicationId, contractReference, app.applicantId(), app.productId(),
                principal, originationFee, totalInterest, totalRepayment, principal, totalInterest,
                originationFee, app.tenorDays(), product.dailySweepBps(), startDate, maturityDate)
        .update();

        // Generate Installments
        int installmentCount = Math.max(1, app.tenorDays() / 30);
        long installmentPrincipal = principal / installmentCount;
        long residualPrincipal = principal - (installmentPrincipal * installmentCount);

        long installmentInterest = totalInterest / installmentCount;
        long residualInterest = totalInterest - (installmentInterest * installmentCount);

        for (int i = 1; i <= installmentCount; i++) {
            UUID instId = UUID.randomUUID();
            LocalDate dueDate = startDate.plusDays(30L * i);
            if (i == installmentCount) {
                dueDate = maturityDate;
            }

            long pDue = installmentPrincipal + (i == installmentCount ? residualPrincipal : 0);
            long iDue = installmentInterest + (i == installmentCount ? residualInterest : 0);
            long fDue = (i == 1) ? originationFee : 0L; // Origination fee due with 1st installment

            db.sql("""
                INSERT INTO loan_repayment_schedule
                (id, contract_id, installment_number, due_date, principal_due_pesewas,
                 interest_due_pesewas, fees_due_pesewas, principal_paid_pesewas,
                 interest_paid_pesewas, fees_paid_pesewas, penalty_paid_pesewas, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0, 0, 0, 'PENDING')
            """).params(instId, contractId, i, dueDate, pDue, iDue, fDue)
            .update();
        }

        return getContract(contractId).orElseThrow();
    }

    @Transactional
    public LoanContract disburse(UUID contractId, boolean isSimulation) {
        Actor.current().require(com.elepay.identity.Duty.FINANCE);
        configService.assertPermitted(isSimulation);
        db.sql("SELECT id FROM loan_contract WHERE id = ? FOR UPDATE").param(contractId).query(UUID.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Contract not found: " + contractId));
        LoanContract contract = getContract(contractId)
                .orElseThrow(() -> new IllegalArgumentException("Contract not found: " + contractId));

        if (contract.disbursedAt() != null) {
            throw new IllegalStateException("Contract already disbursed on " + contract.disbursedAt());
        }

        if (!"ACTIVE".equals(contract.status())) throw new IllegalStateException("Loan is not active");
        requireOfferCurrent(contract);
        String disburser = Actor.current().subject();
        record AcceptanceGate(boolean accepted, String reviewedBy, String termsHash, String acceptedBy,
                              String sweepMandate, String sweepAuthorizedBy) {}
        var gate = db.sql("""
                SELECT c.accepted_at IS NOT NULL, a.reviewed_by, c.accepted_terms_sha256, c.accepted_by,
                       c.sweep_mandate, c.sweep_authorized_by
                FROM loan_contract c JOIN loan_application a ON a.id = c.application_id WHERE c.id = ?""")
                .param(contractId).query((rs, n) -> new AcceptanceGate(rs.getBoolean(1), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6))).single();
        if (!gate.accepted() || gate.acceptedBy() == null) throw new IllegalStateException("The borrower has not accepted the loan terms");
        String currentTermsHash = sha256(termsText(contract));
        if (!currentTermsHash.equals(gate.termsHash())) throw new IllegalStateException("Accepted loan terms no longer match the contract");
        if (contract.dailySweepBps() <= 0) throw new IllegalStateException("This loan has no repayment method (no sales sweep)");
        if (disburser.equals(gate.reviewedBy())) throw new IllegalStateException("The person who approved the loan can't also disburse it");
        if (!("accepted-terms:" + currentTermsHash).equals(gate.sweepMandate())
                || !gate.acceptedBy().equals(gate.sweepAuthorizedBy())) {
            throw new IllegalStateException("A repayment mandate for the accepted terms is required before disbursement");
        }
        if (db.sql("SELECT count(*) FROM loan_application WHERE id = ? AND reviewed_by IS NOT NULL AND review_evidence IS NOT NULL AND status = 'APPROVED'")
                .param(contract.applicationId()).query(Long.class).single() != 1) throw new IllegalStateException("Verified credit review required");
        String borrower = borrowerAccount(contract);
        ledger.openSystem(FUNDING, "clearing", Ledger.GHS, false);
        // Origination fee is due on repayment as specified by the schedule; do not deduct it twice.
        long netDisbursement = contract.principalPesewas();
        var posted = ledger.post(Ledger.Posting.of("loan-disbursement", contractId.toString(), "loan_disbursement", List.of(
                Ledger.Leg.debit(FUNDING, netDisbursement), Ledger.Leg.credit(borrower, netDisbursement))));
        UUID txnId = UUID.randomUUID();
        String txnRef = "TXN-DSB-" + contract.contractReference();

        db.sql("""
            INSERT INTO loan_transaction
            (id, contract_id, transaction_type, amount_pesewas, principal_component_pesewas,
             interest_component_pesewas, fee_component_pesewas, penalty_component_pesewas, reference, notes, journal_tx)
            VALUES (?, ?, 'DISBURSEMENT', ?, ?, 0, 0, 0, ?, ?, ?)
        """).params(txnId, contractId, netDisbursement, contract.principalPesewas(),
                txnRef, "Prefunded loan principal credited to borrower; fee due on repayment", posted.transactionId())
        .update();

        db.sql("""
            UPDATE loan_contract
            SET disbursed_at = now(), disbursed_by = ?, updated_at = now()
            WHERE id = ?
        """).params(disburser, contractId).update();

        return getContract(contractId).orElseThrow();
    }

    /** The terms a borrower agrees to, in a fixed text form whose SHA-256 is recorded on acceptance. */
    public String termsText(LoanContract c) {
        return String.join("\n",
                "contract=" + c.contractReference(), "principal_pesewas=" + c.principalPesewas(),
                "origination_fee_pesewas=" + c.originationFeePesewas(), "total_interest_pesewas=" + c.totalInterestPesewas(),
                "total_repayment_pesewas=" + c.totalRepaymentPesewas(), "tenor_days=" + c.tenorDays(),
                "daily_sweep_bps=" + c.dailySweepBps(), "start_date=" + c.startDate(), "maturity_date=" + c.maturityDate());
    }

    public static String sha256(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Records the borrower's acceptance of exactly these terms. The caller must have checked the borrower is the
     * merchant owner. {@code termsSha256} must match the current terms, so a borrower can't accept terms that
     * changed after they read them.
     */
    @Transactional
    public LoanContract acceptTerms(UUID contractId, String acceptedBy, String termsSha256) {
        db.sql("SELECT id FROM loan_contract WHERE id = ? FOR UPDATE").param(contractId).query(UUID.class)
                .optional().orElseThrow(() -> new IllegalArgumentException("Contract not found"));
        LoanContract c = getContract(contractId).orElseThrow();
        if (c.disbursedAt() != null || !"ACTIVE".equals(c.status())) throw new IllegalStateException("This loan can no longer be accepted");
        requireOfferCurrent(c);
        String expected = sha256(termsText(c));
        if (!expected.equalsIgnoreCase(termsSha256 == null ? "" : termsSha256.strip())) {
            throw new IllegalArgumentException("The terms have changed; read them again before accepting");
        }
        if (db.sql("SELECT count(*) FROM loan_contract WHERE id = ? AND accepted_at IS NOT NULL AND accepted_terms_sha256 IS DISTINCT FROM ?")
                .params(contractId, expected).query(Long.class).single() != 0) {
            throw new IllegalStateException("Previously accepted loan terms changed; reissue the contract");
        }
        db.sql("""
                UPDATE loan_contract SET accepted_at = COALESCE(accepted_at, now()), accepted_by = COALESCE(accepted_by, ?),
                       accepted_terms_sha256 = COALESCE(accepted_terms_sha256, ?), updated_at = now()
                WHERE id = ?""").params(acceptedBy, expected, contractId).update();
        return getContract(contractId).orElseThrow();
    }

    public boolean accepted(UUID contractId) {
        return db.sql("SELECT accepted_at IS NOT NULL FROM loan_contract WHERE id = ?").param(contractId)
                .query(Boolean.class).optional().orElse(false);
    }

    public List<LoanContract> contractsFor(UUID borrowerId) {
        return db.sql("SELECT id FROM loan_contract WHERE borrower_id = ? ORDER BY created_at DESC LIMIT 100")
                .param(borrowerId).query(UUID.class).list().stream()
                .map(id -> getContract(id).orElseThrow()).toList();
    }

    public Optional<UUID> contractForApplication(UUID applicationId) {
        return db.sql("SELECT id FROM loan_contract WHERE application_id = ?").param(applicationId).query(UUID.class).optional();
    }

    String borrowerAccount(LoanContract contract) {
        String type = db.sql("SELECT applicant_type FROM loan_application WHERE id = ?").param(contract.applicationId()).query(String.class).single();
        String owner = switch (type) { case "MERCHANT" -> "merchant"; case "CUSTOMER" -> "customer"; default -> throw new IllegalStateException("Unsupported borrower type"); };
        String code = Ledger.code(owner, contract.borrowerId(), "available", Ledger.GHS);
        if (ledger.account(code).isEmpty()) throw new IllegalStateException("Borrower has no enrolled ledger account");
        return code;
    }

    public Optional<LoanContract> getContract(UUID contractId) {
        return db.sql("""
            SELECT id, application_id, contract_reference, borrower_id, product_id,
                   principal_pesewas, origination_fee_pesewas, total_interest_pesewas,
                   total_repayment_pesewas, outstanding_principal_pesewas,
                   outstanding_interest_pesewas, outstanding_fees_pesewas,
                   outstanding_penalties_pesewas, tenor_days, daily_sweep_bps,
                   disbursed_at, start_date, maturity_date, status, delinquency_state,
                   days_past_due, created_at, updated_at
            FROM loan_contract
            WHERE id = ?
        """).param(contractId)
        .query((rs, rowNum) -> new LoanContract(
                rs.getObject("id", UUID.class),
                rs.getObject("application_id", UUID.class),
                rs.getString("contract_reference"),
                rs.getObject("borrower_id", UUID.class),
                rs.getObject("product_id", UUID.class),
                rs.getLong("principal_pesewas"),
                rs.getLong("origination_fee_pesewas"),
                rs.getLong("total_interest_pesewas"),
                rs.getLong("total_repayment_pesewas"),
                rs.getLong("outstanding_principal_pesewas"),
                rs.getLong("outstanding_interest_pesewas"),
                rs.getLong("outstanding_fees_pesewas"),
                rs.getLong("outstanding_penalties_pesewas"),
                rs.getInt("tenor_days"),
                rs.getInt("daily_sweep_bps"),
                rs.getObject("disbursed_at", OffsetDateTime.class),
                rs.getObject("start_date", LocalDate.class),
                rs.getObject("maturity_date", LocalDate.class),
                rs.getString("status"),
                rs.getString("delinquency_state"),
                rs.getInt("days_past_due"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class)
        )).optional();
    }

    public List<Installment> getSchedule(UUID contractId) {
        return db.sql("""
            SELECT id, contract_id, installment_number, due_date, principal_due_pesewas,
                   interest_due_pesewas, fees_due_pesewas, principal_paid_pesewas,
                   interest_paid_pesewas, fees_paid_pesewas, penalty_paid_pesewas,
                   status, paid_at
            FROM loan_repayment_schedule
            WHERE contract_id = ?
            ORDER BY installment_number ASC
        """).param(contractId)
        .query((rs, rowNum) -> new Installment(
                rs.getObject("id", UUID.class),
                rs.getObject("contract_id", UUID.class),
                rs.getInt("installment_number"),
                rs.getObject("due_date", LocalDate.class),
                rs.getLong("principal_due_pesewas"),
                rs.getLong("interest_due_pesewas"),
                rs.getLong("fees_due_pesewas"),
                rs.getLong("principal_paid_pesewas"),
                rs.getLong("interest_paid_pesewas"),
                rs.getLong("fees_paid_pesewas"),
                rs.getLong("penalty_paid_pesewas"),
                rs.getString("status"),
                rs.getObject("paid_at", OffsetDateTime.class)
        )).list();
    }
}
