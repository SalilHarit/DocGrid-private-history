package com.codeforgelabs.docgrid.storage;

import java.util.UUID;

public record ResultContent(
        UUID documentId,
        String outcome,
        String text) {
}
