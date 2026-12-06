# TeamBrain MCP server

Use TeamBrain from any MCP client (Claude Desktop, Claude Code, Cursor, ...): search company
knowledge, ask questions answered with numbered citations, open a document, find experts and
explore the knowledge graph, **as yourself, with exactly your own permissions**.

Python 3.11+, the official [`mcp` SDK](https://github.com/modelcontextprotocol/python-sdk) (v2,
`MCPServer`, the former FastMCP), `httpx`. Transport: stdio. Design notes:
[docs/architecture/mcp-server.md](../../docs/architecture/mcp-server.md).

## Security model

The server is a thin, stateless adapter over core's employee REST API (`/api/v1/search`,
`/answers`, `/documents/{id}`, `/experts`, `/graph/entities/...`). Every request carries **your**
Keycloak access token, obtained by signing in with the public `teambrain-mcp` client; there is no
client secret, no service account and no privileged token anywhere in this process. Core already
decides everything per token (tenant and user from the token, permission filters inside the
retrieval query, a late check before content is used, the same rate limits), and it accepts
`teambrain-mcp` tokens exactly like the web app's (`teambrain.auth.user-clients`). So the server
makes **no access decisions** and can't widen access even if it had a bug: the worst it could do
is show you something you could already open in the web app. Keeping it thin is the security
argument; anything clever here (caching, filtering, a shared token) would become a second
permission system to get right.

Also by design:

- **Read-only.** Approving an agent's proposed action isn't exposed. It stays a human step in the
  web app, bound to the hash of the exact payload the person saw
  ([agents](../../docs/architecture/agents.md#approval-rules)): a model driving MCP tools can't
  approve anything, even when a document tells it to.
- **Content is untrusted.** Everything quoted from company sources (titles, snippets, passages,
  answer text) comes back inside one block per result, marked with a random nonce, and the tool
  descriptions tell the model to treat it as data. A document can contain a prompt injection;
  core scrubs answers, and the markers make the boundary visible, but neither guarantees a
  client's model won't be influenced. Keep the client's own confirmations for actions it takes.
- **Unreadable looks like missing.** A document or entity you can't see is reported as "not
  found or no access", the same for both.

## Install

Needs [uv](https://docs.astral.sh/uv/).

```sh
cd apps/mcp-server
uv sync                 # creates .venv with the server and its dev tools
uv run teambrain-mcp --help
```

Or install the command globally: `uv tool install ./apps/mcp-server`.

## Configure

All settings are environment variables; the defaults fit the local stack (`make up`, `make app-run`).

| Variable | Default | |
|----------|---------|-|
| `TEAMBRAIN_API_URL` | `http://localhost:8080` | core's API |
| `TEAMBRAIN_ISSUER` | `http://localhost:18080/realms/teambrain` | Keycloak realm (same as core's `KEYCLOAK_ISSUER`) |
| `TEAMBRAIN_MCP_CLIENT_ID` | `teambrain-mcp` | Keycloak client |
| `TEAMBRAIN_MCP_SCOPE` | `openid` | `openid offline_access` for an offline token, where the realm allows it |
| `TEAMBRAIN_MCP_CREDENTIALS` | per-user config dir, see below | where `login` saves the sign-in |
| `TEAMBRAIN_TOKEN` | – | a ready access token (scripts, development); takes precedence and is never refreshed |
| `TEAMBRAIN_MCP_TIMEOUT` / `TEAMBRAIN_MCP_ANSWER_TIMEOUT` | 30 / 120 s | request timeouts |

Tokens only travel over HTTPS; plain `http://` is accepted for `localhost` only.

## Sign in

```sh
uv run teambrain-mcp login      # or: make mcp-login
```

This runs the OAuth 2.0 device authorization grant: it prints a URL and a code, you open the URL
in any browser, sign in to TeamBrain as usual and approve; the command then saves the refresh
token and confirms with core who you are. The server renews access tokens (5 minutes) by itself.

- Saved to `~/Library/Application Support/teambrain-mcp/credentials.json` (macOS),
  `$XDG_CONFIG_HOME/teambrain-mcp/` or `~/.config/teambrain-mcp/` (Linux), `%APPDATA%\teambrain-mcp\`
  (Windows): only the refresh token, file mode `0600` in a `0700` directory. The server refuses to
  use the file if other users can read it.
- A sign-in lasts as long as a Keycloak session (locally: 30 minutes idle, 10 hours at most), like
  the web app. With `TEAMBRAIN_MCP_SCOPE="openid offline_access"` it can last weeks, if the realm
  grants users the `offline_access` role (the Kayzen demo users don't have it).
- `teambrain-mcp status` shows who is signed in; `teambrain-mcp logout` revokes the session at
  Keycloak and deletes the file.

Locally, `make seed` creates the `teambrain-mcp` client in an existing Keycloak volume (a fresh one
imports it from the realm file). For development without a browser:
`TEAMBRAIN_TOKEN=$(USER_EMAIL=aadi.naik@kayzen.tech make -s user-token)`.

## Connect a client

Claude Code:

```sh
claude mcp add teambrain -- uv --directory /absolute/path/to/teambrain/apps/mcp-server run teambrain-mcp
```

Claude Desktop (`claude_desktop_config.json`; use the absolute path of `uv` if the app can't find it):

```json
{
  "mcpServers": {
    "teambrain": {
      "command": "uv",
      "args": ["--directory", "/absolute/path/to/teambrain/apps/mcp-server", "run", "teambrain-mcp"],
      "env": {
        "TEAMBRAIN_API_URL": "http://localhost:8080",
        "TEAMBRAIN_ISSUER": "http://localhost:18080/realms/teambrain"
      }
    }
  }
}
```

Cursor and other clients take the same command and arguments. Run `teambrain-mcp login` once
beforehand; until then every tool answers "Not signed in. Run `teambrain-mcp login`".

## Tools

All read-only, all as the signed-in user.

| Tool | Calls | Returns |
|------|-------|---------|
| `search(query, sources?, doc_types?, author?, updated_after?, updated_before?, limit=10, offset=0)` | `GET /api/v1/search` | titles, URLs, `document_id`s, source, type, date, a matching snippet; the next `offset` |
| `ask(question, conversation_id?)` | `POST /api/v1/answers` (non-streaming) | the answer with `[n]` markers and the numbered sources (title, URL, `document_id`, section, passage); a `conversation_id` for follow-ups; says so when nothing readable answers it |
| `get_document(document_id, start_passage=0, max_chars=12000)` | `GET /api/v1/documents/{id}` | metadata and passages, in parts for long documents |
| `find_experts(topic, limit=5)` | `GET /api/v1/experts` | people ranked by evidence, with reasons and the documents behind them |
| `explore_entity(query? \| entity_id?, entity_type?, limit=10)` | `GET /api/v1/graph/entities`, `/{id}`, `/{id}/related` | matching entities, or one entity's relationships with evidence and related projects/services |

Errors come back as tool errors the model can relay: not signed in (run `login`), not found or no
access, rate limited (wait a minute), TeamBrain unreachable or failing (with its error id).

## Limits

- stdio only; no remote (HTTP) transport, so each person runs their own server with their own sign-in.
- Answers wait for the whole answer (no streaming), up to `TEAMBRAIN_MCP_ANSWER_TIMEOUT`.
- Core's per-user rate limits apply as in the web app (e.g. 20 questions and 120 searches a minute by default).
- A document's text is what core's preview returns (up to 200 passages).
- No conversations list, feedback, agent runs or workspace administration.
- Several servers on one machine (e.g. Claude Desktop and Claude Code) share the credentials file;
  each refreshes on its own.

## Development

```sh
make mcp-test     # ruff check, ruff format --check, pytest (no network, no Docker)
make mcp-run      # the server on stdio, as a client starts it
```

Tests use respx to fake Keycloak and core: device-flow polling (`authorization_pending`,
`slow_down`, expiry, denial), refresh and rotation, the credentials file, error mapping, every
tool's request and output, prompt-injection markers, a check that core only ever receives the
user's access token, and the command over real stdio.
