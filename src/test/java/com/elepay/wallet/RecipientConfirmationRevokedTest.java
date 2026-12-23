package com.elepay.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import java.lang.reflect.Constructor;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

class RecipientConfirmationRevokedTest {

    private static Object newRecipientConfirmation(UUID id, UUID sender, UUID recipient, String status) throws Exception {
        Class<?> confClass = Class.forName("com.elepay.wallet.RecipientConfirmations$Confirmation");
        Constructor<?> ctor = confClass.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        return ctor.newInstance(id, sender, "wallet", "233241234567", null, recipient,
                "customer:" + recipient + ":available:GHS", "Ama Mensah", status,
                OffsetDateTime.now().plusMinutes(5), 1000L, "GHS");
    }

    @Test
    @SuppressWarnings("unchecked")
    void recipientConfirmationsPreviewDistinguishesRevokedFromUsed() throws Exception {
        JdbcClient db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        Wallets wallets = mock(Wallets.class);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        UUID confId = UUID.randomUUID();

        var service = new RecipientConfirmations(db, wallets, null, null, null, null, null, null, tm, 300, 10, 100, 10);
        when(wallets.customer(any())).thenReturn(sender);

        var jwt = org.springframework.security.oauth2.jwt.Jwt.withTokenValue("test-token")
                .header("alg", "none").subject("cust-1").build();
        var auth = new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(jwt, List.of());
        SecurityContextHolder.getContext().setAuthentication(auth);
        try {
            when(db.sql(anyString()).param("id", confId).query(any(RowMapper.class)).optional())
                    .thenReturn(Optional.of(newRecipientConfirmation(confId, sender, recipient, "revoked")));
            assertThatThrownBy(() -> service.preview(new RecipientConfirmations.ConfirmedTransfer(confId, 1000L, "GHS")))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> {
                        ApiException api = (ApiException) ex;
                        assertThat(api.status()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(api.code()).isEqualTo("confirmation_revoked");
                    });

            when(db.sql(anyString()).param("id", confId).query(any(RowMapper.class)).optional())
                    .thenReturn(Optional.of(newRecipientConfirmation(confId, sender, recipient, "used")));
            assertThatThrownBy(() -> service.preview(new RecipientConfirmations.ConfirmedTransfer(confId, 1000L, "GHS")))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> {
                        ApiException api = (ApiException) ex;
                        assertThat(api.status()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(api.code()).isEqualTo("confirmation_used");
                    });
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void walletsSendDistinguishesRevokedFromUsed() {
        JdbcClient db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        TransferLimits limits = mock(TransferLimits.class);
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        UUID confId = UUID.randomUUID();
        Wallets wallets = new Wallets(db, null, null, null, limits, null, null, null);

        // Stub customer row locks returning active sender & recipient
        when(db.sql(org.mockito.ArgumentMatchers.contains("FROM customer"))
                .param("sender", sender).param("recipient", recipient)
                .query(UUID.class).list())
                .thenReturn(List.of(sender, recipient));

        // Capture the RowMapper passed for recipient_confirmation query and invoke it with a ResultSet
        var revokedRs = mock(java.sql.ResultSet.class);
        var usedRs = mock(java.sql.ResultSet.class);
        try {
            for (var rs : List.of(revokedRs, usedRs)) {
                when(rs.getObject(1, UUID.class)).thenReturn(confId);
                when(rs.getObject(2, UUID.class)).thenReturn(sender);
                when(rs.getString(3)).thenReturn("wallet");
                when(rs.getObject(4, UUID.class)).thenReturn(recipient);
                when(rs.getObject(6, OffsetDateTime.class)).thenReturn(OffsetDateTime.now().plusMinutes(5));
                when(rs.getObject(7, Long.class)).thenReturn(1000L);
                when(rs.getString(8)).thenReturn("GHS");
                when(rs.getString(9)).thenReturn("233241234567");
                when(rs.getString(10)).thenReturn("customer:" + recipient + ":available:GHS");
            }
            when(revokedRs.getString(5)).thenReturn("revoked");
            when(usedRs.getString(5)).thenReturn("used");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        var confSpec = mock(JdbcClient.StatementSpec.class);
        var currentRs = new java.util.concurrent.atomic.AtomicReference<java.sql.ResultSet>(revokedRs);
        when(db.sql(org.mockito.ArgumentMatchers.contains("recipient_confirmation"))).thenReturn(confSpec);
        when(confSpec.param("id", confId)).thenReturn(confSpec);
        when(confSpec.query(any(RowMapper.class))).thenAnswer(inv -> {
            RowMapper<Object> mapper = inv.getArgument(0);
            Object row = mapper.mapRow(currentRs.get(), 0);
            JdbcClient.MappedQuerySpec<Object> mapped = mock(JdbcClient.MappedQuerySpec.class);
            when(mapped.optional()).thenReturn(Optional.of(row));
            return mapped;
        });

        assertThatThrownBy(() -> wallets.send(sender, "scope", "k1", recipient, 1000L, confId, null, null, "GHS", false))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(api.code()).isEqualTo("confirmation_revoked");
                });

        currentRs.set(usedRs);

        assertThatThrownBy(() -> wallets.send(sender, "scope", "k2", recipient, 1000L, confId, null, null, "GHS", false))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(api.code()).isEqualTo("confirmation_used");
                });
    }
}
