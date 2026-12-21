package com.codeforgelabs.docgrid.document.application;

import com.codeforgelabs.docgrid.processing.ExtractionCapacity;
import java.util.UUID;

/**
 * Executes version-bound extraction using an existing
 * capacity reservation.
 *
 * Implementations must preserve document authorization,
 * processing limits and reservation ownership.
 */
public interface ReservedDocumentExtraction {

    Extraction extractReservedVersion(
            UUID documentId, UUID versionId, UUID workspaceId, UUID ownerId, ExtractionCapacity.Reservation reservation);
}
