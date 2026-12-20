package com.codeforgelabs.docgrid.job.api;

import com.codeforgelabs.docgrid.job.application.JobSubmissionService;
import com.codeforgelabs.docgrid.job.application.JobSubmissionService.JobStatus;

import java.net.URI;
import java.security.Principal;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("dev")
@RequestMapping("/api/v1/jobs")
class JobController {

    private final JobSubmissionService jobs;

    JobController(JobSubmissionService jobs) {
        this.jobs = jobs;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<JobStatus> submit(
            Principal principal,
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody Submission request) {

        JobStatus result = jobs.submit(
                principal.getName(),
                key,
                request.versionId(),
                request.type());

        return ResponseEntity.accepted()
                .location(URI.create("/api/v1/jobs/" + result.id()))
                .cacheControl(CacheControl.noStore())
                .body(result);
    }

    @GetMapping("/{id}")
    ResponseEntity<JobStatus> get(
            Principal principal, @PathVariable UUID id) {

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(jobs.get(principal.getName(), id));
    }

    record Submission(UUID versionId, String type) {}
}
