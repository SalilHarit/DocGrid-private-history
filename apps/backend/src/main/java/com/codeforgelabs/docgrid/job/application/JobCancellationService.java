package com.codeforgelabs.docgrid.job.application;

import com.codeforgelabs.docgrid.identity.LocalDocumentOwner;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository;

import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("dev")
public class JobCancellationService {

    private final JobLifecycleRepository repository;

    public JobCancellationService(
            JobLifecycleRepository repository) {

        this.repository = repository;
    }

    public Cancellation cancel(
            String username, UUID jobId) {

        var owner = LocalDocumentOwner.fromUsername(username);

        try {

            var result = repository.cancel(
                    jobId,
                    owner.workspaceId(),
                    owner.ownerId());

            return switch (result) {

                case CANCELLED ->
                        new Cancellation(
                                jobId,
                                CancellationState.CANCELLED);

                case REQUESTED ->
                        new Cancellation(
                                jobId,
                                CancellationState.CANCEL_REQUESTED);

                case NOT_FOUND ->
                        throw new ResponseStatusException(
                                HttpStatus.NOT_FOUND,
                                "Resource not found");

                case CONFLICT ->
                        throw new ResponseStatusException(
                                HttpStatus.CONFLICT,
                                "Job cannot be cancelled");
            };

        } catch (DataAccessException | TransactionException failure) {

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Job cancellation unavailable");
        }
    }

    public enum CancellationState {

        CANCELLED,
        CANCEL_REQUESTED
    }

    public record Cancellation(
            UUID id,
            CancellationState state) {
    }
}
