package com.codeforgelabs.docgrid.identity;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

public record LocalDocumentOwner(UUID workspaceId, UUID ownerId) {
    private static final UUID LOCAL_WORKSPACE = id("workspace:local");

    public static LocalDocumentOwner fromUsername(String username) {
        return new LocalDocumentOwner(LOCAL_WORKSPACE, id("owner:" + username));
    }

    private static UUID id(String value) {
        return UUID.nameUUIDFromBytes(("docgrid:dev:" + value).getBytes(StandardCharsets.UTF_8));
    }
}
