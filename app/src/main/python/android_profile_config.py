"""Adapt portable profile settings to the Android gateway."""

from pathlib import PureWindowsPath


_WEBSOCKET_TLS_FIELDS = (
    "ssl_certfile", "sslCertfile", "sslCertFile",
    "ssl_keyfile", "sslKeyfile", "sslKeyFile",
)


def _desktop_path(value) -> bool:
    return isinstance(value, str) and (
        value.startswith(("/home/", "/Users/")) or bool(PureWindowsPath(value).drive)
    )


def normalize_android_profile(config: dict, *, local_copy: bool = False) -> None:
    """Keep the phone's WebView and voice service on its plain loopback socket."""
    channels = config.setdefault("channels", {})
    websocket = channels.setdefault("websocket", {})
    if not isinstance(websocket, dict):
        websocket = channels["websocket"] = {}
    workspace = config.get("agents", {}).get("defaults", {}).get("workspace")
    desktop_profile = local_copy or _desktop_path(workspace) or any(
        _desktop_path(websocket.get(key)) for key in _WEBSOCKET_TLS_FIELDS
    )
    for key in (*_WEBSOCKET_TLS_FIELDS, "token_issue_secret", "tokenIssueSecret", "websocketRequiresToken"):
        websocket.pop(key, None)
    websocket.update(enabled=True, host="127.0.0.1", websocket_requires_token=False)

    tools = config.get("tools", {})
    for key in ("mcpServers", "mcp_servers"):
        servers = tools.get(key)
        if not isinstance(servers, dict):
            continue
        memory = servers.get("my-memory")
        if isinstance(memory, dict) and _desktop_path(memory.get("command")):
            del servers["my-memory"]
            desktop_profile = True

    if desktop_profile:
        # A desktop profile may already be polling these services elsewhere.
        for name in ("telegram", "matrix", "email"):
            if isinstance(channels.get(name), dict):
                channels[name]["enabled"] = False
