package com.codeforgelabs.docgrid.document.api;

import com.codeforgelabs.docgrid.document.application.DocumentComparisonService;
import java.security.Principal;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("dev")
@ConditionalOnProperty(name="docgrid.search.enabled",havingValue="true")
@RequestMapping("/api/v1/compare")
public final class DocumentComparisonController {
    private final DocumentComparisonService comparison;
    public DocumentComparisonController(DocumentComparisonService comparison){this.comparison=comparison;}
    @GetMapping
    public ResponseEntity<DocumentComparisonService.Comparison> compare(Principal principal,
            @RequestParam("left") UUID left,@RequestParam("right") UUID right){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(comparison.compare(principal.getName(),left,right));
    }
}
