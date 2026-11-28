package com.teambrain.permissions;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.DocumentAccess;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.Users;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
@Import(ConnectorTestSupport.class)
abstract class PermissionTestSupport {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    IdentityImport identityImport;

    @Autowired
    SourceIdentities sourceIdentities;

    @Autowired
    Users users;

    @Autowired
    Documents documents;

    @Autowired
    AccessPrincipals principals;

    @Autowired
    DocumentAccess access;

    PermissionFixtures fixtures() {
        return new PermissionFixtures(jdbc, identityImport, sourceIdentities, users, documents);
    }

    List<UUID> visible(UserRef user) {
        return access.visibleDocuments(user, null, 200).stream().map(d -> d.id()).toList();
    }

    boolean canRead(UserRef user, UUID doc) {
        return access.canRead(user, doc).allowed();
    }
}
