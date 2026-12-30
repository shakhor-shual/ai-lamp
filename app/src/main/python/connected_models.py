"""Read and select AI-Lamp chat presets and embedding services."""

import hashlib
import json
from time import monotonic
from uuid import uuid4
from pathlib import Path
from urllib.parse import parse_qsl, urlencode, urlsplit, urlunsplit

from alamp_memory.embed import EMBED_MODEL, embedding_endpoint
from model_setup import _config_path, _set_active, _validate, _write_config


def _load(path, fallback):
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else fallback


def _embedding_id(index, service):
    identity = (index, embedding_endpoint(service["url"]), service.get("model", EMBED_MODEL))
    return hashlib.sha256(json.dumps(identity).encode()).hexdigest()


def list_models(data_dir, config_path=None):
    path = Path(config_path) if config_path is not None else _config_path(data_dir)
    config = _validate(_load(path, {"agents": {"defaults": {"model": ""}}}))
    active = config.agents.defaults.model_preset or "default"
    presets = list(config.model_presets.items())
    original = config.resolve_default_preset()
    if original.model.strip():
        presets.insert(0, ("default", original))
    chat = [
        {"id": name, "model": preset.model, "provider": preset.provider, "active": name == active}
        for name, preset in presets
    ]
    embeddings = [
        {
            "id": _embedding_id(index, service),
            "model": service.get("model", EMBED_MODEL),
            "provider": urlsplit(service["url"]).hostname or "",
            "active": index == 0,
        }
        for index, service in enumerate(_load(path.with_name("alamp_config.json"), {}).get("embedding_services", []))
    ]
    return json.dumps({"chat": chat, "embedding": embeddings}, ensure_ascii=False)


def _set_gateway_chat_preset(identifier):
    # The same mutation used by NanoBot WebUI saves the selection and publishes
    # the runtime model change to the open chat. No gateway restart is needed.
    import httpx
    from websockets.sync.client import connect

    from start_gateway import webui_port

    host = f"localhost:{webui_port()}"
    with httpx.Client(trust_env=False, timeout=5) as client:
        response = client.get(f"http://{host}/webui/bootstrap")
        response.raise_for_status()
        bootstrap = response.json()

    path = urlsplit(bootstrap["ws_path"])
    if path.scheme or path.netloc or not path.path.startswith("/"):
        raise ValueError("Invalid local gateway WebSocket path")
    query = urlencode([*parse_qsl(path.query), ("token", bootstrap["token"])])
    endpoint = urlunsplit(("ws", host, path.path, query, ""))
    request_id = str(uuid4())
    request = {
        "type": "webui_request",
        "request_id": request_id,
        "action": "settings.agent.update",
        "payload": {"model_preset": identifier},
    }
    with connect(endpoint, proxy=None, open_timeout=5, close_timeout=1) as socket:
        socket.send(json.dumps(request))
        deadline = monotonic() + 12
        while (remaining := deadline - monotonic()) > 0:
            message = json.loads(socket.recv(timeout=remaining))
            if message.get("event") != "webui_response" or message.get("request_id") != request_id:
                continue
            if not message.get("ok"):
                raise RuntimeError("NanoBot rejected the chat preset")
            return
        raise TimeoutError("NanoBot did not confirm the chat preset")


def set_primary(data_dir, kind, identifier, config_path=None):
    path = Path(config_path) if config_path is not None else _config_path(data_dir)
    if kind == "chat":
        config = _load(path, {})
        parsed = _validate(config)
        if identifier == "default":
            if not parsed.resolve_default_preset().model.strip():
                raise ValueError("Legacy model is unavailable")
        elif identifier not in parsed.model_presets:
            raise ValueError("Chat preset is unavailable")
        if config_path is None:
            _set_gateway_chat_preset(identifier)
            return
        defaults = config.setdefault("agents", {}).setdefault("defaults", {})
        defaults.pop("model_preset", None)
        defaults["modelPreset"] = identifier
        _validate(config)
    elif kind == "embedding":
        path = path.with_name("alamp_config.json")
        config = _load(path, {})
        services = config.get("embedding_services", [])
        index = next((i for i, service in enumerate(services) if _embedding_id(i, service) == identifier), None)
        if index is None:
            raise ValueError("Embedding service is unavailable")
        services.insert(0, services.pop(index))
    else:
        raise ValueError("Unknown model category")
    _write_config(path, config)


def remove_model(data_dir, kind, identifier, config_path=None):
    path = Path(config_path) if config_path is not None else _config_path(data_dir)
    if kind == "embedding":
        path = path.with_name("alamp_config.json")
        config = _load(path, {})
        services = config.get("embedding_services", [])
        index = next((i for i, service in enumerate(services) if _embedding_id(i, service) == identifier), None)
        if index is None:
            raise ValueError("Embedding service is unavailable")
        services.pop(index)
    elif kind == "chat":
        config = _load(path, {})
        parsed = _validate(config)
        defaults = config.setdefault("agents", {}).setdefault("defaults", {})
        presets = config.get("modelPresets", config.get("model_presets", {}))
        active = parsed.agents.defaults.model_preset or "default"
        if identifier == "default":
            if not parsed.resolve_default_preset().model.strip():
                raise ValueError("Legacy model is unavailable")
            defaults.update(model="", provider="auto")
        elif identifier in parsed.model_presets:
            del presets[identifier]
        else:
            raise ValueError("Chat preset is unavailable")

        fallbacks = defaults.get("fallbackModels", defaults.get("fallback_models", []))
        if identifier in fallbacks:
            defaults.pop("fallback_models", None)
            defaults["fallbackModels"] = [item for item in fallbacks if item != identifier]
        if parsed.agents.defaults.dream.model_override == identifier:
            dream = defaults.get("dream", {})
            for key in ("model", "modelOverride", "model_override"):
                dream.pop(key, None)
        if identifier == active:
            next_model = next(iter(presets), "default")
            _set_active(config, next_model)
            if next_model == "default" and not _validate(config).resolve_default_preset().model.strip():
                defaults.pop("fallback_models", None)
                defaults["fallbackModels"] = []
        _validate(config)
    else:
        raise ValueError("Unknown model category")
    _write_config(path, config)
