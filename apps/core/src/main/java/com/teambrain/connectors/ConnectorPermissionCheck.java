package com.teambrain.connectors;

import com.teambrain.documents.SourcePermissionCheck;
import java.util.UUID;
import org.springframework.stereotype.Component;

// lets the documents module ask a source about one document without depending on connectors
@Component
class ConnectorPermissionCheck implements SourcePermissionCheck {

    private final ConnectorService connectors;

    ConnectorPermissionCheck(ConnectorService connectors) {
        this.connectors = connectors;
    }

    @Override
    public Result check(UUID tenantId, UUID connectorId, String externalId) {
        return connectors.checkPermissions(tenantId, connectorId, externalId);
    }
}
