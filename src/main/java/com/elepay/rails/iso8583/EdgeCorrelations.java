package com.elepay.rails.iso8583;

import java.util.Locale;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import com.elepay.rails.iso20022.BankMessages.TransactionStatus;

/** Commit before a wire send, including when Core's caller has an open transaction. */
public final class EdgeCorrelations {
    public record Trace(String stan, String rrn) {}
    public record Credit(String reference, String route, String rrn, String stan, String routeMac, String requestMac,
                         String destinationMac, long amount, String currency, TransactionStatus status, boolean queryStarted, boolean localRejected) {}
    private final JdbcClient db;
    private final TransactionTemplate independent;
    private final int queryDelay;
    public EdgeCorrelations(JdbcClient db, PlatformTransactionManager manager) {
        this(db,manager,90);
    }
    EdgeCorrelations(JdbcClient db, PlatformTransactionManager manager, int queryDelay) {
        this.db = db;
        this.queryDelay = queryDelay;
        independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public Trace next() {
        long n = db.sql("SELECT nextval('iso8583_edge_trace_seq')").query(Long.class).single();
        String rrn = Long.toString(n,36).toUpperCase(Locale.ROOT);
        if (rrn.length() > 12) throw new IllegalStateException("ISO edge trace capacity exhausted");
        return new Trace(Iso8583Codec.decimal((n-1)%999999+1,6), "0".repeat(12-rrn.length())+rrn);
    }
    public boolean claim(Credit c) {
        return Boolean.TRUE.equals(independent.execute(s -> db.sql("""
            INSERT INTO iso8583_edge_credit(canonical_ref,rail_id,rrn,stan,route_mac,request_mac,destination_mac,amount,currency,status,local_rejected)
            VALUES (:ref,:route,:rrn,:stan,:binding,:req,:dst,:amount,:currency,:status,:localRejected)
            ON CONFLICT (canonical_ref) DO NOTHING
            """).param("ref",c.reference()).param("route",c.route()).param("rrn",c.rrn()).param("stan",c.stan())
            .param("binding",c.routeMac()).param("req",c.requestMac()).param("dst",c.destinationMac()).param("amount",c.amount())
            .param("currency",c.currency()).param("status",c.status().name()).param("localRejected",c.localRejected()).update() == 1));
    }
    /** Whether any credit, sent or tombstoned, is recorded under this reference. */
    public boolean exists(String ref) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM iso8583_edge_credit WHERE canonical_ref=:ref)")
                .param("ref",ref).query(Boolean.class).single();
    }
    public <T> T locked(String ref, java.util.function.Function<Optional<Credit>,T> work) {
        return independent.execute(s -> work.apply(db.sql("SELECT * FROM iso8583_edge_credit WHERE canonical_ref=:ref FOR UPDATE")
            .param("ref",ref).query((rs,n) -> new Credit(rs.getString("canonical_ref"),rs.getString("rail_id"),
                rs.getString("rrn"),rs.getString("stan"),rs.getString("route_mac"),rs.getString("request_mac"),rs.getString("destination_mac"),
                rs.getLong("amount"),rs.getString("currency"),TransactionStatus.valueOf(rs.getString("status")),rs.getBoolean("query_started"),rs.getBoolean("local_rejected"))).optional()));
    }
    public boolean beginQuery(Credit c) {
        return db.sql("UPDATE iso8583_edge_credit SET query_started=true WHERE canonical_ref=:ref AND created_at <= now() - make_interval(secs => :delay)")
                .param("ref",c.reference()).param("delay",queryDelay).update() == 1;
    }
    public boolean record(Credit c, TransactionStatus status) {
        if (status == TransactionStatus.UNKNOWN) return false;
        return db.sql("""
            UPDATE iso8583_edge_credit SET status=:status,updated_at=now()
            WHERE canonical_ref=:ref AND rail_id=:route AND rrn=:rrn
              AND (status IN ('UNKNOWN','PDNG') OR status=:status)
            """).param("status",status.name()).param("ref",c.reference()).param("route",c.route())
            .param("rrn",c.rrn()).update() == 1;
    }
}
