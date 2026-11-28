package com.teambrain.identity;

import java.util.UUID;

public record Tenant(UUID id, String slug, String name) {
}
