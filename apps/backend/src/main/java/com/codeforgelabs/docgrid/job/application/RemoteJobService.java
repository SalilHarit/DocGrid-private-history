package com.codeforgelabs.docgrid.job.application;

import com.codeforgelabs.docgrid.storage.PublishedResult;
import com.codeforgelabs.docgrid.storage.PublishedResultVerifier;
import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatusCode;
import com.codeforgelabs.docgrid.processing.ProcessingFailure;
import java.util.UUID;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("dev")
@ConditionalOnProperty(name = "docgrid.jobs.remote.enabled", havingValue = "true")
public class RemoteJobService {
    private final JobCoordinationPort jobs;
    private final JdbcTemplate jdbc;
    private final PublishedResultVerifier verifier;
    public RemoteJobService(JobCoordinationPort jobs, JdbcTemplate jdbc, PublishedResultVerifier verifier) {
        this.jobs = jobs; this.jdbc = jdbc; this.verifier = verifier;
    }
    public Optional<RemoteClaim> claim(String worker) {
        return describe(jobs.claimNext(worker));
    }
    public Optional<RemoteClaim> claim(String worker, Set<String> processors) {
        return describe(jobs.claimNext(worker, processors));
    }
    private Optional<RemoteClaim> describe(Optional<JobClaim> claim) {
        return claim.map(c -> jdbc.queryForObject("""
            SELECT o.id, o.storage_key, o.size_bytes, encode(o.sha256,'hex') AS digest
            FROM docgrid.document_version v JOIN docgrid.stored_object o ON o.id=v.object_id
            WHERE v.id=? AND v.document_id=?
            """, (r,n) -> new RemoteClaim(c,r.getObject("id",UUID.class),r.getString("storage_key"),
                r.getLong("size_bytes"),r.getString("digest")),c.versionId(),c.documentId()));
    }
    private boolean owns(String worker, UUID job, UUID token) {
        // Attempt identity is immutable under the runtime database role.
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM docgrid.job_attempt WHERE id=? AND job_id=? AND worker_id=?)
            """, Boolean.class,token,job,worker));
    }
    public boolean heartbeat(String worker, UUID job, UUID token) {
        return owns(worker,job,token) && jobs.heartbeat(job,token);
    }
    public boolean cancelled(String worker, UUID job, UUID token) {
        return owns(worker,job,token) && jobs.acknowledgeCancellation(job,token);
    }
    public boolean fail(String worker, UUID job, UUID token, String code) {
        if (!owns(worker,job,token)) return false;
        if ("RESULT_STORAGE_UNAVAILABLE".equals(code)) return jobs.fail(job,token,code,true);
        ProcessingFailure.Code parsed;
        try { parsed=ProcessingFailure.Code.valueOf(code); }
        catch (IllegalArgumentException | NullPointerException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST); }
        if (parsed.disposition()==ProcessingFailure.Disposition.ADMISSION_REJECTED)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return jobs.fail(job,token,code,parsed.disposition()==ProcessingFailure.Disposition.RETRYABLE);
    }

    private Optional<CompletionState> completionState(String worker, UUID job, UUID token) {
        return jdbc.query("""
                SELECT j.document_id, j.state, j.lease_token,
                    j.lease_until > clock_timestamp() AS live, a.outcome,
                    j.result_key, encode(j.result_sha256, 'hex') AS digest,
                    j.result_size_bytes, j.result_integrity_version
                FROM docgrid.job_attempt a
                JOIN docgrid.processing_job j ON j.id = a.job_id
                WHERE a.id = ? AND a.job_id = ? AND a.worker_id = ?
                """, (r, n) -> new CompletionState(
                    r.getObject("document_id", UUID.class), r.getString("state"),
                    r.getObject("lease_token", UUID.class), r.getBoolean("live"),
                    r.getString("outcome"), r.getString("result_key"),
                    r.getString("digest"), r.getObject("result_size_bytes", Long.class),
                    r.getInt("result_integrity_version")), token, job, worker)
                .stream().findFirst();
    }

    private record CompletionState(UUID documentId, String state, UUID leaseToken,
            boolean live, String outcome, String key, String digest, Long size, int version) {
        boolean replay(PublishedResult result) {
            return "SUCCEEDED".equals(state) && "SUCCEEDED".equals(outcome) && version == 1
                    && result.key().equals(key) && result.sha256().equals(digest)
                    && size != null && result.sizeBytes() == size;
        }
        boolean running(UUID token) {
            return "RUNNING".equals(state) && "RUNNING".equals(outcome)
                    && token.equals(leaseToken) && live;
        }
    }

    // Do not hold a database transaction while fetching bytes from object storage.
    public boolean complete(String worker, UUID job, UUID token, PublishedResult result) {
        if (!PublishedResult.keyFor(job, token).equals(result.key())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var found = completionState(worker, job, token);
        if (found.isEmpty()) return false;
        var state = found.get();
        if (state.replay(result)) return true;
        if (!state.running(token)) return false;
        try {
            if (!verifier.verify(job, token, state.documentId(), result)) {
                // Another identical completion may already have committed.
                if (completionState(worker, job, token).filter(s -> s.replay(result)).isPresent()) return true;
                throw new ResponseStatusException(HttpStatusCode.valueOf(422));
            }
        } catch (IOException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        // The existing repository rechecks the live lease under its row lock.
        if (jobs.complete(job, token, result)) return true;
        return completionState(worker, job, token).filter(s -> s.replay(result)).isPresent();
    }
}
