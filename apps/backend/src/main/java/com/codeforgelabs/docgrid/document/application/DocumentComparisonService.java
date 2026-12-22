package com.codeforgelabs.docgrid.document.application;

import com.codeforgelabs.docgrid.identity.LocalDocumentOwner;
import com.codeforgelabs.docgrid.index.IndexComparisonRepository.Reference;
import com.codeforgelabs.docgrid.index.SearchReader;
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
public final class DocumentComparisonService {
    private static final double ADVISORY_THRESHOLD=0.75;
    private final JdbcTemplate authority;
    private final SearchReader search;
    private record Current(UUID documentId,UUID versionId,String originalDigest,long originalSize,Reference result){}
    private record Pair(Current left,Current right){}
    public record Comparison(UUID leftDocumentId,UUID leftVersionId,UUID rightDocumentId,UUID rightVersionId,
                             String status,Double score,boolean suggestedNearDuplicate,String algorithm){}

    public DocumentComparisonService(JdbcTemplate primary,SearchReader search){
        authority=new JdbcTemplate(Objects.requireNonNull(primary.getDataSource()));
        authority.setQueryTimeout(5);
        this.search=search;
    }
    public Comparison compare(String username,UUID left,UUID right){
        if(left==null||right==null||left.equals(right))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Distinct document IDs required");
        var owner=LocalDocumentOwner.fromUsername(username);
        try{
            Pair before=current(owner,left,right);
            if(before.left().originalSize()==before.right().originalSize()&&
                before.left().originalDigest().equals(before.right().originalDigest()))
                return response(before,"EXACT_BYTES",null,false,"sha256-size-v1");
            if(before.left().result()==null||before.right().result()==null)
                return response(before,"INDEX_PENDING",null,false,"simple-lexeme-jaccard-v1");
            var comparison=search.compare(owner.workspaceId(),owner.ownerId(),before.left().result(),before.right().result());
            // Recheck both authoritative current versions and selected descriptors in one statement.
            // Never disclose the score for a pair that changed during index-side work.
            if(!before.equals(current(owner,left,right)))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Documents changed; retry comparison");
            Double score=comparison.score();
            return response(before,comparison.status().name(),score,
                score!=null&&score>=ADVISORY_THRESHOLD,"simple-lexeme-jaccard-v1");
        }catch(DataAccessException failure){
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Comparison unavailable");
        }
    }
    private static Comparison response(Pair p,String status,Double score,boolean suggestion,String algorithm){
        return new Comparison(p.left().documentId(),p.left().versionId(),
            p.right().documentId(),p.right().versionId(),status,score,suggestion,algorithm);
    }
    private Pair current(LocalDocumentOwner owner,UUID left,UUID right){
        Map<UUID,Current> rows=new HashMap<>();
        authority.query("""
            SELECT d.id AS document_id,v.id AS version_id,encode(o.sha256,'hex') AS original_digest,
                o.size_bytes AS original_size,j.id AS job_id,j.processor_version,
                encode(j.result_sha256,'hex') AS result_digest,j.result_size_bytes
            FROM docgrid.document d
            CROSS JOIN LATERAL (
                SELECT id,object_id FROM docgrid.document_version
                WHERE document_id=d.id ORDER BY version_no DESC LIMIT 1
            ) v
            JOIN docgrid.stored_object o ON o.id=v.object_id
            LEFT JOIN LATERAL (
                SELECT j.id,j.processor_version,j.result_sha256,j.result_size_bytes
                FROM docgrid.processing_job j
                WHERE j.document_id=d.id AND j.version_id=v.id
                    AND j.workspace_id=d.workspace_id AND j.owner_id=d.owner_id
                    AND j.state='SUCCEEDED' AND j.result_integrity_version=1
                    AND EXISTS (SELECT 1 FROM docgrid.job_attempt a WHERE a.job_id=j.id
                        AND a.outcome='SUCCEEDED'
                        AND j.result_key=concat('job-results/',j.id,'/',a.id,'/result.json'))
                ORDER BY j.updated_at DESC,j.id DESC LIMIT 1
            ) j ON true
            WHERE d.workspace_id=? AND d.owner_id=? AND d.id IN (?,?)
            """,(org.springframework.jdbc.core.RowCallbackHandler) r->{
                UUID doc=r.getObject("document_id",UUID.class),version=r.getObject("version_id",UUID.class),
                    job=r.getObject("job_id",UUID.class);
                Reference ref=job==null?null:new Reference(job,doc,version,r.getString("processor_version"),
                    r.getString("result_digest"),r.getLong("result_size_bytes"));
                rows.put(doc,new Current(doc,version,r.getString("original_digest"),r.getLong("original_size"),ref));
            },owner.workspaceId(),owner.ownerId(),left,right);
        if(!rows.containsKey(left)||!rows.containsKey(right))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Document not found");
        return new Pair(rows.get(left),rows.get(right));
    }
}
