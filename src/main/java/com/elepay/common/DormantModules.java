package com.elepay.common;

import java.io.IOException;
import java.util.List;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;

/**
 * Keeps modules that are not part of the launch scope out of the running application.
 *
 * <p>Licensed product modules (credit, lending, savings and spending insights, bills, agents, chargeback
 * settlement and rolling reserves) are no longer dormant: their code loads inert and every entry point is gated
 * by an operations console switch that is off until the single main administrator turns it on after licensing
 * (KillSwitchService.LICENSED_MODULES). What stays here is code that must never run from the console:
 * cross-merchant settlement netting, which offsets one merchant's collections against another's and conflicts
 * with BoG Notice BG/GOV/SEC/2026/43 on merchant collection funds (ELEPAY settles each merchant gross), and the
 * enterprise package, which is outside the reviewed launch scope. They are not instantiated unless
 * {@code elepay.dormant-modules.enabled=true}, which production refuses.
 *
 * <p>Single unused classes that can post to the ledger are listed in {@link #CLASSES} and handled the same way.
 *
 * <p>Deliberately NOT dormant (launch scope): cards and the card rail, point of sale, and the AI/ML fraud
 * and risk engine ({@code com.elepay.risk}). The AI customer features ({@code com.elepay.growth}) and the
 * AI forecasting models (in {@code com.elepay.credit}) are off for launch.
 */
public final class DormantModules implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    public static final String PROPERTY = "elepay.dormant-modules.enabled";

    /** Packages excluded from component scanning when dormant modules are disabled. */
    public static final List<String> PACKAGES = List.of(
            "com.elepay.enterprise.");

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        boolean enabled = context.getEnvironment().getProperty(PROPERTY, Boolean.class, false);
        if (!enabled) {
            context.getBeanFactory().registerSingleton("dormantModulesExcludeFilter", new ExcludeFilter());
        }
    }

    /**
     * Individual classes in launch-scope packages that nothing calls but that can post to the ledger. They are
     * kept out of the running application with the dormant packages, so one new caller cannot start moving
     * money through a path that was never reviewed for launch (core audit, 2026-12-13).
     */
    public static final List<String> CLASSES = List.of(
            // Duplicates the ledger holds CheckoutDisputeService already places for live disputes.
            "com.elepay.settlement.DisputeChargebackSettlementService",
            // Creates a contract and disburses in one step, so the borrower can never accept the terms first.
            "com.elepay.lending.LoanOriginationEngine",
            "com.elepay.cell.GlobalCellDirectoryService",
            "com.elepay.fx.FxTreasuryRevaluationService",
            "com.elepay.reconciliation.TenWayClearingReconciliationEngine",
            "com.elepay.reconciliation.ComprehensiveFinancialReconciliationService",
            "com.elepay.risk.DisputeEvidenceService",
            // Gross settlement per merchant only: netting across merchants is never offered.
            "com.elepay.settlement.SettlementNettingService");

    public static boolean isDormant(String className) {
        if (className == null) return false;
        String outer = className.contains("$") ? className.substring(0, className.indexOf('$')) : className;
        return PACKAGES.stream().anyMatch(className::startsWith) || CLASSES.contains(outer);
    }

    static final class ExcludeFilter extends TypeExcludeFilter {
        @Override
        public boolean match(MetadataReader reader, MetadataReaderFactory factory) throws IOException {
            return isDormant(reader.getClassMetadata().getClassName());
        }

        @Override public boolean equals(Object o) { return o instanceof ExcludeFilter; }
        @Override public int hashCode() { return ExcludeFilter.class.hashCode(); }
    }
}
