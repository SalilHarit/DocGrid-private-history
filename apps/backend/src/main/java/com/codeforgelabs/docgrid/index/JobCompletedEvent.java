package com.codeforgelabs.docgrid.index;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public record JobCompletedEvent(UUID eventId,UUID jobId,UUID documentId,UUID versionId,
        UUID workspaceId,String processorVersion,String resultSha256,long resultSizeBytes,
        OffsetDateTime occurredAt) {
    private static final JsonMapper mapper=JsonMapper.builder().build();

    public static JobCompletedEvent parse(String key,String value) {
        if(value==null || value.getBytes(StandardCharsets.UTF_8).length>16384)
            throw new IllegalArgumentException("Invalid event size");
        try {
            JsonNode root=mapper.readTree(value);
            if(root==null || !root.isObject()
                || !"JobCompleted".equals(text(root,"type"))
                || !"docgrid-job".equals(text(root,"producer"))
                || number(root,"schemaVersion")!=1
                || number(root,"aggregateVersion")!=1) throw new IllegalArgumentException("Unsupported event");
            UUID id=uuid(root,"eventId"), aggregate=uuid(root,"aggregateId");
            if(!aggregate.toString().equals(key) || !aggregate.equals(uuid(root,"correlationId")))
                throw new IllegalArgumentException("Invalid aggregate key");
            JsonNode p=root.get("payload");
            if(p==null || !p.isObject() || !aggregate.equals(uuid(p,"jobId")))
                throw new IllegalArgumentException("Invalid job payload");
            String processor=text(p,"processorVersion"),sha=text(p,"resultSha256");
            long size=number(p,"resultSizeBytes");
            if(processor.isBlank() || processor.length()>128 || !sha.matches("[0-9a-f]{64}")
                    || size<1 || size>8388608) throw new IllegalArgumentException("Invalid result descriptor");
            return new JobCompletedEvent(id,aggregate,uuid(p,"documentId"),uuid(p,"versionId"),
                uuid(p,"workspaceId"),processor,sha,size,
                OffsetDateTime.ofInstant(Instant.parse(text(root,"occurredAt")),ZoneOffset.UTC));
        } catch(Exception invalid) {
            // Do not expose payload or credentials in exception messages.
            throw new IllegalArgumentException("Invalid or unsupported JobCompleted event");
        }
    }
    private static String text(JsonNode n,String field){
        JsonNode v=n.get(field);if(v==null||!v.isTextual())throw new IllegalArgumentException("Invalid field");
        return v.asText();
    }
    private static long number(JsonNode n,String field){
        JsonNode v=n.get(field);if(v==null||!v.isIntegralNumber()||!v.canConvertToLong())throw new IllegalArgumentException("Invalid field");
        return v.longValue();
    }
    private static UUID uuid(JsonNode n,String field){
        String raw=text(n,field);UUID id=UUID.fromString(raw);
        if(!id.toString().equals(raw))throw new IllegalArgumentException("Invalid UUID");
        return id;
    }
}
