-- V5 referenced connector(id) only, so a document could point at another tenant's connector.
-- Make it a composite (connector_id, tenant_id) reference like every other tenant-owned link.
-- SET NULL (connector_id) clears just that column when a connector is deleted (PG15+).
ALTER TABLE document DROP CONSTRAINT document_connector_id_fkey;
ALTER TABLE document ADD CONSTRAINT document_connector_fk FOREIGN KEY (connector_id, tenant_id)
    REFERENCES connector (id, tenant_id) ON DELETE SET NULL (connector_id);
