"""First-run configuration and model checks for the Android shell."""

import asyncio
import json
import os
import re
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
    from agent_profiles import active_config_dir

    return active_config_dir(data_dir) / "config.json"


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


def seed_configs(data_dir, *, config_dir=None):
    path = _config_path(data_dir) if config_dir is None else config_dir / "config.json"
    if not path.exists():
        _write_config(path, _base_config())
    services = path.with_name("alamp_config.json")
    if not services.exists():
        _write_config(services, json.loads(read_asset_text("alamp_config_template.json")))


def saved_chat_config(data_dir, config_path=None):
    path = Path(config_path) if config_path is not None else _config_path(data_dir)
    return json.loads(path.read_text(encoding="utf-8")) if (data_dir or config_path) and path.is_file() else {}


def context_window(data_dir):
    return _validate(saved_chat_config(data_dir)).resolve_preset().context_window_tokens


def save_context_window(data_dir, tokens, config_path=None):
    if not 64_000 <= tokens <= 512_000:
        raise ValueError("Context window is outside the slider range")
    path = Path(config_path) if config_path is not None else _config_path(data_dir)
    raw = json.loads(path.read_text(encoding="utf-8"))
    active = _validate(raw).agents.defaults.model_preset
    if active and active != "default":
        presets = raw.get("modelPresets", raw.get("model_presets", {}))
        target = presets[active]
    else:
        target = raw.setdefault("agents", {}).setdefault("defaults", {})
    target.pop("context_window_tokens", None)
    target["contextWindowTokens"] = tokens
    _validate(raw)
    _write_config(path, raw)


def provider_connection(config, spec):
    alias = ProvidersConfig.model_fields[spec.name].alias or spec.name
    providers = config.get("providers", {})
    entry = providers.get(alias, providers.get(spec.name, {}))
    default_base = spec.default_api_base or {
        "openai": "https://api.openai.com/v1",
        "anthropic": "https://api.anthropic.com",
    }.get(spec.name, "")
    base = (entry.get("apiBase") or entry.get("api_base") or default_base).rstrip("/")
    key = (entry.get("apiKey") or entry.get("api_key") or "").strip()
    return alias, entry, base, "" if key == "your-key" else key


def provider_options(template, data_dir="", config_path=None):
    return provider_options_for_config(template, saved_chat_config(data_dir, config_path))


def provider_options_for_config(template, config):
    options = []
    aliases = {field.alias or name: name for name, field in ProvidersConfig.model_fields.items()}
    for name in json.loads(template)["providers"]:
        spec = find_by_name(aliases.get(name, name))
        if (spec is None or spec.is_oauth or spec.is_transcription_only
                or spec.backend == "bedrock" or spec.settings_alias_for):
            continue
        _, _, base, key = provider_connection(config, spec)
        try:
            parsed = urlsplit(base)
            usable = (parsed.scheme in ("http", "https") and parsed.hostname
                      and not (parsed.username or parsed.password or parsed.query or parsed.fragment))
        except ValueError:
            usable = False
        options.append({"id": spec.name, "label": spec.label, "base": base if usable else "",
                        "savedKey": bool(key and usable)})
    preferred = {"openrouter": 0, "openai": 1, "custom": 2}
    options.sort(key=lambda item: (preferred.get(item["id"], 3), item["label"].casefold()))
    return json.dumps(options)


def _candidate(raw, provider, base, key):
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
    providers = raw.setdefault("providers", {})
    alias, entry, original_base, original_key = provider_connection(raw, spec)
    if not key and base == original_base:
        key = original_key
    if not key and (provider_requires_api_key(spec) or provider == "azure_openai"):
        raise SetupError("key")

    configured = original_key or (
        entry and original_base and (spec.is_local or spec.is_direct)
    )
    if configured and (base != original_base or key != original_key):
        if spec.backend != "openai_compat" or "chat_completions" not in spec.request_apis:
            raise SetupError("provider_conflict")
        # Provider credentials are shared across presets. Isolate a different
        # connection so adding a preset cannot change an existing one.
        for name, details in providers.items():
            if (name.startswith(f"ailamp_{provider}_") and details.get("apiBase") == base
                    and details.get("apiKey") == key):
                return name
        suffix = 1
        while f"ailamp_{provider}_{suffix}" in providers:
            suffix += 1
        name = f"ailamp_{provider}_{suffix}"
        providers[name] = {"apiBase": base, "apiKey": key, "displayName": f"{spec.label} ({suffix + 1})"}
        return name

    providers.pop(provider, None)
    providers[alias] = entry
    for field in ("api_base", "api_key"):
        entry.pop(field, None)
    entry.update(apiBase=base, apiKey=key)
    return provider


def _add_preset(raw, provider, model, *, activate):
    config = _validate(raw)
    presets = raw.get("modelPresets", raw.get("model_presets", {}))
    raw.pop("model_presets", None)
    raw["modelPresets"] = presets
    name = next((key for key, value in config.model_presets.items()
                 if value.model == model and value.provider == provider), None)
    if name is None:
        slug = re.sub(r"[^a-z0-9]+", "-", model.rsplit("/", 1)[-1].lower()).strip("-")[:55] or "model"
        name = slug
        suffix = 2
        while name in presets or name == "default":
            name = f"{slug}-{suffix}"
            suffix += 1
        defaults = config.resolve_default_preset()
        presets[name] = {
            "model": model, "provider": provider, "temperature": defaults.temperature,
            "maxTokens": defaults.max_tokens, "contextWindowTokens": defaults.context_window_tokens,
        }
    if activate or not config.resolve_preset().model.strip():
        _set_active(raw, name)
    return name


def _set_active(raw, name):
    defaults = raw.setdefault("agents", {}).setdefault("defaults", {})
    defaults.pop("model_preset", None)
    defaults["modelPreset"] = None if name == "default" else name


def _validate(raw):
    return Config.model_validate(_migrate_config(deepcopy(raw)))


async def _check(config, preset_name, **generation):
    from nanobot.providers.factory import make_provider

    preset = config.resolve_preset(preset_name)
    provider = make_provider(config, preset=preset)
    try:
        response = await asyncio.wait_for(
            provider.chat_stream_with_retry(
                messages=[{"role": "user", "content": "Reply with OK."}],
                model=preset.model,
                retry_mode=config.agents.defaults.provider_retry_mode,
                **generation,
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


def run_setup(data_dir, template, operation, provider, base, key, model, config_path=None):
    path = Path(config_path) if config_path is not None else _config_path(data_dir)
    return run_setup_for_path(
        path, template, operation, provider, base, key, model,
        prepare_tls=lambda: configure_android_tls(data_dir),
    )


def run_setup_for_path(path, template, operation, provider, base, key, model, *,
                       prepare_tls=lambda: None, activate=None):
    """Return status codes without including credentials or upstream response bodies."""
    import httpx
    from nanobot.webui.settings_models import provider_models_payload

    try:
        original = path.read_bytes() if path.exists() else None
        raw = json.loads(original) if original is not None else json.loads(template)
        if original is None:
            raw["providers"] = {}
        selected_provider = _candidate(raw, provider, base.rstrip("/"), key)
        if operation == "catalog":
            prepare_tls()
            result = provider_models_payload(
                _validate(raw), {"provider": [selected_provider]}, http_get=httpx.get,
            )
            models = [
                {
                    "id": row["id"],
                    "label": row.get("label") or row["id"],
                    "context_window": row.get("context_window"),
                }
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
        name = _add_preset(raw, selected_provider, model, activate=original is None if activate is None else activate)
        # Verify the requested model even when the active config has fallbacks.
        probe = deepcopy(raw)
        defaults = probe["agents"]["defaults"]
        defaults.pop("fallback_models", None)
        defaults["fallbackModels"] = []
        _validate(raw)
        if operation != "save_unverified":
            prepare_tls()
            failure = asyncio.run(_check(_validate(probe), name))
            if failure is not None:
                return json.dumps({**failure, "canSave": True})

        if (path.read_bytes() if path.exists() else None) != original:
            raise SetupError("changed")
        _write_config(path, raw)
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
