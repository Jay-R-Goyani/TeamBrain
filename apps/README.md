# apps

Deployable applications. Only `core/` exists so far, as a foundation skeleton
(M1-C). Each other app gets its own directory when its milestone starts.

| Directory     | Purpose                                                         | Status  |
|---------------|-----------------------------------------------------------------|---------|
| `core/`       | Spring Boot 4 + Spring Modulith modular monolith (Java 25). See [core/README.md](core/README.md) | Foundation (M1-C) |
| `web/`        | End-user web app (React + TypeScript)                           | Planned |
| `admin/`      | Admin console (React + TypeScript)                              | Planned |
| `slack-bot/`  | Slack front end; calls core as the requesting user              | Planned |
| `mcp-server/` | MCP front end; calls core as the requesting user                | Planned |

See [docs/architecture/overview.md](../docs/architecture/overview.md) and
[docs/architecture/modules.md](../docs/architecture/modules.md).
