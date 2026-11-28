# infra

Infrastructure definitions. **Not implemented yet.**

| Path                 | Purpose                                                       | Status          |
|----------------------|---------------------------------------------------------------|-----------------|
| `docker-compose.yml` | Local PostgreSQL (pgvector), Redis, Kafka, Keycloak, SeaweedFS, Ollama | Planned (M1-B) |
| `terraform/`         | AWS resources for demos only                                  | Planned         |

Local container data (if bind-mounted) belongs in `infra/.data/`, which is
git-ignored. Secrets are supplied through environment variables, never committed.
