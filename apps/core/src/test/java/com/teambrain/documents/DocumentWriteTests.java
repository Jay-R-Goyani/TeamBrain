package com.teambrain.documents;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.permissions.Acl;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DocumentWriteTests {

    @Test
    void incompletePermissionsAlwaysMeanNobody() {
        var write = new DocumentWrite(UUID.randomUUID(), "kayzen", null, "s", "x", 1, "t", null, null, null, null,
                Acl.tenantWide("kayzen"), "c".getBytes(StandardCharsets.UTF_8), null, false, "403", null);
        assertThat(write.acl().isEmpty()).isTrue();
        assertThat(write.permissionState()).isEqualTo("incomplete");
    }
}
