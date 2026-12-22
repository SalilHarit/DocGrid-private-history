package com.codeforgelabs.docgrid.document.application;

import com.codeforgelabs.docgrid.identity.LocalDocumentOwner;
import com.codeforgelabs.docgrid.index.IndexSearchRepository.Hit;
import com.codeforgelabs.docgrid.index.SearchReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("dev")
@ConditionalOnProperty(name="docgrid.search.enabled",havingValue="true")
public final class DocumentSearchService {
    public record Item(UUID documentId,UUID versionId,UUID jobId,String title,double score){}
    public record Response(List<Item> items){}
    private record Canonical(UUID document,UUID version,String title,String processor,String digest,long size){}

    private final SearchReader search;
    private final JdbcTemplate authoritative;
    public DocumentSearchService(SearchReader search,JdbcTemplate primary){
        this.search=search;
        authoritative=new JdbcTemplate(Objects.requireNonNull(primary.getDataSource()));
        authoritative.setQueryTimeout(5);
    }

    public Response find(String username,String query,int limit){
        if(query==null||query.isBlank()||query.indexOf(0)>=0||
            query.getBytes(StandardCharsets.UTF_8).length>256||limit<1||limit>50)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid search query or limit");
        var owner=LocalDocumentOwner.fromUsername(username);
        try{
            // Bounded candidate window. A stale/duplicate candidate can reduce the returned page.
            List<Hit> hits=search.find(owner.workspaceId(),owner.ownerId(),query,50);
            if(hits.isEmpty())return new Response(List.of());
            Map<UUID,Canonical> verified=verify(owner,hits);
            var seen=new HashSet<UUID>();
            var output=new ArrayList<Item>();
            for(Hit h:hits){
                Canonical c=verified.get(h.jobId());
                if(c==null||!owner.ownerId().equals(h.ownerId())||!owner.workspaceId().equals(h.workspaceId())
                    ||!c.document().equals(h.documentId())||!c.version().equals(h.versionId())
                    ||!c.processor().equals(h.processorVersion())||!c.digest().equals(h.resultSha256())
                    ||c.size()!=h.resultSizeBytes()||!Double.isFinite(h.score())||h.score()<0)
                    continue;
                if(seen.add(c.document())){
                    output.add(new Item(c.document(),c.version(),h.jobId(),c.title(),h.score()));
                    if(output.size()==limit)break;
                }
            }
            return new Response(List.copyOf(output));
        }catch(DataAccessException failure){
            // Never return unverified candidates or leak SQL/credentials on dependency failure.
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Search unavailable");
        }
    }

    private Map<UUID,Canonical> verify(LocalDocumentOwner owner,List<Hit> hits){
        // One authoritative statement/snapshot, no cross-schema joins and no distributed transaction.
        var args=new ArrayList<Object>();
        args.add(owner.workspaceId());args.add(owner.ownerId());args.add(owner.workspaceId());args.add(owner.ownerId());
        hits.forEach(h->args.add(h.jobId()));
        String placeholders=String.join(",",Collections.nCopies(hits.size(),"?"));
        String sql="""
            SELECT j.id,j.document_id,j.version_id,d.title,j.processor_version,
                   encode(j.result_sha256,'hex') AS digest,j.result_size_bytes
            FROM docgrid.processing_job j
            JOIN docgrid.document d ON d.id=j.document_id
            JOIN docgrid.document_version v ON v.id=j.version_id AND v.document_id=d.id
            WHERE d.workspace_id=? AND d.owner_id=? AND j.workspace_id=? AND j.owner_id=?
              AND j.state='SUCCEEDED' AND j.result_integrity_version=1
              AND NOT EXISTS (SELECT 1 FROM docgrid.document_version newer
                              WHERE newer.document_id=d.id AND newer.version_no>v.version_no)
              AND EXISTS (SELECT 1 FROM docgrid.job_attempt a WHERE a.job_id=j.id AND a.outcome='SUCCEEDED'
                          AND j.result_key=concat('job-results/',j.id,'/',a.id,'/result.json'))
              AND j.id IN (
            """+placeholders+")";
        Map<UUID,Canonical> found=new HashMap<>();
        authoritative.query(sql,(org.springframework.jdbc.core.RowCallbackHandler) r->
            found.put(r.getObject("id",UUID.class),new Canonical(r.getObject("document_id",UUID.class),
                r.getObject("version_id",UUID.class),r.getString("title"),r.getString("processor_version"),
                r.getString("digest"),r.getLong("result_size_bytes"))),args.toArray());
        return found;
    }
}
