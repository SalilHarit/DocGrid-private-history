package com.codeforgelabs.docgrid.job.application;
import java.util.UUID;
public record RemoteClaim(JobClaim claim, UUID objectId, String storageKey, long sizeBytes, String sha256) {}
