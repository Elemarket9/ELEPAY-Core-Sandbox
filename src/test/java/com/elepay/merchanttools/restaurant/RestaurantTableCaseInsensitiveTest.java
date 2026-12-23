package com.elepay.merchanttools.restaurant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.elepay.common.ApiException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

class RestaurantTableCaseInsensitiveTest {

    @Test
    void createTableRejectsCaseInsensitiveDuplicateInSameBranch() {
        JdbcClient db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        var service = new RestaurantTableService(db, null, null);
        UUID merchantId = UUID.randomUUID();
        UUID sectionId = UUID.randomUUID();
        UUID branchId = UUID.randomUUID();

        when(db.sql(contains("lower(table_number) = lower(:tableNumber)"))
                .param("merchantId", merchantId)
                .param("branchId", branchId)
                .param("tableNumber", "t-1")
                .query(Boolean.class)
                .single()).thenReturn(true);

        assertThatThrownBy(() -> service.createTable(merchantId, sectionId, "t-1", 4, branchId))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(api.code()).isEqualTo("table_number_exists");
                });
        verify(db, never()).sql(contains("INSERT INTO restaurant_table"));
    }

    @Test
    void migrationV156ReplacesIndexWithLowerTableNumber() throws Exception {
        String sql = Files.readString(Path.of("src/main/resources/db/migration/V156__restaurant_table_number_case_insensitive.sql"));
        assertThat(sql).contains("ROW_NUMBER() OVER");
        assertThat(sql).contains("PARTITION BY merchant_id, COALESCE(branch_id, waiter_branch_id), lower(table_number)");
        assertThat(sql).contains("ORDER BY id ASC");
        assertThat(sql).contains("32 - length(suffix)");
        assertThat(sql).contains("WHERE rn > 1");
        assertThat(sql).contains("DROP INDEX IF EXISTS uq_restaurant_table_number_branch");
        assertThat(sql).contains("CREATE UNIQUE INDEX uq_restaurant_table_number_branch");
        assertThat(sql).contains("COALESCE(branch_id, waiter_branch_id)");
        assertThat(sql).contains("lower(table_number)");
        assertThat(sql).contains("NULLS NOT DISTINCT");
        assertThat(sql.indexOf("UPDATE restaurant_table")).isLessThan(sql.indexOf("CREATE UNIQUE INDEX"));
    }
}
