package com.codeforgelabs.docgrid.processing;

import java.util.Objects;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class ProcessingFailure extends ResponseStatusException {

    public enum Disposition {
        PERMANENT,
        RETRYABLE,
        ADMISSION_REJECTED
    }

    public enum Code {

        VERSION_NOT_FOUND(
                HttpStatus.NOT_FOUND,
                Disposition.PERMANENT),

        INPUT_LIMIT_EXCEEDED(
                HttpStatus.UNPROCESSABLE_CONTENT,
                Disposition.PERMANENT),

        PROCESSING_LIMIT_EXCEEDED(
                HttpStatus.UNPROCESSABLE_CONTENT,
                Disposition.PERMANENT),

        INVALID_PDF(
                HttpStatus.UNPROCESSABLE_CONTENT,
                Disposition.PERMANENT),

        PROCESSING_IO_FAILURE(
                HttpStatus.UNPROCESSABLE_CONTENT,
                Disposition.RETRYABLE),

        STORAGE_UNAVAILABLE(
                HttpStatus.SERVICE_UNAVAILABLE,
                Disposition.RETRYABLE),

        DATABASE_UNAVAILABLE(
                HttpStatus.SERVICE_UNAVAILABLE,
                Disposition.RETRYABLE),

        CAPACITY_UNAVAILABLE(
                HttpStatus.SERVICE_UNAVAILABLE,
                Disposition.ADMISSION_REJECTED),

        INTERNAL_ERROR(
                HttpStatus.INTERNAL_SERVER_ERROR,
                Disposition.RETRYABLE);

        private final HttpStatus status;
        private final Disposition disposition;

        Code(HttpStatus status, Disposition disposition) {
            this.status = status;
            this.disposition = disposition;
        }

        public HttpStatus status() {
            return status;
        }

        public Disposition disposition() {
            return disposition;
        }
    }

    private final Code code;

    public ProcessingFailure(Code code, String reason) {
        this(code, reason, null);
    }

    public ProcessingFailure(
            Code code, String reason, Throwable cause) {

        super(Objects.requireNonNull(code).status(), reason, cause);
        this.code = code;
    }

    public Code code() {
        return code;
    }

    public Disposition disposition() {
        return code.disposition();
    }

    public boolean retryable() {
        return disposition() == Disposition.RETRYABLE;
    }
}
