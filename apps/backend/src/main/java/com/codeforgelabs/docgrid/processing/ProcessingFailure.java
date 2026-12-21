package com.codeforgelabs.docgrid.processing;

import java.util.Objects;


public final class ProcessingFailure extends RuntimeException {

    public enum Disposition {
        PERMANENT,
        RETRYABLE,
        ADMISSION_REJECTED
    }

    public enum Code {

        VERSION_NOT_FOUND(
                Disposition.PERMANENT),

        INPUT_LIMIT_EXCEEDED(
                Disposition.PERMANENT),

        PROCESSING_LIMIT_EXCEEDED(
                Disposition.PERMANENT),

        INVALID_PDF(
                Disposition.PERMANENT),

        PROCESSING_IO_FAILURE(
                Disposition.RETRYABLE),

        CONTENT_INTEGRITY_FAILURE(
                Disposition.PERMANENT),

        STORAGE_UNAVAILABLE(
                Disposition.RETRYABLE),

        DATABASE_UNAVAILABLE(
                Disposition.RETRYABLE),

        CAPACITY_UNAVAILABLE(
                Disposition.ADMISSION_REJECTED),

        INTERNAL_ERROR(
                Disposition.RETRYABLE);

        private final Disposition disposition;

        Code(Disposition disposition) {

            this.disposition = disposition;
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

        super(reason, cause);
        this.code = Objects.requireNonNull(code);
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
