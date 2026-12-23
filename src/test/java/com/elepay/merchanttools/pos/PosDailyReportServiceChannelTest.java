package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PosDailyReportServiceChannelTest {

    @Test
    void classifySettlementChannelReturnsUnknownForNullBlankOrInvalid() {
        assertThat(PosDailyReportService.classifySettlementChannel(null)).isEqualTo("UNKNOWN");
        assertThat(PosDailyReportService.classifySettlementChannel("")).isEqualTo("UNKNOWN");
        assertThat(PosDailyReportService.classifySettlementChannel("   ")).isEqualTo("UNKNOWN");
        assertThat(PosDailyReportService.classifySettlementChannel("BOGUS_TENDER")).isEqualTo("UNKNOWN");

        assertThat(PosDailyReportService.classifySettlementChannel("CASH")).isEqualTo("CASH");
        assertThat(PosDailyReportService.classifySettlementChannel("EXTERNAL_MOMO")).isEqualTo("EXTERNAL");
        assertThat(PosDailyReportService.classifySettlementChannel("MOMO")).isEqualTo("ELEPAY");
    }
}
