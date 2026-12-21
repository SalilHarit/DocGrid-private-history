package com.codeforgelabs.docgrid.document.api;

import com.codeforgelabs.docgrid.document.application.DocumentMetadata;
import com.codeforgelabs.docgrid.document.application.DocumentReadService;
import com.codeforgelabs.docgrid.document.application.DocumentReadService.DocumentPage;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.security.Principal;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("dev")
@RequestMapping("/api/v1/documents")
class DocumentReadController {
    private final DocumentReadService documents;

    DocumentReadController(DocumentReadService documents) {
        this.documents = documents;
    }

    @GetMapping
    DocumentPage list(Principal principal, @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return documents.list(principal.getName(), page, size);
    }

    @GetMapping("/{id}")
    DocumentMetadata get(Principal principal, @PathVariable UUID id) {
        return documents.get(principal.getName(), id);
    }

    @GetMapping("/{id}/content")
    ResponseEntity<Resource> download(Principal principal, @PathVariable UUID id) {
        var original = documents.download(principal.getName(), id);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .contentLength(original.size())
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("document-" + id + ".pdf").build().toString())
                .body(new InputStreamResource(original.content()::openStream, "Private PDF original"));
    }
}
