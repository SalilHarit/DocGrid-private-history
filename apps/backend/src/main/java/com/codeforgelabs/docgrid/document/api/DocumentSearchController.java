package com.codeforgelabs.docgrid.document.api;

import com.codeforgelabs.docgrid.document.application.DocumentSearchService;
import java.security.Principal;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("dev")
@ConditionalOnProperty(name="docgrid.search.enabled",havingValue="true")
@RequestMapping("/api/v1/search")
public final class DocumentSearchController {
    private final DocumentSearchService search;
    public DocumentSearchController(DocumentSearchService search){this.search=search;}
    @GetMapping
    public ResponseEntity<DocumentSearchService.Response> find(Principal principal,
            @RequestParam("q") String query,@RequestParam(defaultValue="20") int limit){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(search.find(principal.getName(),query,limit));
    }
}
