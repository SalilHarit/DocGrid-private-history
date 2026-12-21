package com.codeforgelabs.docgrid.job.api;

import com.codeforgelabs.docgrid.job.application.RemoteJobService;
import com.codeforgelabs.docgrid.storage.PublishedResult;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.security.Principal;
import java.util.UUID;
import java.util.Set;
import com.codeforgelabs.docgrid.job.application.JobCoordinationPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@RestController
@Profile("dev")
@ConditionalOnProperty(name = "docgrid.jobs.remote.enabled", havingValue = "true")
@RequestMapping(value = "/internal/v1/jobs", headers = "X-DocGrid-Worker=1")
public class RemoteJobController {
    private static final int MAX_REQUEST_BYTES = 4096;
    private final JsonMapper json = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    private final RemoteJobService service;
    public RemoteJobController(RemoteJobService service) { this.service = service; }

    @PostMapping("/claim")
    public ResponseEntity<?> claim(Principal p, HttpServletRequest request) throws IOException {
        if (request.getInputStream().read() != -1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var headers = request.getHeaders("X-DocGrid-Processors");
        final java.util.Optional<com.codeforgelabs.docgrid.job.application.RemoteClaim> claim;
        if (!headers.hasMoreElements()) {
            claim = service.claim(p.getName());
        } else {
            String value = headers.nextElement();
            if (headers.hasMoreElements() || value.length() > 128) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            Set<String> processors;
            try {
                processors = JobCoordinationPort.validateProcessors(
                        Set.of(value.split(",", -1)));
            } catch (IllegalArgumentException invalid) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            claim = service.claim(p.getName(), processors);
        }
        return claim.isPresent() ? ResponseEntity.ok().header("Cache-Control", "no-store").body(claim.get())
                : response(true);
    }

    @PostMapping(value = "/{id}/heartbeat", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> heartbeat(Principal p, @PathVariable UUID id, HttpServletRequest request) {
        Lease body = body(request, Lease.class);
        return response(service.heartbeat(p.getName(), id, token(body.token())));
    }

    @PostMapping(value = "/{id}/cancelled", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> cancelled(Principal p, @PathVariable UUID id, HttpServletRequest request) {
        Lease body = body(request, Lease.class);
        return response(service.cancelled(p.getName(), id, token(body.token())));
    }

    @PostMapping(value = "/{id}/fail", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> fail(Principal p, @PathVariable UUID id, HttpServletRequest request) {
        Failure body = body(request, Failure.class);
        return response(service.fail(p.getName(), id, token(body.token()), body.errorCode()));
    }

    @PostMapping(value = "/{id}/complete", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> complete(Principal p, @PathVariable UUID id, HttpServletRequest request) {
        Completion body = body(request, Completion.class);
        UUID token = token(body.token());
        PublishedResult result;
        try {
            result = new PublishedResult(body.key(), body.sizeBytes(), body.sha256());
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return response(service.complete(p.getName(), id, token, result));
    }

    private <T> T body(HttpServletRequest request, Class<T> type) {
        if (request.getContentLengthLong() > MAX_REQUEST_BYTES) {
            throw new ResponseStatusException(HttpStatusCode.valueOf(413));
        }
        byte[] bytes;
        try {
            bytes = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        } catch (IOException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (bytes.length > MAX_REQUEST_BYTES) {
            throw new ResponseStatusException(HttpStatusCode.valueOf(413));
        }
        T value;
        try { value = json.readValue(bytes, type); }
        catch (Exception invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST); }
        if (value == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return value;
    }

    private static UUID token(UUID token) {
        if (token == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return token;
    }

    private static ResponseEntity<Void> response(boolean ok) {
        return ResponseEntity.status(ok ? 204 : 409).header("Cache-Control", "no-store").build();
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    public ResponseEntity<Void> unavailable() {
        return ResponseEntity.status(503).header("Cache-Control", "no-store").build();
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Void> rejected(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).header("Cache-Control", "no-store").build();
    }

    public record Lease(UUID token) {}
    public record Failure(UUID token, String errorCode) {}
    public record Completion(UUID token, String key, long sizeBytes, String sha256) {}
}
