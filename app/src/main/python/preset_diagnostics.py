"""Read-only checks of the configured chat models."""

import asyncio
import json
from pathlib import PurePosixPath

import httpx

from model_setup import _check, _validate, configure_android_tls, saved_chat_config
from nanobot.webui.settings_models import provider_models_payload, resolve_settings_provider


def list_presets(data_dir):
    config = _validate(saved_chat_config(data_dir))
    presets = {"default": config.resolve_default_preset(), **config.model_presets}
    return json.dumps([
        {"id": name, "model": preset.model, "provider": config.get_provider_name(preset.model, preset=preset) or ""}
        for name, preset in presets.items() if preset.model.strip()
    ])


def _positive_tokens(value):
    return value if type(value) is int and value > 0 else None


def _local_window(spec, connection, model):
    try:
        base = httpx.URL(connection.api_base or spec.default_api_base or "")
        if base.scheme not in ("http", "https") or not base.host:
            return None
        root = base.path.rstrip("/").removesuffix("/v1")
        with httpx.Client(timeout=3, follow_redirects=False, trust_env=False) as client:
            if spec.name in ("ollama", "custom") or base.port == 11434:
                try:
                    response = client.get(base.copy_with(path=root + "/api/ps"))
                    response.raise_for_status()
                    for row in response.json().get("models", []):
                        name = row.get("name") or row.get("model")
                        if isinstance(name, str) and name.removesuffix(":latest") == model.removesuffix(":latest"):
                            return _positive_tokens(row.get("context_length"))
                except (httpx.HTTPError, ValueError, AttributeError, TypeError):
                    pass
            if spec.name == "custom" or "llama" in spec.name:
                response = client.get(base.copy_with(path=root + "/props"), params={"model": model})
                response.raise_for_status()
                props = response.json()
                settings = props.get("default_generation_settings", {})
                path = props.get("model_path") or ""
                if model in (props.get("model_alias"), settings.get("model"), path, PurePosixPath(path).name):
                    return _positive_tokens(settings.get("n_ctx"))
    except (httpx.HTTPError, ValueError, AttributeError, TypeError):
        pass
    return None


def check_preset(data_dir, name):
    configure_android_tls(data_dir)
    config = _validate(saved_chat_config(data_dir))
    preset = config.resolve_preset(name)
    # A fallback answering would hide a failure of the model being diagnosed.
    config.agents.defaults.fallback_models = []
    try:
        failure = asyncio.run(_check(config, name, max_tokens=min(preset.max_tokens, 128)))
    except TimeoutError:
        failure = {"error": "timeout"}
    except Exception:
        failure = {"error": "request"}

    result = {**(failure or {}), "configured": preset.context_window_tokens}
    provider = config.get_provider_name(preset.model, preset=preset)
    resolved = resolve_settings_provider(config, provider) if provider else None
    if resolved is None:
        return json.dumps(result)
    spec, key, connection = resolved
    model = spec.request_model_name(preset.model)
    runtime = _local_window(spec, connection, model)
    if runtime is not None:
        result["runtime"] = runtime
    else:
        try:
            catalog = provider_models_payload(config, {"provider": [key]}, http_get=httpx.get)
            for row in catalog.get("models", []):
                if row["id"] in (preset.model, model):
                    result["catalog"] = _positive_tokens(row.get("context_window"))
                    break
        except (httpx.HTTPError, ValueError):
            pass
    return json.dumps(result)
