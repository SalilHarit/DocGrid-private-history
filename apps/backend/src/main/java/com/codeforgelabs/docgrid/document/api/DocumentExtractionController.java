package com.codeforgelabs.docgrid.document.api;

import com.codeforgelabs.docgrid.document.application.DocumentExtractionService;
import com.codeforgelabs.docgrid.document.application.DocumentExtractionService.Extraction;

import java.security.Principal;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("dev")
@RequestMapping("/api/v1/documents")
class DocumentExtractionController {

    private final DocumentExtractionService extraction;

    DocumentExtractionController(
            DocumentExtractionService extraction) {
        this.extraction = extraction;
    }

    @PostMapping("/{id}/extract-text")
    ResponseEntity<Extraction> extract(
            Principal principal,
            @PathVariable UUID id) {

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(extraction.extract(principal.getName(), id));
    }
}
