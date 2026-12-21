package com.codeforgelabs.docgrid.worker;
import com.codeforgelabs.docgrid.document.application.*;
import com.codeforgelabs.docgrid.job.application.*;
import com.codeforgelabs.docgrid.job.infrastructure.HttpJobCoordinationClient;
import com.codeforgelabs.docgrid.processing.*;
import com.codeforgelabs.docgrid.storage.*;
import com.codeforgelabs.docgrid.storage.s3.*;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import tools.jackson.databind.json.JsonMapper;

public final class WorkerMain {
    public static void main(String[] args) throws Exception {
        int slots = Integer.parseInt(System.getenv().getOrDefault("DOCGRID_WORKER_SLOTS", "2"));
        if (slots < 1 || slots > 8) throw new IllegalArgumentException("Worker slots must be 1..8");
        String ocrSetting = System.getenv("DOCGRID_OCR_TESSERACT");
        final Path ocrExecutable;
        if (ocrSetting == null || ocrSetting.isBlank()) {
            ocrExecutable = null;
        } else {
            ocrExecutable = Path.of(ocrSetting).toAbsolutePath().normalize();
            if (!java.nio.file.Files.isRegularFile(ocrExecutable)
                    || !java.nio.file.Files.isRegularFile(ocrExecutable.getParent().resolve("tessdata/eng.traineddata"))) {
                throw new IllegalArgumentException("OCR executable or English language data unavailable");
            }
        }
        String user = required("DOCGRID_WORKER_USER");
        var json = JsonMapper.builder().findAndAddModules().build();
        var properties = new S3StorageProperties(URI.create("http://127.0.0.1:8333"), "us-east-1", Path.of(required("DOCGRID_WORKER_S3_FILE")));
        try (var s3 = S3ClientFactory.create(properties, "worker");
             var http = new HttpJobCoordinationClient(URI.create(required("DOCGRID_WORKER_API")), user, required("DOCGRID_WORKER_PASSWORD"), json);
             var heartbeat = new JobLeaseHeartbeat(http, slots, Duration.ofSeconds(10))) {
            var reader = new S3OriginalDocumentReader(s3);
            var storage = new S3JobResultStorage(s3, json);
            var capacity = new ExtractionCapacity(slots);
            var extraction = new OriginalExtraction(new PdfTextProcessor(), new DocumentProcessor.Limits(100, 1048576, Duration.ofSeconds(30)));
            // Fixed polling lanes: each lane owns at most one durable claim.
            var pool = Executors.newFixedThreadPool(slots);
            var stopping = new java.util.concurrent.atomic.AtomicBoolean();
            Thread hook = new Thread(() -> {
                stopping.set(true); pool.shutdown();
                try { pool.awaitTermination(90, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }, "worker-shutdown");
            Runtime.getRuntime().addShutdownHook(hook);
            System.out.println("WORKER_READY pid=" + ProcessHandle.current().pid());
            for (int i = 0; i < slots; i++) {
                final boolean ocrLane = ocrExecutable != null && i == 0;
                pool.submit(() -> {
                while (!stopping.get() && !Thread.currentThread().isInterrupted()) {
                    try (var reservation = capacity.tryReserve().orElseThrow()) {
                        var remote = ocrLane
                                ? http.claimRemoteWithCapabilities(Set.of(
                                        JobCoordinationPort.NATIVE_PROCESSOR, JobCoordinationPort.OCR_PROCESSOR))
                                : http.claimRemote();
                        if (remote.isPresent()) {
                            var r = remote.orElseThrow(); var c = r.claim();
                            try (var registration = heartbeat.register(c)) {
                                ReservedDocumentExtraction adapter = (d,v,w,o,permit) -> permit.execute(capacity, () -> {
                                    boolean nativeJob = "EXTRACT_TEXT".equals(c.type())
                                            && JobCoordinationPort.NATIVE_PROCESSOR.equals(c.processorVersion());
                                    boolean ocrJob = "OCR_TEXT".equals(c.type())
                                            && JobCoordinationPort.OCR_PROCESSOR.equals(c.processorVersion()) && ocrLane;
                                    if (!Objects.equals(d,c.documentId()) || !Objects.equals(v,c.versionId()) || !Objects.equals(w,c.workspaceId()) || !Objects.equals(o,c.ownerId()) || v == null || w == null || o == null || c.attemptNumber() < 1 || !(nativeJob || ocrJob))
                                        throw new ProcessingFailure(ProcessingFailure.Code.INTERNAL_ERROR,"Invalid execution descriptor");
                                    var selected = ocrJob ? new OriginalExtraction(
                                            new IsolatedOcrProcessor(ocrExecutable,
                                                    () -> stopping.get() || registration.leaseLost()),
                                            new DocumentProcessor.Limits(20, 1048576, Duration.ofSeconds(60)))
                                            : extraction;
                                    if (r.sizeBytes() > 50L*1024*1024) throw new ProcessingFailure(ProcessingFailure.Code.INPUT_LIMIT_EXCEEDED,"Input too large");
                                    try { return selected.extractOriginal(d, new OriginalExtraction.Original(reader.original(r.objectId(),r.storageKey(),r.sizeBytes()),r.sizeBytes(),r.sha256())); }
                                    catch (java.io.IOException e) { throw new ProcessingFailure(ProcessingFailure.Code.STORAGE_UNAVAILABLE,"Original unavailable",e); }
                                });
                                var outcome = new JobExecutionWorker(http, adapter, storage).execute(c,reservation);
                                System.out.println("JOB="+c.jobId()+" ATTEMPT="+c.attemptNumber()+" OUTCOME="+outcome);
                            }
                        }
                    } catch (RuntimeException e) { System.err.println("Worker cycle unconfirmed: "+e.getClass().getSimpleName()); }
                    try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
                });
            }
            while (!pool.awaitTermination(1, TimeUnit.SECONDS)) { }
        }
    }
    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }
}