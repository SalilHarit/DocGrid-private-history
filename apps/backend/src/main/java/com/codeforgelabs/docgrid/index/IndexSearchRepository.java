package com.codeforgelabs.docgrid.index;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** Internal search candidates only. Never an authorization boundary. */
public final class IndexSearchRepository {
    public record Hit(UUID jobId, UUID documentId, UUID versionId, UUID workspaceId,
                      UUID ownerId, String processorVersion, String resultSha256,
                      long resultSizeBytes, int chunkNo, double score) {}
    private final JdbcTemplate jdbc;

    public IndexSearchRepository(DataSource source) {
        jdbc = new JdbcTemplate(source);
        jdbc.setQueryTimeout(5);
    }

    public UUID generation(UUID workspace,UUID owner){
        Objects.requireNonNull(workspace);Objects.requireNonNull(owner);
        return jdbc.queryForObject("""
            SELECT COALESCE((SELECT generation FROM docgrid_index.search_generation
                WHERE workspace_id=? AND owner_id=?),'00000000-0000-0000-0000-000000000000'::uuid)
            """,UUID.class,workspace,owner);
    }

    public List<Hit> find(UUID workspace, UUID owner, String query, int limit) {
        Objects.requireNonNull(workspace);
        Objects.requireNonNull(owner);
        if (query == null || query.isBlank() || query.indexOf(0)>=0
                || query.getBytes(StandardCharsets.UTF_8).length>256
                || limit<1 || limit>50) {
            throw new IllegalArgumentException("Invalid search query or limit");
        }
        return jdbc.query("""
            WITH q AS (SELECT plainto_tsquery('pg_catalog.simple'::regconfig,?) AS terms),
            ranked AS (
                SELECT DISTINCT ON (p.job_id)
                    p.job_id,p.document_id,p.version_id,p.workspace_id,r.owner_id,
                    p.processor_version,encode(p.result_sha256,'hex') AS digest,
                    p.result_size_bytes,c.chunk_no,ts_rank(c.lexemes,q.terms) AS score
                FROM docgrid_index.search_chunk c
                JOIN docgrid_index.indexed_result r ON r.job_id=c.job_id
                JOIN docgrid_index.completed_job p ON p.job_id=c.job_id
                JOIN docgrid_index.index_admission a ON a.job_id=c.job_id
                CROSS JOIN q
                WHERE p.workspace_id=? AND r.owner_id=? AND a.state='INDEXED'
                    AND numnode(q.terms)>0 AND c.lexemes @@ q.terms
                ORDER BY p.job_id,score DESC,c.chunk_no
            )
            SELECT * FROM ranked ORDER BY score DESC,job_id LIMIT ?
            """,(r,n)->new Hit(r.getObject("job_id",UUID.class),r.getObject("document_id",UUID.class),
                r.getObject("version_id",UUID.class),r.getObject("workspace_id",UUID.class),
                r.getObject("owner_id",UUID.class),r.getString("processor_version"),r.getString("digest"),
                r.getLong("result_size_bytes"),r.getInt("chunk_no"),r.getDouble("score")),
            query,workspace,owner,limit);
    }
}
