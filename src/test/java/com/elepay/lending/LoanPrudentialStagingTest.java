package com.elepay.lending;

import com.elepay.PostgresTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class LoanPrudentialStagingTest extends PostgresTestBase {

    @Autowired
    private LoanPrudentialStagingService stagingService;

    @Autowired
    private LoanProductService productService;
    @Autowired
    private com.elepay.ledger.Ledger ledger;

    @Test
    @DisplayName("Evaluate portfolio prudential staging across performing and non-performing loans")
    void testPortfolioPrudentialStaging() {
        // Test BOG regulatory DPD staging mappings
        assertThat(LoanPrudentialStagingService.PrudentialStage.fromDpd(0))
                .isEqualTo(LoanPrudentialStagingService.PrudentialStage.STAGE_1_PERFORMING);
        assertThat(LoanPrudentialStagingService.PrudentialStage.fromDpd(30))
                .isEqualTo(LoanPrudentialStagingService.PrudentialStage.STAGE_1_PERFORMING);
        assertThat(LoanPrudentialStagingService.PrudentialStage.fromDpd(31))
                .isEqualTo(LoanPrudentialStagingService.PrudentialStage.STAGE_2_OLEM);
        assertThat(LoanPrudentialStagingService.PrudentialStage.fromDpd(60))
                .isEqualTo(LoanPrudentialStagingService.PrudentialStage.STAGE_2_OLEM);
        assertThat(LoanPrudentialStagingService.PrudentialStage.fromDpd(61))
                .isEqualTo(LoanPrudentialStagingService.PrudentialStage.STAGE_3_SUBSTANDARD);
        assertThat(LoanPrudentialStagingService.PrudentialStage.fromDpd(90))
                .isEqualTo(LoanPrudentialStagingService.PrudentialStage.STAGE_3_SUBSTANDARD);
        assertThat(LoanPrudentialStagingService.PrudentialStage.fromDpd(91))
                .isEqualTo(LoanPrudentialStagingService.PrudentialStage.STAGE_3_DOUBTFUL);
        assertThat(LoanPrudentialStagingService.PrudentialStage.fromDpd(180))
                .isEqualTo(LoanPrudentialStagingService.PrudentialStage.STAGE_3_DOUBTFUL);
        assertThat(LoanPrudentialStagingService.PrudentialStage.fromDpd(181))
                .isEqualTo(LoanPrudentialStagingService.PrudentialStage.STAGE_3_LOSS);
        assertThat(LoanPrudentialStagingService.PrudentialStage.STAGE_3_LOSS.getProvisionBps())
                .isEqualTo(10_000);

        var report1 = stagingService.evaluatePortfolioAndPostImpairment(LocalDate.now());
        assertThat(report1).isNotNull();
        assertThat(report1.totalEvaluatedContracts()).isGreaterThanOrEqualTo(0);
        assertThat(report1.totalExposurePesewas()).isGreaterThanOrEqualTo(0L);
        assertThat(report1.totalImpairmentRequiredPesewas()).isGreaterThanOrEqualTo(0L);

        // Reassessment targets the required reserve, not an additional full provision.
        assertThat(ledger.balance(LoanPrudentialStagingService.IMPAIRMENT_RESERVE))
                .isEqualTo(report1.totalImpairmentRequiredPesewas());
        var report2 = stagingService.evaluatePortfolioAndPostImpairment(LocalDate.now());
        assertThat(report2).isNotNull();
        assertThat(ledger.balance(LoanPrudentialStagingService.IMPAIRMENT_RESERVE))
                .isEqualTo(report2.totalImpairmentRequiredPesewas());
    }
}
