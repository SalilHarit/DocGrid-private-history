package com.codeforgelabs.docgrid.index;

import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public final class IndexWorkRepository {
    public record Claim(UUID jobId,UUID eventId,UUID documentId,UUID versionId,UUID workspaceId,
        String processorVersion,String resultSha256,long resultSizeBytes,UUID token,int attempt){}
    public record Result(UUID jobId,UUID eventId,UUID documentId,UUID versionId,UUID workspaceId,
        UUID ownerId,String processorVersion,String resultSha256,long resultSizeBytes,String outcome,String text){}
    public enum Error { UNAVAILABLE,INVALID_RESULT,ACCESS_DENIED }
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    public IndexWorkRepository(DataSource source){
        jdbc=new JdbcTemplate(source);jdbc.setQueryTimeout(5);
        tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(10);
    }
    public Optional<Claim> claim(){
        return tx.execute(status->{
            jdbc.execute("SET LOCAL lock_timeout='3s'");
            jdbc.update("""
                WITH expired AS (
                  SELECT job_id FROM docgrid_index.index_admission
                  WHERE state='RUNNING' AND lease_until<=clock_timestamp() AND attempt_count=3
                  ORDER BY lease_until,job_id LIMIT 32 FOR UPDATE SKIP LOCKED
                )
                UPDATE docgrid_index.index_admission a SET state='FAILED',lease_token=NULL,
                    lease_until=NULL,last_error='LEASE_EXPIRED'
                FROM expired WHERE a.job_id=expired.job_id
                """);
            return jdbc.query("""
                WITH candidate AS (
                    SELECT job_id FROM docgrid_index.index_admission
                    WHERE attempt_count<3 AND ((state='QUEUED' AND next_attempt_at<=clock_timestamp())
                        OR (state='RUNNING' AND lease_until<=clock_timestamp()))
                    ORDER BY queued_at,job_id LIMIT 1 FOR UPDATE SKIP LOCKED
                ), claimed AS (
                    UPDATE docgrid_index.index_admission a SET state='RUNNING',
                        attempt_count=a.attempt_count+1,lease_token=?,
                        lease_until=clock_timestamp()+interval '60 seconds',last_error=NULL
                    FROM candidate WHERE a.job_id=candidate.job_id
                    RETURNING a.job_id,a.lease_token,a.attempt_count
                )
                SELECT c.job_id,p.event_id,p.document_id,p.version_id,p.workspace_id,p.processor_version,
                    encode(p.result_sha256,'hex') AS digest,p.result_size_bytes,c.lease_token,c.attempt_count
                FROM claimed c JOIN docgrid_index.completed_job p ON p.job_id=c.job_id
                """,(r,n)->new Claim(r.getObject("job_id",UUID.class),r.getObject("event_id",UUID.class),
                    r.getObject("document_id",UUID.class),r.getObject("version_id",UUID.class),
                    r.getObject("workspace_id",UUID.class),r.getString("processor_version"),r.getString("digest"),
                    r.getLong("result_size_bytes"),r.getObject("lease_token",UUID.class),r.getInt("attempt_count")),
                    UUID.randomUUID()).stream().findFirst();
        });
    }

    public boolean complete(Claim c,Result r){
        validate(c,r);
        return Boolean.TRUE.equals(tx.execute(status->{
            jdbc.execute("SET LOCAL lock_timeout='3s'");
            int changed=jdbc.update("""
                UPDATE docgrid_index.index_admission
                SET state=?,lease_token=NULL,lease_until=NULL,last_error=NULL
                WHERE job_id=? AND state='RUNNING' AND lease_token=? AND lease_until>clock_timestamp()
                """,r.outcome().equals("EXTRACTED")?"INDEXED":"NO_TEXT",c.jobId(),c.token());
            if(changed!=1)return false;
            jdbc.update("""
                INSERT INTO docgrid_index.indexed_result(job_id,owner_id,outcome,content_text)
                VALUES (?,?,?,?)
                """,c.jobId(),r.ownerId(),r.outcome(),r.text());
            return true;
        }));
    }
    public boolean fail(Claim c,Error error,boolean retryable){
        return Boolean.TRUE.equals(tx.execute(status->{
            jdbc.execute("SET LOCAL lock_timeout='3s'");
            return jdbc.update("""
                UPDATE docgrid_index.index_admission SET
                    state=CASE WHEN ? AND attempt_count<3 THEN 'QUEUED' ELSE 'FAILED' END,
                    lease_token=NULL,lease_until=NULL,last_error=?,
                    next_attempt_at=clock_timestamp()+(attempt_count*interval '2 seconds')
                WHERE job_id=? AND state='RUNNING' AND lease_token=? AND lease_until>clock_timestamp()
                """,retryable,error.name(),c.jobId(),c.token())==1;
        }));
    }
    static void validate(Claim c,Result r){
        if(r==null || !c.jobId().equals(r.jobId()) || !c.eventId().equals(r.eventId())
            || !c.documentId().equals(r.documentId()) || !c.versionId().equals(r.versionId())
            || !c.workspaceId().equals(r.workspaceId()) || r.ownerId()==null
            || !c.processorVersion().equals(r.processorVersion()) || !c.resultSha256().equals(r.resultSha256())
            || c.resultSizeBytes()!=r.resultSizeBytes() || r.text()==null || r.text().indexOf(0)>=0
            || r.text().getBytes(StandardCharsets.UTF_8).length>1048576
            || !(("EXTRACTED".equals(r.outcome())&&!r.text().isBlank()) ||
                ("OCR_REQUIRED".equals(r.outcome())&&r.text().isEmpty())))
            throw new IllegalArgumentException("Invalid index result binding");
    }
}
