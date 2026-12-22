package com.codeforgelabs.docgrid.index;

import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** Pairwise, bounded lexical baseline; caller must independently authorize the references. */
public final class IndexComparisonRepository {
    public record Reference(UUID jobId,UUID documentId,UUID versionId,String processorVersion,
                            String resultSha256,long resultSizeBytes){}
    public enum Status { INDEX_PENDING, NO_TEXT, INSUFFICIENT_TEXT, TEXT_COMPARED }
    public record Comparison(Status status,Double score){}
    private final JdbcTemplate jdbc;
    public IndexComparisonRepository(DataSource source){
        jdbc=new JdbcTemplate(source);jdbc.setQueryTimeout(5);
    }

    public Comparison compare(UUID workspace,UUID owner,Reference left,Reference right){
        Objects.requireNonNull(workspace);Objects.requireNonNull(owner);
        Objects.requireNonNull(left);Objects.requireNonNull(right);
        if(left.jobId().equals(right.jobId()))throw new IllegalArgumentException("Distinct jobs required");
        // Two exact result descriptors only; raw indexed text is not selected or granted.
        return jdbc.queryForObject("""
            WITH requested(job_id,document_id,version_id,processor_version,digest,result_size_bytes) AS (
                VALUES (?::uuid,?::uuid,?::uuid,?::text,?::text,?::bigint),
                       (?::uuid,?::uuid,?::uuid,?::text,?::text,?::bigint)
            ), matched AS (
                SELECT p.job_id,a.state
                FROM requested x
                JOIN docgrid_index.completed_job p
                  ON p.job_id=x.job_id AND p.document_id=x.document_id AND p.version_id=x.version_id
                  AND p.processor_version=x.processor_version AND encode(p.result_sha256,'hex')=x.digest
                  AND p.result_size_bytes=x.result_size_bytes
                JOIN docgrid_index.indexed_result r ON r.job_id=p.job_id
                JOIN docgrid_index.index_admission a ON a.job_id=p.job_id
                WHERE p.workspace_id=? AND r.owner_id=? AND a.state IN ('INDEXED','NO_TEXT')
            ), tokens AS (
                SELECT DISTINCT m.job_id,t.token
                FROM matched m
                JOIN docgrid_index.search_chunk c ON c.job_id=m.job_id
                CROSS JOIN LATERAL unnest(tsvector_to_array(c.lexemes)) AS t(token)
                WHERE m.state='INDEXED'
            ), counts AS (
                SELECT token,count(*) AS jobs FROM tokens GROUP BY token
            )
            SELECT (SELECT count(*) FROM matched) AS matched_count,
                (SELECT count(*) FROM matched WHERE state='NO_TEXT') AS no_text,
                (SELECT count(*) FROM tokens WHERE job_id=?) AS left_count,
                (SELECT count(*) FROM tokens WHERE job_id=?) AS right_count,
                count(*) FILTER (WHERE jobs=2) AS intersection_count,
                count(*) AS union_count
            FROM counts
            """,(r,n)->{
                if(r.getLong("matched_count")!=2)return new Comparison(Status.INDEX_PENDING,null);
                if(r.getLong("no_text")>0)return new Comparison(Status.NO_TEXT,null);
                if(r.getLong("left_count")<5||r.getLong("right_count")<5)
                    return new Comparison(Status.INSUFFICIENT_TEXT,null);
                long union=r.getLong("union_count");
                return new Comparison(Status.TEXT_COMPARED,(double)r.getLong("intersection_count")/union);
            },left.jobId(),left.documentId(),left.versionId(),left.processorVersion(),
            left.resultSha256(),left.resultSizeBytes(),right.jobId(),right.documentId(),right.versionId(),
            right.processorVersion(),right.resultSha256(),right.resultSizeBytes(),workspace,owner,left.jobId(),right.jobId());
    }
}
