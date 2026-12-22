package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.embedding.BoundedEmbeddingAdapter;
import com.codeforgelabs.docgrid.embedding.BoundedEmbeddingAdapter.Purpose;
import com.codeforgelabs.docgrid.embedding.LocalOllamaEmbedding;
import java.net.URI;
import java.util.*;

/** Explicit JavaExec smoke with synthetic text only; not discovered by JUnit. */
public final class LocalEmbeddingSmoke {
    public static void main(String[] args){
        String url=Objects.requireNonNull(System.getenv("DOCGRID_OLLAMA_URL"),"Local URL required");
        String digest=Objects.requireNonNull(System.getenv("DOCGRID_OLLAMA_MODEL_DIGEST"),"Model digest required");
        long started=System.nanoTime();
        try(var local=new LocalOllamaEmbedding(URI.create(url),digest)){
            var docs=local.embed(Purpose.DOCUMENT,List.of(
                "Customer approves payment for the invoice today.",
                "The invoice payment has been approved by the customer.",
                "A mountain river flows through a forest."));
            var query=local.embed(Purpose.QUERY,List.of("approved invoice payment")).getFirst();
            double related=BoundedEmbeddingAdapter.cosine(query,docs.get(0));
            double unrelated=BoundedEmbeddingAdapter.cosine(query,docs.get(2));
            double repeat=BoundedEmbeddingAdapter.cosine(docs.get(0),docs.get(0));
            if(docs.size()!=3||query.length!=768||Math.abs(repeat-1)>1e-5
                ||!Double.isFinite(related)||!Double.isFinite(unrelated))
                throw new IllegalStateException("Unexpected real model output");
            System.out.printf(Locale.ROOT,
                "DG015_REAL_EMBEDDING_SMOKE model=%s digest=%s dimension=%d related=%.5f unrelated=%.5f elapsed_ms=%d%n",
                LocalOllamaEmbedding.MODEL,digest,query.length,related,unrelated,
                java.time.Duration.ofNanos(System.nanoTime()-started).toMillis());
        }
    }
}
