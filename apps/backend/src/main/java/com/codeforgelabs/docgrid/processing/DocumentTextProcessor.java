package com.codeforgelabs.docgrid.processing;

import java.io.IOException;
import java.nio.file.Path;

public interface DocumentTextProcessor {
    String extract(Path original) throws IOException;

    class LimitExceeded extends IOException {
        public LimitExceeded(String message) {
            super(message);
        }
    }
}
