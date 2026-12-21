package com.codeforgelabs.docgrid.document.application;

import com.codeforgelabs.docgrid.processing.DocumentProcessor;
import java.util.UUID;

/**
 * Immutable result of document text extraction.
 * Independent of the extraction service implementation.
 */
public record Extraction(
        UUID documentId,
        DocumentProcessor.Outcome outcome,
        String text) {}
