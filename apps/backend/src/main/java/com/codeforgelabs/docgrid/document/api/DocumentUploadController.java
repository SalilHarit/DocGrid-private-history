package com.codeforgelabs.docgrid.document.api;

import com.codeforgelabs.docgrid.document.application.DocumentUploadService;
import com.codeforgelabs.docgrid.document.application.DocumentUploadService.UploadResult;
import jakarta.servlet.MultipartConfigElement;
import java.io.IOException;
import java.net.URI;
import java.security.Principal;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("dev")
class DocumentUploadController {
    private final DocumentUploadService uploads;
    private final long maxFileSize;

    DocumentUploadController(DocumentUploadService uploads, MultipartConfigElement multipart) {
        this.uploads = uploads;
        maxFileSize = multipart.getMaxFileSize();
    }

    @GetMapping("/api/v1/csrf")
    CsrfToken csrf(CsrfToken token) {
        return token;
    }

    @PostMapping(path = "/api/v1/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<UploadResult> upload(@RequestPart("file") List<MultipartFile> files, Principal principal) {
        if (files.size() != 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Supply exactly one PDF file");
        }
        MultipartFile file = files.getFirst();
        try (var input = file.getInputStream()) {
            UploadResult result = uploads.upload(input, maxFileSize, file.getOriginalFilename(), principal.getName());
            return ResponseEntity.created(URI.create("/api/v1/documents/" + result.id())).body(result);
        } catch (IOException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Upload could not complete");
        }
    }
}
