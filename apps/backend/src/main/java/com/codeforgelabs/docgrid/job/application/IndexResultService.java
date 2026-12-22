package com.codeforgelabs.docgrid.job.application;

import com.codeforgelabs.docgrid.storage.PublishedResult;
import com.codeforgelabs.docgrid.storage.PublishedResultReader;
import java.io.IOException;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("dev")
@ConditionalOnProperty(name={"docgrid.jobs.remote.enabled","docgrid.index.results.enabled"},havingValue="true")
public final class IndexResultService {
    private final JdbcTemplate jdbc;
    private final PublishedResultReader reader;
    public IndexResultService(JdbcTemplate jdbc,PublishedResultReader reader){this.jdbc=jdbc;this.reader=reader;}

    public record IndexResult(UUID jobId,UUID eventId,UUID documentId,UUID versionId,UUID workspaceId,
        UUID ownerId,String processorVersion,String resultSha256,long resultSizeBytes,String outcome,String text){}
    private record Canonical(UUID document,UUID version,UUID workspace,UUID owner,String processor,
                             UUID token,PublishedResult result){}

    public IndexResult read(UUID job,UUID event){
        // Authoritative completed job only. The caller never supplies a key or lease.
        var rows=jdbc.query("""
            SELECT j.document_id,j.version_id,j.workspace_id,j.owner_id,j.processor_version,
                   a.id AS token,j.result_key,encode(j.result_sha256,'hex') AS digest,j.result_size_bytes
            FROM docgrid.processing_job j
            JOIN docgrid.outbox_event e ON e.aggregate_id=j.id AND e.event_id=?
            JOIN docgrid.job_attempt a ON a.job_id=j.id AND a.outcome='SUCCEEDED'
              AND j.result_key=concat('job-results/',j.id,'/',a.id,'/result.json')
            WHERE j.id=? AND j.state='SUCCEEDED' AND j.result_integrity_version=1
              AND e.type='JobCompleted' AND e.aggregate_version=1 AND e.schema_version=1
            """,(r,n)->new Canonical(r.getObject("document_id",UUID.class),r.getObject("version_id",UUID.class),
                r.getObject("workspace_id",UUID.class),r.getObject("owner_id",UUID.class),r.getString("processor_version"),
                r.getObject("token",UUID.class),new PublishedResult(r.getString("result_key"),r.getLong("result_size_bytes"),r.getString("digest"))),event,job);
        if(rows.size()!=1)throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var c=rows.getFirst();
        // No DB transaction or row lock spans the object store read.
        try{
            var content=reader.readVerified(job,c.token(),c.document(),c.result())
                .orElseThrow(()->new ResponseStatusException(HttpStatusCode.valueOf(422)));
            return new IndexResult(job,event,c.document(),c.version(),c.workspace(),c.owner(),c.processor(),
                c.result().sha256(),c.result().sizeBytes(),content.outcome(),content.text());
        }catch(IOException failure){throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);}
    }
}
