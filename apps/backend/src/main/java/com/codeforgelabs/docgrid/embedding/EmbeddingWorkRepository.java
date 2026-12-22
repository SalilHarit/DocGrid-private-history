package com.codeforgelabs.docgrid.embedding;

import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public final class EmbeddingWorkRepository {
    public static final String MODEL_SHA256="0a109f422b47e3a30ba2b10eca18548e944e8a23073ee3f3e947efcf3c45e59f";
    public record Claim(UUID jobId,String modelSha256,int chunkNo,String text,UUID token,int attempt){}
    public enum Error { UNAVAILABLE,INVALID_INPUT }
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    public EmbeddingWorkRepository(DataSource source){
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
                    SELECT job_id,model_sha256,chunk_no FROM docgrid_index.embedding_work
                    WHERE model_sha256=? AND state='RUNNING' AND attempts=3 AND lease_until<=clock_timestamp()
                    ORDER BY lease_until,job_id,chunk_no LIMIT 32 FOR UPDATE SKIP LOCKED
                )
                UPDATE docgrid_index.embedding_work w SET state='FAILED',lease_token=NULL,
                    lease_until=NULL,last_error='LEASE_EXPIRED'
                FROM expired e WHERE (w.job_id,w.model_sha256,w.chunk_no)=(e.job_id,e.model_sha256,e.chunk_no)
                """,MODEL_SHA256);
            return jdbc.query("""
                WITH candidate AS (
                    SELECT job_id,model_sha256,chunk_no FROM docgrid_index.embedding_work
                    WHERE model_sha256=? AND attempts<3 AND (
                        (state='QUEUED' AND next_attempt_at<=clock_timestamp())
                        OR (state='RUNNING' AND lease_until<=clock_timestamp()))
                    ORDER BY queued_at,job_id,chunk_no LIMIT 1 FOR UPDATE SKIP LOCKED
                ), claimed AS (
                    UPDATE docgrid_index.embedding_work w SET state='RUNNING',attempts=w.attempts+1,
                        lease_token=?,lease_until=clock_timestamp()+interval '120 seconds',last_error=NULL
                    FROM candidate c WHERE (w.job_id,w.model_sha256,w.chunk_no)=(c.job_id,c.model_sha256,c.chunk_no)
                    RETURNING w.job_id,w.model_sha256,w.chunk_no,w.lease_token,w.attempts
                )
                SELECT c.*,substring(r.content_text FROM c.chunk_no*288+1 FOR 320) AS body
                FROM claimed c JOIN docgrid_index.indexed_result r ON r.job_id=c.job_id
                """,(r,n)->new Claim(r.getObject("job_id",UUID.class),r.getString("model_sha256"),
                    r.getInt("chunk_no"),r.getString("body"),r.getObject("lease_token",UUID.class),
                    r.getInt("attempts")),MODEL_SHA256,UUID.randomUUID()).stream().findFirst();
        });
    }
    public boolean complete(Claim claim,float[] vector){
        Objects.requireNonNull(claim);
        if(!MODEL_SHA256.equals(claim.modelSha256()))throw new IllegalArgumentException("Model mismatch");
        String literal=vectorLiteral(vector);
        return Boolean.TRUE.equals(tx.execute(status->{
            jdbc.execute("SET LOCAL lock_timeout='3s'");
            return jdbc.update("""
                UPDATE docgrid_index.embedding_work SET state='EMBEDDED',embedding=CAST(? AS docgrid_vector.vector),
                    lease_token=NULL,lease_until=NULL,last_error=NULL
                WHERE job_id=? AND model_sha256=? AND chunk_no=? AND state='RUNNING'
                    AND lease_token=? AND lease_until>clock_timestamp()
                """,literal,claim.jobId(),claim.modelSha256(),claim.chunkNo(),claim.token())==1;
        }));
    }
    public boolean fail(Claim claim,Error error,boolean retryable){
        Objects.requireNonNull(claim);Objects.requireNonNull(error);
        if(!MODEL_SHA256.equals(claim.modelSha256()))throw new IllegalArgumentException("Model mismatch");
        return Boolean.TRUE.equals(tx.execute(status->{
            jdbc.execute("SET LOCAL lock_timeout='3s'");
            return jdbc.update("""
                UPDATE docgrid_index.embedding_work SET
                    state=CASE WHEN ? AND attempts<3 THEN 'QUEUED' ELSE 'FAILED' END,
                    next_attempt_at=clock_timestamp()+(attempts*interval '2 seconds'),
                    lease_token=NULL,lease_until=NULL,last_error=?
                WHERE job_id=? AND model_sha256=? AND chunk_no=? AND state='RUNNING'
                    AND lease_token=? AND lease_until>clock_timestamp()
                """,retryable,error.name(),claim.jobId(),claim.modelSha256(),claim.chunkNo(),claim.token())==1;
        }));
    }
    public static String vectorLiteral(float[] v){
        if(v==null||v.length!=BoundedEmbeddingAdapter.DIMENSIONS)
            throw new IllegalArgumentException("Invalid vector dimensions");
        double squares=0;
        var literal=new StringJoiner(",","[","]");
        for(float x:v){
            if(!Float.isFinite(x))throw new IllegalArgumentException("Invalid vector element");
            squares+=(double)x*x;
            literal.add(Float.toString(x));
        }
        double norm=Math.sqrt(squares);
        if(norm<0.999||norm>1.001)throw new IllegalArgumentException("Vector must have unit norm");
        return literal.toString();
    }
}
