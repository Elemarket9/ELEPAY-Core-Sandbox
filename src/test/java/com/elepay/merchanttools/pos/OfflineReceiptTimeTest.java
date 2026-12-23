package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.core.type.TypeReference;

class OfflineReceiptTimeTest {
    @Test
    void acceptsReceiptMetadataWithoutChangingTheOriginalRetryIdentity() {
        var mapper = JsonMapper.builder().build();
        String before = """
                {"offlineTxId":"offline-1","idempotencyKey":"retry-1","merchantId":null,"branchId":null,
                "terminalId":null,"cashierId":null,"customerId":null,"items":[],"discountPesewas":0,
                "taxPesewas":0,"tipPesewas":0,"totalPesewas":900,"payments":[],"conflictStrategy":"REJECT_FLAGGED",
                "discountReason":null,"managerBadgeNumber":null,"managerPin":null}
                """;
        String extended = before.stripTrailing().replace("}", ",\"tillSaleEpochMillis\":1700000000000}");
        var original = mapper.readValue(before, PosOfflineSyncService.OfflineOrderPayload.class);
        var later = mapper.readValue(extended, PosOfflineSyncService.OfflineOrderPayload.class);
        var preChangeShape = mapper.readValue(before, new TypeReference<Map<String, Object>>() {});
        assertThat(later.tillSaleEpochMillis()).isEqualTo(1700000000000L);
        assertThat(PosOfflineSyncService.computePayloadHash(later))
                .isEqualTo(PosOfflineSyncService.computePayloadHash(original))
                .isEqualTo(com.elepay.common.Idempotency.hash(preChangeShape));
    }

    @Test
    void retainsTheTillTimeButIgnoresMissingOrFutureTimeWithoutFailingASale() {
        Instant now = Instant.parse("2026-12-20T00:01:00Z");
        Instant paid = Instant.parse("2026-12-19T23:57:00Z");
        assertThat(PosOfflineSyncService.receiptSaleTime(paid.toEpochMilli(), now).toInstant()).isEqualTo(paid);
        assertThat(PosOfflineSyncService.receiptSaleTime(now.plusSeconds(1).toEpochMilli(), now)).isNull();
        assertThat(PosOfflineSyncService.receiptSaleTime(null, now)).isNull();
        assertThat(PosOfflineSyncService.receiptSaleTime(0L, now)).isNull();
    }
}
