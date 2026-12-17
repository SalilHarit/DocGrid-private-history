package com.codeforgelabs.docgrid.document.api;

import com.codeforgelabs.docgrid.document.application.DocumentExtractionService;
import com.codeforgelabs.docgrid.document.application.DocumentExtractionService.Extraction;
import java.security.Principal;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("dev")
class DocumentExtractionController {
    private final DocumentExtractionService extraction;

    DocumentExtractionController(DocumentExtractionService extraction) {
        this.extraction = extraction;
    }

    @PostMapping("/api/v1/documents/{id}/extract-text")
    Extraction extract(Principal principal, @PathVariable UUID id) {
        return extraction.extract(principal.getName(), id);
    }
}
