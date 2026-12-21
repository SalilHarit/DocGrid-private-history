package com.codeforgelabs.docgrid.index;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public final class InboxRepository {
    public enum Outcome { APPLIED,DUPLICATE }
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    public InboxRepository(DataSource source){
        this.jdbc=new JdbcTemplate(source);jdbc.setQueryTimeout(5);
        this.tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(10);
    }

    public Outcome accept(String key,String body) {
        var e=JobCompletedEvent.parse(key,body);
        byte[] hash=digest(body);
        return tx.execute(status->{
            jdbc.execute("SET LOCAL lock_timeout = '3s'");
            int inserted=jdbc.update("""
                INSERT INTO docgrid_index.inbox_event(consumer_name,event_id,envelope_sha256)
                VALUES ('result-index-v1',?,?) ON CONFLICT DO NOTHING
                """,e.eventId(),hash);
            if(inserted==0){
                byte[] saved=jdbc.queryForObject("""
                    SELECT envelope_sha256 FROM docgrid_index.inbox_event
                    WHERE consumer_name='result-index-v1' AND event_id=?
                    """,byte[].class,e.eventId());
                if(saved==null || !MessageDigest.isEqual(saved,hash))
                    throw new IllegalArgumentException("Conflicting event identity");
                return Outcome.DUPLICATE;
            }
            jdbc.update("""
                INSERT INTO docgrid_index.completed_job(job_id,event_id,document_id,version_id,
                    workspace_id,processor_version,result_sha256,result_size_bytes,occurred_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """,e.jobId(),e.eventId(),e.documentId(),e.versionId(),e.workspaceId(),e.processorVersion(),
                HexFormat.of().parseHex(e.resultSha256()),e.resultSizeBytes(),e.occurredAt());
            return Outcome.APPLIED;
        });
    }
    private static byte[] digest(String body){
        try{return MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
}
