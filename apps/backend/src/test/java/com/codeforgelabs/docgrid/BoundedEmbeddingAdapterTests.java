package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.embedding.BoundedEmbeddingAdapter;
import com.codeforgelabs.docgrid.embedding.BoundedEmbeddingAdapter.Purpose;
import com.codeforgelabs.docgrid.embedding.LocalOllamaEmbedding;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BoundedEmbeddingAdapterTests {
    private static float[] vector(){
        float[] v=new float[768];v[0]=3;v[1]=4;return v;
    }
    @Test void prefixesInputsChecksIdentityTwiceAndNormalizes(){
        var model=mock(EmbeddingModel.class);var checks=new AtomicInteger();
        when(model.embed(List.of("search_document: synthetic"))).thenReturn(List.of(vector()));
        var adapter=new BoundedEmbeddingAdapter(model,checks::incrementAndGet);
        float[] v=adapter.embed(Purpose.DOCUMENT,List.of("synthetic")).getFirst();
        assertEquals(768,v.length);assertEquals(0.6,v[0],1e-6);assertEquals(0.8,v[1],1e-6);
        assertEquals(1.0,BoundedEmbeddingAdapter.cosine(v,v),1e-6);
        assertEquals(2,checks.get());
        verify(model).embed(List.of("search_document: synthetic"));
    }
    @Test void rejectsOversizeBlankAndTransactionsBeforeModelCall(){
        var model=mock(EmbeddingModel.class);var adapter=new BoundedEmbeddingAdapter(model,()->{});
        assertThrows(IllegalArgumentException.class,()->adapter.embed(Purpose.QUERY,List.of("x".repeat(1536))));
        assertThrows(IllegalArgumentException.class,()->adapter.embed(Purpose.QUERY,List.of(" ")));
        assertThrows(IllegalArgumentException.class,()->adapter.embed(Purpose.QUERY,Collections.nCopies(5,"synthetic")));
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try{
            assertThrows(IllegalStateException.class,()->adapter.embed(Purpose.QUERY,List.of("synthetic")));
        }finally{TransactionSynchronizationManager.setActualTransactionActive(false);}
        verifyNoInteractions(model);
    }
    @Test void malformedOutputAndModelFailureReleaseCapacity(){
        var model=mock(EmbeddingModel.class);var adapter=new BoundedEmbeddingAdapter(model,()->{});
        float[] nonFinite=vector();nonFinite[0]=Float.NaN;
        when(model.embed(List.of("search_query: text"))).thenReturn(List.of(new float[4]))
            .thenReturn(List.of(nonFinite)).thenReturn(List.of(new float[768]))
            .thenReturn(List.of()).thenThrow(new IllegalStateException("synthetic model unavailable"))
            .thenReturn(List.of(vector()));
        for(int i=0;i<5;i++)assertThrows(IllegalStateException.class,()->adapter.embed(Purpose.QUERY,List.of("text")));
        assertEquals(768,adapter.embed(Purpose.QUERY,List.of("text")).getFirst().length);
    }
    @Test @Timeout(15) void rejectsParallelRequestAndIdentityDrift()throws Exception{
        var model=mock(EmbeddingModel.class);
        var started=new CountDownLatch(1);var release=new CountDownLatch(1);
        var checks=new AtomicInteger();
        var adapter=new BoundedEmbeddingAdapter(model,()->{
            if(checks.incrementAndGet()==2)throw new IllegalStateException("synthetic model changed");
        });
        when(model.embed(List.of("search_query: text"))).thenAnswer(invocation->{
            started.countDown();
            if(!release.await(5,TimeUnit.SECONDS))throw new IllegalStateException("test barrier timed out");
            return List.of(vector());
        });
        try(var executor=Executors.newSingleThreadExecutor()){
            try{
                var first=executor.submit(()->adapter.embed(Purpose.QUERY,List.of("text")));
                assertTrue(started.await(5,TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class,()->adapter.embed(Purpose.QUERY,List.of("text")));
                release.countDown();
                assertInstanceOf(IllegalStateException.class,assertThrows(ExecutionException.class,
                    ()->first.get(5,TimeUnit.SECONDS)).getCause());
                assertEquals(768,adapter.embed(Purpose.QUERY,List.of("text")).getFirst().length);
            }finally{release.countDown();}
        }
    }
    @Test void localOnlyUrlAndDigestGuardRejectBeforeNetwork(){
        assertThrows(IllegalArgumentException.class,()->new LocalOllamaEmbedding(
            URI.create("https://example.com:11434"),"a".repeat(64)));
        assertThrows(IllegalArgumentException.class,()->new LocalOllamaEmbedding(
            URI.create("http://127.0.0.1:11434/api"),"a".repeat(64)));
        assertThrows(IllegalArgumentException.class,()->new LocalOllamaEmbedding(
            URI.create("http://127.0.0.1:11434"),"unpinned"));
    }
}
