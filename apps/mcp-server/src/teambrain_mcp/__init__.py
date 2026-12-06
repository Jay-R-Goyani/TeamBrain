"""TeamBrain MCP server: a thin, stateless adapter from MCP tools to core's employee API, called as
the signed-in user with that user's own token. It never decides access; core does, per token."""

__version__ = "0.7.0"
