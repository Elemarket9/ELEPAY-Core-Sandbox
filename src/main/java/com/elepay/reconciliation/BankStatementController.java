package com.elepay.reconciliation;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

/**
 * Finance uploads the settlement bank's SWIFT MT940/MT942 statements. Each is parsed, checked and kept as
 * reconciliation evidence with its SHA-256. Matching statement lines to ledger entries is a separate step; the
 * engines that post matches to the ledger are not part of the launch scope yet, so batches stay INGESTED.
 */
@RestController
@RequestMapping("/v1/ops/bank-statements")
class BankStatementController {
    private static final int MAX_CHARS = 2_000_000;

    private final Mt940StatementParser parser;
    private final JdbcClient db;

    BankStatementController(Mt940StatementParser parser, JdbcClient db) {
        this.parser = parser;
        this.db = db;
    }

    record UploadRequest(String bankCode, String mt940) {}

    @PostMapping
    public Mt940StatementParser.BatchIngestionResult uploadBankStatement(@RequestBody UploadRequest req) {
        Actor.current().require(Duty.FINANCE);
        if (req.bankCode() == null || !req.bankCode().strip().matches("[A-Za-z0-9_-]{2,20}")) {
            throw ApiException.badRequest("invalid_bank_code", "Enter the bank code (2 to 20 letters or digits)");
        }
        if (req.mt940() == null || req.mt940().isBlank() || req.mt940().length() > MAX_CHARS) {
            throw ApiException.badRequest("invalid_statement", "Paste the MT940 statement text (up to 2 MB)");
        }
        try {
            return parser.ingestStatement(req.bankCode().strip(), req.mt940());
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw ApiException.conflict("statement_already_ingested", "This statement has already been uploaded");
        }
    }

    record BatchView(UUID id, String batchReference, String bankCode, String accountNumber, String statementNumber,
                     String currency, long openingBalancePesewas, long closingBalancePesewas, LocalDate statementDate,
                     int totalLines, int matchedLines, int discrepancyLines, String status, OffsetDateTime createdAt) {}

    @GetMapping
    public List<BatchView> listBankStatements() {
        Actor.current().require(Duty.VIEW_FINANCE);
        return db.sql("""
                SELECT id, batch_reference, bank_code, account_number, statement_number, currency,
                       opening_balance_pesewas, closing_balance_pesewas, statement_date, total_lines, matched_lines,
                       discrepancy_lines, status, created_at
                FROM recon_bank_statement_batch ORDER BY created_at DESC LIMIT 100""")
                .query((rs, n) -> new BatchView(rs.getObject("id", UUID.class), rs.getString("batch_reference"),
                        rs.getString("bank_code"), rs.getString("account_number"), rs.getString("statement_number"),
                        rs.getString("currency"), rs.getLong("opening_balance_pesewas"), rs.getLong("closing_balance_pesewas"),
                        rs.getObject("statement_date", LocalDate.class), rs.getInt("total_lines"), rs.getInt("matched_lines"),
                        rs.getInt("discrepancy_lines"), rs.getString("status"), rs.getObject("created_at", OffsetDateTime.class)))
                .list();
    }
}
