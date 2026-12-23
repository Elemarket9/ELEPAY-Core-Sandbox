package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PosCashierService {
    private static final int MAX_ATTEMPTS = 5;
    private static final Set<String> VALID_ROLES = Set.of("CASHIER", "SUPERVISOR", "MANAGER");
    private final JdbcClient db;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    private final int maxAttempts;

    public PosCashierService(JdbcClient db) {
        this(db, MAX_ATTEMPTS);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PosCashierService(
            JdbcClient db,
            @org.springframework.beans.factory.annotation.Value("${elepay.pos.cashier.max-pin-attempts:5}") int maxAttempts) {
        this.db = db;
        this.maxAttempts = maxAttempts > 0 ? maxAttempts : MAX_ATTEMPTS;
    }

    public record Cashier(
            UUID id,
            UUID merchantId,
            String name,
            @com.fasterxml.jackson.annotation.JsonIgnore String pinHash,
            String badgeNumber,
            boolean isActive,
            OffsetDateTime createdAt,
            String role,
            boolean isManager
    ) {
        public Cashier(
                UUID id,
                UUID merchantId,
                String name,
                String pinHash,
                String badgeNumber,
                boolean isActive,
                OffsetDateTime createdAt
        ) {
            this(id, merchantId, name, pinHash, badgeNumber, isActive, createdAt, "CASHIER", false);
        }

        /** The hash is never part of an API response. */
        public Cashier withoutSecret() {
            return new Cashier(id, merchantId, name, null, badgeNumber, isActive, createdAt, role, isManager);
        }
    }

    public record CashierRosterEntry(UUID id, String name, boolean active, String role, boolean manager) {}

    /** Manager roster only. The query deliberately does not select a badge or any credential material. */
    public List<CashierRosterEntry> cashierRoster(UUID merchantId) {
        return db.sql("""
                SELECT id, name, is_active, role, is_manager
                FROM pos_cashier WHERE merchant_id = :merchantId ORDER BY name, id
                """).param("merchantId", merchantId)
                .query((rs, i) -> new CashierRosterEntry(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getBoolean(3), rs.getString(4), rs.getBoolean(5))).list();
    }

    public record Shift(
            UUID id,
            UUID terminalId,
            UUID cashierId,
            UUID merchantId,
            long openingBalancePesewas,
            Long closingBalancePesewas,
            long expectedCashPesewas,
            Long cashDiscrepancyPesewas,
            String status,
            OffsetDateTime shiftStart,
            OffsetDateTime shiftEnd,
            String notes
    ) {}

    private static String normalizeRole(String role, boolean isManager) {
        if (role == null || role.isBlank()) {
            return isManager ? "MANAGER" : "CASHIER";
        }
        String normalized = role.trim().toUpperCase(Locale.ROOT);
        if (!VALID_ROLES.contains(normalized)) {
            throw ApiException.badRequest("invalid_role", "Cashier role must be CASHIER, SUPERVISOR, or MANAGER");
        }
        return normalized;
    }

    @Transactional
    public Cashier registerCashier(UUID merchantId, String name, String pin, String badgeNumber) {
        return registerCashier(merchantId, name, pin, badgeNumber, "CASHIER", false);
    }

    @Transactional
    public Cashier registerCashier(UUID merchantId, String name, String pin, String badgeNumber,
                                   String role, boolean isManager) {
        if (pin == null || !pin.matches("\\d{4,8}")) {
            throw ApiException.badRequest("invalid_pin", "Cashier PIN must be 4 to 8 digits");
        }
        String normalizedRole = normalizeRole(role, isManager);
        boolean effectiveManager = isManager || "MANAGER".equals(normalizedRole);
        UUID id = UUID.randomUUID();
        String pinHash = encoder.encode(pin);

        db.sql("""
            INSERT INTO pos_cashier (id, merchant_id, name, pin_hash, badge_number, is_active, created_at, role, is_manager)
            VALUES (:id, :merchantId, :name, :pinHash, :badgeNumber, true, now(), :role, :isManager)
            """)
            .param("id", id)
            .param("merchantId", merchantId)
            .param("name", name)
            .param("pinHash", pinHash)
            .param("badgeNumber", badgeNumber)
            .param("role", normalizedRole)
            .param("isManager", effectiveManager)
            .update();

        return getCashier(id).orElseThrow().withoutSecret();
    }

    @Transactional
    public Cashier updateCashierRole(UUID merchantId, UUID cashierId, String role, boolean isManager) {
        String normalizedRole = normalizeRole(role, isManager);
        boolean effectiveManager = isManager || "MANAGER".equals(normalizedRole);
        int updated = db.sql("""
            UPDATE pos_cashier
            SET role = :role, is_manager = :isManager
            WHERE id = :id AND merchant_id = :merchantId
            """)
            .param("role", normalizedRole)
            .param("isManager", effectiveManager)
            .param("id", cashierId)
            .param("merchantId", merchantId)
            .update();
        if (updated != 1) {
            throw ApiException.notFound("Cashier not found");
        }
        return getCashier(cashierId).orElseThrow().withoutSecret();
    }

    public Optional<Cashier> getCashier(UUID id) {
        return db.sql("""
            SELECT id, merchant_id, name, pin_hash, badge_number, is_active, created_at, role, is_manager
            FROM pos_cashier WHERE id = :id
            """)
            .param("id", id)
            .query(Cashier.class)
            .optional();
    }

    public Optional<Cashier> findByBadge(UUID merchantId, String badgeNumber) {
        return db.sql("""
            SELECT id, merchant_id, name, pin_hash, badge_number, is_active, created_at, role, is_manager
            FROM pos_cashier WHERE merchant_id = :merchantId AND badge_number = :badgeNumber
            """)
            .param("merchantId", merchantId)
            .param("badgeNumber", badgeNumber)
            .query(Cashier.class)
            .optional();
    }

    @Transactional
    public boolean authenticateCashier(UUID merchantId, String badgeNumber, String pin) {
        Optional<Cashier> cashierOpt = findByBadge(merchantId, badgeNumber);
        if (cashierOpt.isEmpty() || !cashierOpt.get().isActive() || cashierOpt.get().pinHash() == null) {
            return false;
        }
        Cashier cashier = cashierOpt.get();
        var lock = db.sql("SELECT pin_failures, pin_locked_until FROM pos_cashier WHERE id = :id FOR UPDATE")
                .param("id", cashier.id())
                .query((rs, i) -> new Object[]{rs.getInt(1), rs.getObject(2, OffsetDateTime.class)})
                .single();
        OffsetDateTime lockedUntil = (OffsetDateTime) lock[1];
        if (lockedUntil != null && lockedUntil.isAfter(OffsetDateTime.now())) return false;
        if (encoder.matches(pin, cashier.pinHash())) {
            db.sql("UPDATE pos_cashier SET pin_failures = 0, pin_locked_until = NULL WHERE id = :id")
                    .param("id", cashier.id()).update();
            return true;
        }
        int failures = (Integer) lock[0] + 1;
        db.sql("""
                UPDATE pos_cashier SET pin_failures = :f,
                       pin_locked_until = CASE WHEN :f >= :max THEN now() + interval '15 minutes' END
                WHERE id = :id""")
                .param("f", failures).param("max", maxAttempts).param("id", cashier.id()).update();
        return false;
    }

    /**
     * Checks a cashier's own PIN for an action taken in their name (opening or closing their shift). Failures
     * count towards the same lockout as signing in, and are kept even when the action is refused.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, noRollbackFor = ApiException.class)
    public Cashier verifyCashierPin(UUID merchantId, UUID cashierId, String pin) {
        if (pin == null || pin.isBlank()) {
            throw ApiException.forbidden("cashier_pin_required", "The cashier's own PIN is required");
        }
        Cashier cashier = getCashier(cashierId).filter(c -> c.merchantId().equals(merchantId))
                .orElseThrow(() -> ApiException.notFound("Cashier not found"));
        if (!cashier.isActive() || cashier.pinHash() == null) {
            throw ApiException.forbidden("cashier_inactive", "This cashier has been turned off");
        }
        var lock = db.sql("SELECT pin_failures, pin_locked_until FROM pos_cashier WHERE id = :id FOR UPDATE")
                .param("id", cashier.id())
                .query((rs, i) -> new Object[]{rs.getInt(1), rs.getObject(2, OffsetDateTime.class)})
                .single();
        OffsetDateTime lockedUntil = (OffsetDateTime) lock[1];
        if (lockedUntil != null && lockedUntil.isAfter(OffsetDateTime.now())) {
            throw ApiException.forbidden("cashier_pin_locked", "This cashier's PIN is temporarily locked");
        }
        if (encoder.matches(pin, cashier.pinHash())) {
            db.sql("UPDATE pos_cashier SET pin_failures = 0, pin_locked_until = NULL WHERE id = :id")
                    .param("id", cashier.id()).update();
            return cashier.withoutSecret();
        }
        int failures = (Integer) lock[0] + 1;
        db.sql("""
                UPDATE pos_cashier SET pin_failures = :f,
                       pin_locked_until = CASE WHEN :f >= :max THEN now() + interval '15 minutes' END
                WHERE id = :id""")
                .param("f", failures).param("max", maxAttempts).param("id", cashier.id()).update();
        throw ApiException.forbidden("cashier_pin_invalid", "Wrong cashier PIN");
    }

    /** Turns a cashier off (they leave) or back on. A cashier with an open shift must have it closed first. */
    @Transactional
    public Cashier setActive(UUID merchantId, UUID cashierId, boolean active) {
        db.sql("SELECT id FROM pos_cashier WHERE id = :id AND merchant_id = :m FOR UPDATE")
                .param("id", cashierId).param("m", merchantId)
                .query(UUID.class).optional()
                .orElseThrow(() -> ApiException.notFound("Cashier not found"));
        if (!active) {
            boolean open = db.sql("SELECT count(*) FROM pos_shift WHERE cashier_id = :c AND status = 'OPEN'")
                    .param("c", cashierId).query(Long.class).single() > 0;
            if (open) {
                throw ApiException.conflict("cashier_shift_open",
                        "Close this cashier's open shift before turning them off");
            }
        }
        int updated = db.sql("""
                UPDATE pos_cashier SET is_active = :a, pin_failures = 0, pin_locked_until = NULL
                WHERE id = :id AND merchant_id = :m""")
                .param("a", active).param("id", cashierId).param("m", merchantId).update();
        if (updated != 1) throw ApiException.notFound("Cashier not found");
        return getCashier(cashierId).orElseThrow().withoutSecret();
    }

    /** Sets a new PIN, for a forgotten or shared PIN, and clears any lockout. */
    @Transactional
    public Cashier resetPin(UUID merchantId, UUID cashierId, String pin) {
        if (pin == null || !pin.matches("\\d{4,8}")) {
            throw ApiException.badRequest("invalid_pin", "Cashier PIN must be 4 to 8 digits");
        }
        int updated = db.sql("""
                UPDATE pos_cashier SET pin_hash = :h, pin_failures = 0, pin_locked_until = NULL
                WHERE id = :id AND merchant_id = :m""")
                .param("h", encoder.encode(pin)).param("id", cashierId).param("m", merchantId).update();
        if (updated != 1) throw ApiException.notFound("Cashier not found");
        return getCashier(cashierId).orElseThrow().withoutSecret();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, noRollbackFor = ApiException.class)
    public Cashier verifyManagerPin(UUID merchantId, String managerBadgeNumber, String managerPin) {
        if (managerPin == null || managerPin.isBlank()) {
            throw ApiException.forbidden("manager_pin_required", "Manager PIN is required");
        }
        if (managerBadgeNumber != null && !managerBadgeNumber.isBlank()) {
            Cashier cashier = findByBadge(merchantId, managerBadgeNumber.trim())
                    .orElseThrow(() -> ApiException.forbidden("manager_pin_invalid", "Invalid manager credentials"));
            if (!cashier.isActive() || !(cashier.isManager() || "MANAGER".equals(cashier.role())) || cashier.pinHash() == null) {
                throw ApiException.forbidden("manager_pin_invalid", "Cashier is not authorized as a manager");
            }
            var lock = db.sql("SELECT pin_failures, pin_locked_until FROM pos_cashier WHERE id = :id FOR UPDATE")
                    .param("id", cashier.id())
                    .query((rs, i) -> new Object[]{rs.getInt(1), rs.getObject(2, OffsetDateTime.class)})
                    .single();
            OffsetDateTime lockedUntil = (OffsetDateTime) lock[1];
            if (lockedUntil != null && lockedUntil.isAfter(OffsetDateTime.now())) {
                throw ApiException.forbidden("manager_pin_locked", "Manager PIN is temporarily locked");
            }
            if (encoder.matches(managerPin, cashier.pinHash())) {
                db.sql("UPDATE pos_cashier SET pin_failures = 0, pin_locked_until = NULL WHERE id = :id")
                        .param("id", cashier.id()).update();
                return cashier.withoutSecret();
            }
            int failures = (Integer) lock[0] + 1;
            db.sql("""
                    UPDATE pos_cashier SET pin_failures = :f,
                           pin_locked_until = CASE WHEN :f >= :max THEN now() + interval '15 minutes' END
                    WHERE id = :id""")
                    .param("f", failures).param("max", maxAttempts).param("id", cashier.id()).update();
            throw ApiException.forbidden("manager_pin_invalid", "Invalid manager PIN");
        }

        List<Cashier> managers = db.sql("""
                SELECT id, merchant_id, name, pin_hash, badge_number, is_active, created_at, role, is_manager
                FROM pos_cashier
                WHERE merchant_id = :m
                  AND is_active = true
                  AND (is_manager = true OR role = 'MANAGER')
                ORDER BY id ASC
                FOR UPDATE
                """)
                .param("m", merchantId)
                .query(Cashier.class)
                .list();
        if (managers.size() > 1) {
            throw ApiException.badRequest("manager_badge_required",
                    "Manager badge number is required when multiple managers are active");
        }
        if (managers.isEmpty()) {
            throw ApiException.forbidden("manager_pin_invalid", "Invalid manager PIN");
        }
        Cashier soleManager = managers.getFirst();
        Object[] lock = db.sql("SELECT pin_failures, pin_locked_until FROM pos_cashier WHERE id = :id")
                .param("id", soleManager.id())
                .query((rs, i) -> new Object[]{rs.getInt(1), rs.getObject(2, OffsetDateTime.class)})
                .single();
        OffsetDateTime lockedUntil = (OffsetDateTime) lock[1];
        if (lockedUntil != null && lockedUntil.isAfter(OffsetDateTime.now())) {
            throw ApiException.forbidden("manager_pin_locked", "Manager PIN is temporarily locked");
        }
        if (soleManager.pinHash() != null && encoder.matches(managerPin, soleManager.pinHash())) {
            db.sql("UPDATE pos_cashier SET pin_failures = 0, pin_locked_until = NULL WHERE id = :id")
                    .param("id", soleManager.id()).update();
            return soleManager.withoutSecret();
        }
        if (soleManager.pinHash() != null) {
            int failures = (Integer) lock[0] + 1;
            db.sql("""
                    UPDATE pos_cashier
                    SET pin_failures = :f,
                        pin_locked_until = CASE WHEN :f >= :max THEN now() + interval '15 minutes' ELSE pin_locked_until END
                    WHERE id = :id
                    """)
                    .param("f", failures)
                    .param("max", maxAttempts)
                    .param("id", soleManager.id())
                    .update();
        }
        throw ApiException.forbidden("manager_pin_invalid", "Invalid manager PIN");
    }

    @Transactional
    public Shift openShift(UUID terminalId, UUID cashierId, UUID merchantId, long openingBalancePesewas, String notes) {
        if (openingBalancePesewas < 0) {
            throw ApiException.badRequest("invalid_amount", "Opening balance cannot be negative");
        }
        // Serialize concurrent shift opens on the same terminal.
        db.sql("SELECT id FROM pos_terminal WHERE id = :terminalId FOR UPDATE")
                .param("terminalId", terminalId)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> ApiException.notFound("Terminal not found"));

        Optional<Shift> active = getActiveShift(terminalId);
        if (active.isPresent()) {
            throw ApiException.conflict("shift_open", "This till already has an open shift; close it first");
        }
        Boolean activeCashier = db.sql("SELECT is_active FROM pos_cashier WHERE id = :id AND merchant_id = :m FOR UPDATE")
                .param("id", cashierId).param("m", merchantId).query(Boolean.class).optional()
                .orElseThrow(() -> ApiException.notFound("Cashier not found"));
        if (!activeCashier) {
            throw ApiException.conflict("cashier_inactive", "This cashier has been turned off");
        }

        UUID shiftId = UUID.randomUUID();
        db.sql("""
            INSERT INTO pos_shift (
                id, terminal_id, cashier_id, merchant_id, opening_balance_pesewas,
                expected_cash_pesewas, status, shift_start, notes
            ) VALUES (
                :id, :terminalId, :cashierId, :merchantId, :openingBalance,
                :openingBalance, 'OPEN', now(), :notes
            )
            """)
            .param("id", shiftId)
            .param("terminalId", terminalId)
            .param("cashierId", cashierId)
            .param("merchantId", merchantId)
            .param("openingBalance", openingBalancePesewas)
            .param("notes", notes)
            .update();

        return getShift(shiftId).orElseThrow();
    }

    public Optional<Shift> getActiveShift(UUID terminalId) {
        return db.sql("""
            SELECT id, terminal_id, cashier_id, merchant_id, opening_balance_pesewas,
                   closing_balance_pesewas, expected_cash_pesewas, cash_discrepancy_pesewas,
                   status, shift_start, shift_end, notes
            FROM pos_shift
            WHERE terminal_id = :terminalId AND status = 'OPEN'
            ORDER BY shift_start DESC
            LIMIT 1
            """)
            .param("terminalId", terminalId)
            .query(Shift.class)
            .optional();
    }

    public Optional<Shift> getShift(UUID id) {
        return db.sql("""
            SELECT id, terminal_id, cashier_id, merchant_id, opening_balance_pesewas,
                   closing_balance_pesewas, expected_cash_pesewas, cash_discrepancy_pesewas,
                   status, shift_start, shift_end, notes
            FROM pos_shift WHERE id = :id
            """)
            .param("id", id)
            .query(Shift.class)
            .optional();
    }

    @Transactional
    public Shift recordCashTender(UUID shiftId, long amountPesewas) {
        db.sql("""
            UPDATE pos_shift
            SET expected_cash_pesewas = expected_cash_pesewas + :amt
            WHERE id = :id AND status = 'OPEN'
            """)
            .param("amt", amountPesewas)
            .param("id", shiftId)
            .update();

        return getShift(shiftId).orElseThrow();
    }

    @Transactional
    void recordOnlineCash(UUID terminalId, UUID merchantId, long amountPesewas) {
        // Update the open drawer in the tender transaction. If close wins the row lock,
        // the OPEN predicate is rechecked and the tender must roll back.
        int updated = db.sql("""
                UPDATE pos_shift
                SET expected_cash_pesewas = expected_cash_pesewas + :amount
                WHERE id = (
                    SELECT id FROM pos_shift
                    WHERE terminal_id = :terminal AND merchant_id = :merchant AND status = 'OPEN'
                    ORDER BY shift_start DESC LIMIT 1
                ) AND status = 'OPEN'
                """).param("amount", amountPesewas).param("terminal", terminalId)
                .param("merchant", merchantId).update();
        if (updated != 1) {
            throw ApiException.conflict("shift_required", "Open a cashier shift on this terminal before taking cash");
        }
    }

    /**
     * Adds cash from a synced offline sale to the latest shift of the cashier who took it on this till. If that shift
     * is already closed, its expected cash and discrepancy are corrected: the cash was in the drawer when it was
     * counted. Another cashier's shift is never charged with it.
     */
    @Transactional
    int recordOfflineCash(UUID terminalId, UUID cashierId, long amountPesewas) {
        return recordOfflineCash(terminalId, cashierId, amountPesewas, null);
    }

    /**
     * As above, but the cash goes to that cashier's shift that was open when the till made the sale, so a sale
     * synced after the shift closed does not land in the next shift (restaurant audit 2026-12-20). Returns 0 when
     * the cashier never had a shift on this till, so the caller can raise it for review.
     */
    @Transactional
    int recordOfflineCash(UUID terminalId, UUID cashierId, long amountPesewas, OffsetDateTime saleAt) {
        return db.sql("""
            UPDATE pos_shift
            SET expected_cash_pesewas = expected_cash_pesewas + :amt,
                cash_discrepancy_pesewas = cash_discrepancy_pesewas - :amt
            WHERE id = (SELECT id FROM pos_shift WHERE terminal_id = :t AND cashier_id = :c
                        ORDER BY (CAST(:at AS timestamptz) IS NOT NULL AND shift_start <= CAST(:at AS timestamptz)
                                  AND (shift_end IS NULL OR shift_end >= CAST(:at AS timestamptz))) DESC,
                                 shift_start DESC
                        LIMIT 1)
            """).param("amt", amountPesewas).param("t", terminalId).param("c", cashierId).param("at", saleAt).update();
    }

    @Transactional
    public Shift closeShift(UUID shiftId, long countedClosingCashPesewas, String notes) {
        if (countedClosingCashPesewas < 0) {
            throw ApiException.badRequest("invalid_amount", "Closing balance cannot be negative");
        }
        Shift shift = db.sql("""
            SELECT id, terminal_id, cashier_id, merchant_id, opening_balance_pesewas,
                   closing_balance_pesewas, expected_cash_pesewas, cash_discrepancy_pesewas,
                   status, shift_start, shift_end, notes
            FROM pos_shift WHERE id = :id FOR UPDATE
            """)
            .param("id", shiftId)
            .query(Shift.class)
            .optional()
            .orElseThrow(() -> ApiException.notFound("Shift not found"));
        if ("CLOSED".equals(shift.status())) {
            // Recover a committed close whose response the register never received.
            // An omitted note means keep the saved note, just as on the original close.
            if (shift.closingBalancePesewas() != null && shift.closingBalancePesewas() == countedClosingCashPesewas
                    && (notes == null || notes.equals(shift.notes()))) {
                return shift;
            }
            throw ApiException.conflict("shift_already_closed", "This shift is already closed with a different cash count or notes");
        }
        if (!"OPEN".equals(shift.status())) {
            throw ApiException.conflict("shift_not_open", "This shift is not open");
        }

        long discrepancy = countedClosingCashPesewas - shift.expectedCashPesewas();

        int updated = db.sql("""
            UPDATE pos_shift
            SET closing_balance_pesewas = :closing,
                cash_discrepancy_pesewas = :discrepancy,
                status = 'CLOSED',
                shift_end = now(),
                notes = COALESCE(CAST(:notes AS text), notes)
            WHERE id = :id AND status = 'OPEN'
            """)
            .param("closing", countedClosingCashPesewas)
            .param("discrepancy", discrepancy)
            .param("notes", notes)
            .param("id", shiftId)
            .update();
        if (updated != 1) {
            throw ApiException.conflict("shift_already_closed", "This shift is already closed");
        }

        return getShift(shiftId).orElseThrow();
    }
}
