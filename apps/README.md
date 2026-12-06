# apps

Deployable applications: the core API and the employee web app. Each other app gets its own directory when its milestone starts.

| Directory     | Purpose                                                         | Status  |
|---------------|-----------------------------------------------------------------|---------|
| `core/`       | Spring Boot 4 + Spring Modulith modular monolith (Java 25). See [core/README.md](core/README.md) | M1–M4 |
| `web/`        | End-user web app (React 19 + TypeScript + Vite). See [docs/architecture/frontend.md](../docs/architecture/frontend.md) | M4 |
| `admin/`      | Admin console (React + TypeScript)                              | Planned |
| `slack-bot/`  | Slack front end; calls core as the requesting user              | Planned |
| `mcp-server/` | MCP server (Python, stdio); calls core as the signed-in user. See [mcp-server/README.md](mcp-server/README.md) | M7 |

See [docs/architecture/overview.md](../docs/architecture/overview.md) and
[docs/architecture/modules.md](../docs/architecture/modules.md).
