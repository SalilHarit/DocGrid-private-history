package com.codeforgelabs.docgrid.job.api;

import com.codeforgelabs.docgrid.job.application.JobCancellationService;
import com.codeforgelabs.docgrid.job.application.JobCancellationService.Cancellation;
import com.codeforgelabs.docgrid.job.application.JobCancellationService.CancellationState;

import java.security.Principal;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("dev")
@RequestMapping("/api/v1/jobs")
class JobCancellationController {

    private final JobCancellationService cancellation;

    JobCancellationController(
            JobCancellationService cancellation) {

        this.cancellation = cancellation;
    }

    @PostMapping("/{id}/cancel")
    ResponseEntity<Cancellation> cancel(
            @PathVariable("id") UUID id,
            Principal principal) {

        var result = cancellation.cancel(
                principal.getName(), id);

        HttpStatus status =
                result.state() == CancellationState.CANCELLED
                        ? HttpStatus.OK
                        : HttpStatus.ACCEPTED;

        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .body(result);
    }
}
