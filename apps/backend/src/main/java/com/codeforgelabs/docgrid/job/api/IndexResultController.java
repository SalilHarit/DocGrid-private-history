package com.codeforgelabs.docgrid.job.api;

import com.codeforgelabs.docgrid.job.application.IndexResultService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("dev")
@ConditionalOnProperty(name={"docgrid.jobs.remote.enabled","docgrid.index.results.enabled"},havingValue="true")
@RequestMapping(value="/internal/v1/index/results",headers="X-DocGrid-Indexer=1")
public final class IndexResultController {
    private final IndexResultService service;
    public IndexResultController(IndexResultService service){this.service=service;}

    @GetMapping("/{job}/{event}")
    public ResponseEntity<IndexResultService.IndexResult> read(@PathVariable UUID job,@PathVariable UUID event,
            HttpServletRequest request){
        if(!"127.0.0.1".equals(request.getRemoteAddr()) && !"0:0:0:0:0:0:0:1".equals(request.getRemoteAddr())
                && !"::1".equals(request.getRemoteAddr()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return ResponseEntity.ok().header("Cache-Control","no-store").body(service.read(job,event));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Void> rejected(ResponseStatusException failure){
        return ResponseEntity.status(failure.getStatusCode()).header("Cache-Control","no-store").build();
    }
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Void> unavailable(){
        return ResponseEntity.status(503).header("Cache-Control","no-store").build();
    }
}
