package com.elepay.fx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

class FxTreasuryRevaluationScalingTest {

    @SuppressWarnings("unchecked")
    private static long revalue(String currency, int srcExp, long positionBalance, long bogMidRateE4) {
        JdbcClient db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);

        JdbcClient.StatementSpec expSpec = mock(JdbcClient.StatementSpec.class);
        when(db.sql("SELECT exponent FROM currency WHERE code = :c")).thenReturn(expSpec);
        // Use separate stubbing per currency code
        JdbcClient.StatementSpec srcExpSpec = mock(JdbcClient.StatementSpec.class);
        JdbcClient.MappedQuerySpec<Integer> srcQs = mock(JdbcClient.MappedQuerySpec.class);
        when(srcQs.optional()).thenReturn(Optional.of(srcExp));
        when(srcExpSpec.query(Integer.class)).thenReturn(srcQs);

        JdbcClient.StatementSpec ghsExpSpec = mock(JdbcClient.StatementSpec.class);
        JdbcClient.MappedQuerySpec<Integer> ghsQs = mock(JdbcClient.MappedQuerySpec.class);
        when(ghsQs.optional()).thenReturn(Optional.of(2));
        when(ghsExpSpec.query(Integer.class)).thenReturn(ghsQs);

        when(expSpec.param("c", currency)).thenReturn(srcExpSpec);
        when(expSpec.param("c", "GHS")).thenReturn(ghsExpSpec);

        long[] captured = new long[1];
        JdbcClient.StatementSpec insertSpec = mock(JdbcClient.StatementSpec.class);
        when(db.sql(contains("INSERT INTO treasury_fx_position_snapshot"))).thenReturn(insertSpec);
        when(insertSpec.param(anyString(), any())).thenAnswer(inv -> {
            if ("revaluedGhsAmount".equals(inv.getArgument(0))) {
                captured[0] = inv.getArgument(1);
            }
            return insertSpec;
        });
        when(insertSpec.update()).thenReturn(1);

        JdbcClient.StatementSpec selectSpec = mock(JdbcClient.StatementSpec.class);
        when(db.sql(contains("FROM treasury_fx_position_snapshot"))).thenReturn(selectSpec);
        when(selectSpec.param(anyString(), any())).thenReturn(selectSpec);
        JdbcClient.MappedQuerySpec<FxTreasuryRevaluationService.TreasuryFxSnapshot> snapQs =
                mock(JdbcClient.MappedQuerySpec.class);
        when(snapQs.single()).thenAnswer(inv -> new FxTreasuryRevaluationService.TreasuryFxSnapshot(
                UUID.randomUUID(), LocalDate.of(2026, 12, 22), currency, positionBalance, bogMidRateE4,
                captured[0], captured[0], OffsetDateTime.now()));
        when(selectSpec.query(any(RowMapper.class))).thenReturn(snapQs);

        return new FxTreasuryRevaluationService(db, null)
                .recordDailyPositionSnapshot(LocalDate.of(2026, 12, 22), currency, positionBalance, bogMidRateE4, 0L)
                .revaluedGhsAmount();
    }

    @Test
    void scalesByCurrencyExponentWithHalfUpRounding() {
        // JPY (0 decimals): 1000 JPY @ 0.1050 GHS/JPY (1050 e4) = 105.00 GHS = 10,500 pesewas
        assertThat(revalue("JPY", 0, 1_000L, 1_050L)).isEqualTo(10_500L);
        // KWD (3 decimals): 1.000 KWD (1000 fils) @ 50.0000 GHS/KWD (500_000 e4) = 50.00 GHS = 5,000 pesewas
        assertThat(revalue("KWD", 3, 1_000L, 500_000L)).isEqualTo(5_000L);
        // USD (2 decimals) HALF_UP: 101 * 50 / 10_000 = 0.505 -> 1 (truncation would give 0)
        assertThat(revalue("USD", 2, 101L, 50L)).isEqualTo(1L);
    }
}
