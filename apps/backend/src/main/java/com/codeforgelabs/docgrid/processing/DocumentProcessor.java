package com.codeforgelabs.docgrid.processing;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

public interface DocumentProcessor {

    enum Outcome {
        EXTRACTED,
        OCR_REQUIRED
    }

    record Result(Outcome outcome, String text) {}

    record Limits(
            int maxPages,
            int maxTextBytes,
            Duration timeout) {

        public Limits {

            if (maxPages < 1 || maxTextBytes < 1
                    || timeout == null
                    || timeout.isZero()
                    || timeout.isNegative()) {

                throw new IllegalArgumentException(
                        "Extraction limits must be positive");
            }
        }
    }

    final class PolicyExceeded extends IOException {

        public PolicyExceeded(String message) {
            super(message);
        }
    }

    final class InvalidPdf extends IOException {

        public InvalidPdf(String message) {
            super(message);
        }

        public InvalidPdf(String message, Throwable cause) {
            super(message, cause);
        }
    }

    Result process(Path file, Limits limits) throws IOException;
}
