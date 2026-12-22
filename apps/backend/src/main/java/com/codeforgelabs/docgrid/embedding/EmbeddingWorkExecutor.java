package com.codeforgelabs.docgrid.embedding;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** One bounded unit of work; caller owns scheduling and model lifecycle. */
public final class EmbeddingWorkExecutor {
    public enum Outcome { IDLE,EMBEDDED,RETRY_OR_FAILED,STALE }
    private final EmbeddingWorkRepository repository;
    private final Function<String,float[]> inference;
    public EmbeddingWorkExecutor(EmbeddingWorkRepository repository,Function<String,float[]> inference){
        this.repository=Objects.requireNonNull(repository);
        this.inference=Objects.requireNonNull(inference);
    }
    public static EmbeddingWorkExecutor local(EmbeddingWorkRepository repository,LocalOllamaEmbedding model){
        return new EmbeddingWorkExecutor(repository,text->
            model.embed(BoundedEmbeddingAdapter.Purpose.DOCUMENT,List.of(text)).getFirst());
    }
    public Outcome runOne(){
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Semantic execution requires no outer transaction");
        var maybe=repository.claim();
        if(maybe.isEmpty())return Outcome.IDLE;
        var claim=maybe.get();
        final float[] vector;
        try{
            if(claim.text().isBlank())return fail(claim,EmbeddingWorkRepository.Error.INVALID_INPUT,false);
            vector=inference.apply(claim.text());
            EmbeddingWorkRepository.vectorLiteral(vector);
        }catch(IllegalArgumentException invalid){
            return fail(claim,EmbeddingWorkRepository.Error.INVALID_INPUT,false);
        }catch(RuntimeException unavailable){
            return fail(claim,EmbeddingWorkRepository.Error.UNAVAILABLE,true);
        }
        // Do not interpret DB failures as inference failures. A crash or
        // ambiguous commit is resolved by authoritative lease/state on retry.
        return repository.complete(claim,vector)?Outcome.EMBEDDED:Outcome.STALE;
    }
    private Outcome fail(EmbeddingWorkRepository.Claim c,EmbeddingWorkRepository.Error e,boolean retryable){
        return repository.fail(c,e,retryable)?Outcome.RETRY_OR_FAILED:Outcome.STALE;
    }
}
