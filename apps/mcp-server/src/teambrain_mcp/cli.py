"""`teambrain-mcp`: serve (stdio, the default), login, logout, status.

While serving, stdout carries the MCP protocol: nothing else may be printed there. Logs go to
stderr and never include tokens."""

from __future__ import annotations

import argparse
import asyncio
import logging
import sys
import webbrowser
from collections.abc import Callable

import httpx

from teambrain_mcp import __version__
from teambrain_mcp.auth import (
    AuthError,
    CredentialStore,
    OAuthClient,
    StaticToken,
    StoredLogin,
    token_provider,
)
from teambrain_mcp.config import ConfigError, Settings
from teambrain_mcp.core import CoreClient, Forbidden, TeamBrainError
from teambrain_mcp.server import build_server

USER_AGENT = f"teambrain-mcp/{__version__}"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="teambrain-mcp", description="TeamBrain MCP server: company knowledge as the signed-in user."
    )
    parser.add_argument("--version", action="version", version=__version__)
    commands = parser.add_subparsers(dest="command")
    commands.add_parser("serve", help="run the MCP server on stdio (the default)")
    login = commands.add_parser("login", help="sign in with your TeamBrain account (device code)")
    login.add_argument("--open", action="store_true", help="also open the sign-in page in a browser")
    commands.add_parser("logout", help="end the session and delete the saved sign-in")
    commands.add_parser("status", help="show who is signed in")
    args = parser.parse_args(argv)

    try:
        settings = Settings.from_env()
    except ConfigError as e:
        print(f"teambrain-mcp: {e}", file=sys.stderr)
        return 2
    if args.command in (None, "serve"):
        logging.basicConfig(level=logging.WARNING, stream=sys.stderr)
        try:
            asyncio.run(serve(settings))
        except KeyboardInterrupt:
            pass
        return 0
    actions = {
        "login": lambda: login_command(settings, open_browser=args.open),
        "logout": lambda: logout(settings),
        "status": lambda: status(settings),
    }
    try:
        return asyncio.run(actions[args.command]())
    except (AuthError, TeamBrainError) as e:
        print(f"teambrain-mcp: {e}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130


def _http(timeout: float) -> httpx.AsyncClient:
    # separate clients for core and the identity provider, so a header set for one never reaches the other
    return httpx.AsyncClient(timeout=timeout, follow_redirects=False, headers={"User-Agent": USER_AGENT})


async def serve(settings: Settings) -> None:
    async with _http(settings.timeout) as core_http, _http(settings.timeout) as auth_http:
        core = CoreClient(settings.api_url, token_provider(settings, auth_http), core_http)
        await build_server(core, settings.answer_timeout).run_stdio_async()


async def login_command(
    settings: Settings,
    open_browser: bool = False,
    out: Callable[[str], None] = print,
    oauth: OAuthClient | None = None,
    core_http: httpx.AsyncClient | None = None,
) -> int:
    async with _http(settings.timeout) as auth_http, _http(settings.timeout) as default_core_http:
        oauth = oauth or OAuthClient(settings, auth_http)
        device = await oauth.start_device_flow()
        url = device.verification_uri_complete or device.verification_uri
        out(f"To sign in to TeamBrain, open {device.verification_uri}")
        out(f"and enter the code {device.user_code}")
        if device.verification_uri_complete:
            out(f"(or open {device.verification_uri_complete} directly)")
        out(f"Waiting for approval (the code expires in {device.expires_in // 60} min)...")
        if open_browser:
            webbrowser.open(url)
        tokens = await oauth.poll_device_flow(device)
        if not tokens.refresh_token:
            raise AuthError("The identity provider didn't issue a refresh token; can't keep you signed in.")
        store = CredentialStore(settings.credentials_file)
        store.save(StoredLogin(settings.issuer, settings.client_id, tokens.refresh_token, tokens.refresh_expires_at))
        out(f"Saved the sign-in to {store.path} (readable only by you).")
        core = CoreClient(settings.api_url, StaticToken(tokens.access_token), core_http or default_core_http)
        try:
            me = await core.get("/api/v1/me")
        except Forbidden:
            out(
                "Signed in, but TeamBrain doesn't accept this sign-in: your account isn't an active TeamBrain user, "
                "or the server doesn't list teambrain-mcp in TEAMBRAIN_USER_CLIENTS."
            )
            return 1
        out(f"Signed in to TeamBrain as {me.get('displayName')} <{me.get('email')}> ({me.get('workspaceName')}).")
        if settings.static_token:
            out("Note: TEAMBRAIN_TOKEN is set in this environment and takes precedence while serving.")
        return 0


async def logout(settings: Settings, out: Callable[[str], None] = print, oauth: OAuthClient | None = None) -> int:
    store = CredentialStore(settings.credentials_file)
    try:
        login = store.load()
    except AuthError:
        login = None  # unreadable or too open: delete it all the same
    if login is None and not store.path.exists():
        out("Not signed in.")
        return 0
    revoked = False
    if login is not None:
        async with _http(settings.timeout) as auth_http:
            try:
                revoked = await (oauth or OAuthClient(settings, auth_http)).revoke(login.refresh_token)
            except AuthError:
                revoked = False
    store.delete()
    out(f"Deleted {store.path}.")
    if not revoked:
        out("Couldn't end the session at the sign-in server; it expires on its own (or sign out in Keycloak).")
        return 1
    out("Signed out of TeamBrain.")
    return 0


async def status(settings: Settings, out: Callable[[str], None] = print) -> int:
    source = "TEAMBRAIN_TOKEN" if settings.static_token else str(settings.credentials_file)
    out(f"TeamBrain API: {settings.api_url}")
    out(f"Sign-in: {settings.issuer} (client {settings.client_id}), from {source}")
    async with _http(settings.timeout) as core_http, _http(settings.timeout) as auth_http:
        core = CoreClient(settings.api_url, token_provider(settings, auth_http), core_http)
        me = await core.get("/api/v1/me")
    out(f"Signed in as {me.get('displayName')} <{me.get('email')}> ({me.get('workspaceName')}).")
    return 0
