package com.codeforgelabs.docgrid.embedding;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Semaphore;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Model-independent bounded embedding port; no storage or public API side effects. */
public final class BoundedEmbeddingAdapter {
    public static final int DIMENSIONS=768;
    public static final int MAX_BATCH=4;
    public static final int MAX_INPUT_BYTES=1536;
    public enum Purpose {
        DOCUMENT("search_document: "), QUERY("search_query: ");
        final String prefix;
        Purpose(String prefix){this.prefix=prefix;}
    }
    private final EmbeddingModel model;
    private final Runnable verifyIdentity;
    private final Semaphore capacity=new Semaphore(1);
    public BoundedEmbeddingAdapter(EmbeddingModel model,Runnable verifyIdentity){
        this.model=Objects.requireNonNull(model);
        this.verifyIdentity=Objects.requireNonNull(verifyIdentity);
    }

    public List<float[]> embed(Purpose purpose,List<String> texts){
        Objects.requireNonNull(purpose);
        if(texts==null||texts.isEmpty()||texts.size()>MAX_BATCH)
            throw new IllegalArgumentException("Invalid embedding batch size");
        var prepared=new ArrayList<String>(texts.size());
        for(String text:texts){
            if(text==null||text.isBlank()||text.indexOf(0)>=0)
                throw new IllegalArgumentException("Invalid embedding content");
            String input=purpose.prefix+text;
            if(input.getBytes(StandardCharsets.UTF_8).length>MAX_INPUT_BYTES)
                throw new IllegalArgumentException("Embedding input exceeds byte budget");
            prepared.add(input);
        }
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Model calls are forbidden inside active database transactions");
        if(!capacity.tryAcquire())throw new IllegalStateException("Embedding capacity exhausted");
        try{
            verifyIdentity.run();
            List<float[]> vectors=model.embed(List.copyOf(prepared));
            verifyIdentity.run();
            if(vectors==null||vectors.size()!=texts.size())
                throw new IllegalStateException("Unexpected embedding batch response");
            var normalized=new ArrayList<float[]>(vectors.size());
            for(float[] vector:vectors)normalized.add(normalize(vector));
            return List.copyOf(normalized);
        }finally{capacity.release();}
    }

    private static float[] normalize(float[] vector){
        if(vector==null||vector.length!=DIMENSIONS)
            throw new IllegalStateException("Unexpected embedding dimensions");
        double squares=0;
        for(float v:vector){
            if(!Float.isFinite(v))throw new IllegalStateException("Non-finite embedding");
            squares+=(double)v*v;
        }
        if(!Double.isFinite(squares)||squares<=0)throw new IllegalStateException("Invalid embedding norm");
        double norm=Math.sqrt(squares);
        float[] output=new float[DIMENSIONS];
        for(int i=0;i<DIMENSIONS;i++)output[i]=(float)(vector[i]/norm);
        return output;
    }
    public static double cosine(float[] left,float[] right){
        float[] a=normalize(left),b=normalize(right);
        double dot=0;
        for(int i=0;i<DIMENSIONS;i++)dot+=(double)a[i]*b[i];
        return Math.clamp(dot,-1.0,1.0);
    }
}
