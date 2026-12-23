package com.elepay.rails.iso20022.nativewire;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import com.elepay.rails.iso20022.BankMessages.TransactionStatus;

/** Committed before external credit; never replay a credit on an ambiguous response. */
final class NativeCorrelations {
    record Credit(String ref,String rail,String contract,String destinationMac,long amount,String currency,TransactionStatus status,boolean localRejected) {}
    private final JdbcClient db;
    private final TransactionTemplate tx;
    NativeCorrelations(JdbcClient db,PlatformTransactionManager manager) {
        this.db=db;tx=new TransactionTemplate(manager);tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    boolean claim(Credit c) {
        return Boolean.TRUE.equals(tx.execute(s->db.sql("""
                INSERT INTO iso20022_edge_credit(canonical_ref,rail_id,bank_contract,destination_mac,amount,currency,status,local_rejected)
                VALUES(:ref,:rail,:contract,:dst,:amt,:cur,:status,:local) ON CONFLICT DO NOTHING
                """).param("ref",c.ref()).param("rail",c.rail()).param("contract",c.contract())
                .param("dst",c.destinationMac()).param("amt",c.amount()).param("cur",c.currency()).param("status",c.status().name()).param("local",c.localRejected()).update()==1));
    }
    boolean exists(String ref) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM iso20022_edge_credit WHERE canonical_ref=:ref)").param("ref",ref).query(Boolean.class).single();
    }
    <T> T locked(String ref,Function<Optional<Credit>,T> fn) {
        return tx.execute(s->fn.apply(db.sql("SELECT * FROM iso20022_edge_credit WHERE canonical_ref=:ref FOR UPDATE")
                .param("ref",ref).query((r,i)->new Credit(r.getString("canonical_ref"),r.getString("rail_id"),
                        r.getString("bank_contract"),r.getString("destination_mac"),r.getLong("amount"),r.getString("currency"),
                        TransactionStatus.valueOf(r.getString("status")),r.getBoolean("local_rejected"))).optional()));
    }
    void record(Credit c,TransactionStatus status) {
        if(status==TransactionStatus.UNKNOWN)return;
        if(db.sql("""
                UPDATE iso20022_edge_credit SET status=:status,updated_at=now() WHERE canonical_ref=:ref
                AND bank_contract=:contract AND (status IN ('UNKNOWN','PDNG') OR status=:status)
                """).param("status",status.name()).param("ref",c.ref()).param("contract",c.contract()).update()!=1)
            throw new IllegalStateException("Conflicting native bank response");
    }
    boolean canSend(Credit c) {
        return db.sql("SELECT NOT query_started FROM iso20022_edge_credit WHERE canonical_ref=:ref").param("ref",c.ref()).query(Boolean.class).single();
    }
    boolean queryPermitted(Credit c) {
        return db.sql("UPDATE iso20022_edge_credit SET query_started=true WHERE canonical_ref=:ref AND created_at <= now()-interval '90 seconds'")
                .param("ref",c.ref()).update()==1;
    }
}
