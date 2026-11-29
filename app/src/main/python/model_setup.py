"""First-run configuration and model checks for the Android shell."""

import asyncio
import json
import os
from copy import deepcopy
from pathlib import Path
from urllib.parse import urlsplit

from nanobot.config.loader import _migrate_config
from nanobot.config.schema import Config, ProvidersConfig
from nanobot.providers.registry import find_by_name
from nanobot.utils.file_io import write_text_atomic


class SetupError(ValueError):
    pass


def read_asset_text(name):
    from com.chaquo.python import Python

    stream = Python.getPlatform().getApplication().getAssets().open(name)
    try:
        buffer = bytearray(8192)
        data = bytearray()
        while (length := stream.read(buffer)) > 0:
            data.extend(buffer[:length])
        return data.decode("utf-8")
    finally:
        stream.close()


def _config_path(data_dir):
    return Path(data_dir) / "nanobot" / "config.json"


def _base_config():
    config = json.loads(read_asset_text("config_template.json"))
    config["providers"] = {}
    return config


def _write_config(path, config):
    path.parent.mkdir(parents=True, exist_ok=True)
    write_text_atomic(path, json.dumps(config, ensure_ascii=False, indent=2) + "\n")


def configure_android_tls(data_dir):
    bundle = Path(data_dir) / "chaquopy" / "cacert.pem"
    if bundle.is_file():
        os.environ["SSL_CERT_FILE"] = str(bundle)
        os.environ["REQUESTS_CA_BUNDLE"] = str(bundle)


def seed_configs(data_dir):
    path = _config_path(data_dir)
    if not path.exists():
        _write_config(path, _base_config())
    services = path.with_name("alamp_config.json")
    if not services.exists():
        _write_config(services, json.loads(read_asset_text("alamp_config_template.json")))


def provider_options(template):
    options = []
    aliases = {field.alias or name: name for name, field in ProvidersConfig.model_fields.items()}
    for name in json.loads(template)["providers"]:
        spec = find_by_name(aliases.get(name, name))
        if (spec is None or spec.is_oauth or spec.is_transcription_only
                or spec.backend == "bedrock" or spec.settings_alias_for):
            continue
        base = spec.default_api_base or {
            "openai": "https://api.openai.com/v1",
            "anthropic": "https://api.anthropic.com",
        }.get(spec.name, "")
        options.append({"id": spec.name, "label": spec.label, "base": base})
    preferred = {"openrouter": 0, "openai": 1, "custom": 2}
    options.sort(key=lambda item: (preferred.get(item["id"], 3), item["label"].casefold()))
    return json.dumps(options)


def _candidate(raw, provider, base, key, model):
    from nanobot.webui.settings_models import provider_requires_api_key

    spec = find_by_name(provider)
    if spec is None:
        raise SetupError("provider")
    endpoint = urlsplit(base)
    if (endpoint.scheme not in ("http", "https") or not endpoint.hostname
            or endpoint.username or endpoint.password or endpoint.query or endpoint.fragment):
        raise SetupError("address")
    # Clients append the request route themselves. Accept copied request URLs too.
    suffixes = ("/chat/completions", "/responses", "/models")
    if spec.backend == "anthropic":
        suffixes += ("/messages",)
    for suffix in suffixes:
        if endpoint.path.endswith(suffix):
            base = base.removesuffix(suffix)
            break
    if not key and (provider_requires_api_key(spec) or provider == "azure_openai"):
        raise SetupError("key")

    # Keep provider-specific options already present in the user's config.
    providers = raw.setdefault("providers", {})
    alias = ProvidersConfig.model_fields[provider].alias or provider
    entry = providers.get(alias, providers.get(provider, {}))
    providers.pop(provider, None)
    providers[alias] = entry
    for field in ("api_base", "api_key"):
        entry.pop(field, None)
    entry.update(apiBase=base, apiKey=key)

    if model:
        defaults = raw.setdefault("agents", {}).setdefault("defaults", {})
        defaults.pop("model_preset", None)
        defaults.update(model=model, provider=provider, modelPreset=None)
    return raw


def _validate(raw):
    return Config.model_validate(_migrate_config(deepcopy(raw)))


async def _check(config):
    from nanobot.providers.factory import make_provider

    preset = config.resolve_preset()
    provider = make_provider(config, preset=preset)
    try:
        response = await asyncio.wait_for(
            provider.chat_stream_with_retry(
                messages=[{"role": "user", "content": "Reply with OK."}],
                model=preset.model,
                retry_mode=config.agents.defaults.provider_retry_mode,
            ),
            timeout=45,
        )
    finally:
        await provider.aclose()
    if response.finish_reason in ("error", "cancelled") or not response.content:
        kind = {
            "authentication": "key",
            "connection": "connection",
            "timeout": "timeout",
        }.get(response.error_kind, "request")
        if response.finish_reason == "length" and not response.content:
            kind = "empty_reply"
        return {"error": kind, "http": response.error_status_code or 0}
    return None


def run_setup(data_dir, template, operation, provider, base, key, model):
    """Return status codes without including credentials or upstream response bodies."""
    import httpx
    from nanobot.webui.settings_models import provider_models_payload

    path = _config_path(data_dir)
    try:
        original = path.read_bytes() if path.exists() else None
        raw = json.loads(original) if original is not None else json.loads(template)
        if original is None:
            raw["providers"] = {}
        candidate = _candidate(raw, provider, base.rstrip("/"), key, model)
        if operation == "catalog":
            configure_android_tls(data_dir)
            result = provider_models_payload(
                _validate(candidate), {"provider": [provider]}, http_get=httpx.get,
            )
            models = [
                {"id": row["id"], "label": row.get("label") or row["id"]}
                for row in result["models"]
                if provider != "openrouter" or not (
                    row["id"].casefold().endswith(":batch")
                    or (row.get("label") or "").casefold().endswith(" (batch)")
                )
            ]
            if models:
                return json.dumps({"models": models})
            status = "catalog_key" if result["status"] == "not_configured" else "catalog"
            return json.dumps({"error": status})

        if not model:
            raise SetupError("model")
        # Verify the requested model even when the active config has fallbacks.
        probe = deepcopy(candidate)
        defaults = probe["agents"]["defaults"]
        defaults.pop("fallback_models", None)
        defaults["fallbackModels"] = []
        _validate(candidate)
        if operation != "save_unverified":
            configure_android_tls(data_dir)
            failure = asyncio.run(_check(_validate(probe)))
            if failure is not None:
                return json.dumps({**failure, "canSave": True})

        if (path.read_bytes() if path.exists() else None) != original:
            raise SetupError("changed")
        _write_config(path, candidate)
        return "{}"
    except SetupError as error:
        return json.dumps({"error": str(error)})
    except (TimeoutError, httpx.TimeoutException):
        return json.dumps({"error": "timeout", "canSave": operation == "save"})
    except httpx.RequestError:
        return json.dumps({"error": "connection", "canSave": operation == "save"})
    except Exception as error:
        status = getattr(error, "status_code", None)
        if isinstance(status, int):
            return json.dumps({"error": "request", "http": status, "canSave": operation == "save"})
        return '{"error":"request"}'
