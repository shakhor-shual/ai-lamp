"""Discover and validate a service for AI-Lamp's 1024-dimensional vector store."""

import asyncio
import json
from pathlib import Path
from urllib.parse import urlsplit

import httpx

from alamp_memory.embed import EXPECTED_DIMS, EMBED_MODEL, EmbeddingDimensionError, embedding_endpoint, request_embedding
from model_setup import configure_android_tls, provider_connection, saved_chat_config
from nanobot.providers.registry import find_by_name
from nanobot.utils.file_io import write_text_atomic

_PROVIDERS = (
    {"id": "openrouter", "label": "OpenRouter", "base": "https://openrouter.ai/api/v1", "model": ""},
    {"id": "openai", "label": "OpenAI", "base": "https://api.openai.com/v1", "model": "text-embedding-3-small"},
    {"id": "custom", "label": "", "base": "", "model": EMBED_MODEL},
)


def _service_config_path(data_dir, chat_config_path):
    if chat_config_path is not None:
        return Path(chat_config_path).with_name("alamp_config.json")
    from agent_profiles import active_config_dir

    return active_config_dir(data_dir) / "alamp_config.json"


def _saved_key(data_dir, provider, endpoint, chat_config_path):
    config_path = _service_config_path(data_dir, chat_config_path)
    if config_path.is_file():
        services = json.loads(config_path.read_text(encoding="utf-8")).get("embedding_services", [])
        for service in services:
            key = service.get("api_key") or ""
            if key and key != "your-key" and embedding_endpoint(service["url"]) == endpoint:
                return key
    if provider != "custom":
        _, _, base, key = provider_connection(saved_chat_config(data_dir, chat_config_path), find_by_name(provider))
        if base and embedding_endpoint(base) == endpoint:
            return key
    return ""


def provider_options(data_dir="", chat_config_path=None):
    return json.dumps([
        {**option, "savedKey": bool(data_dir and option["base"] and
                                    _saved_key(data_dir, option["id"], embedding_endpoint(option["base"]), chat_config_path))}
        for option in _PROVIDERS
    ])


def _catalog(provider, endpoint, key):
    if provider == "openrouter":
        url = endpoint + "/models"
    else:
        url = endpoint.removesuffix("/embeddings") + "/models"
    response = httpx.get(url, headers={"Authorization": f"Bearer {key}"} if key else {}, timeout=10)
    response.raise_for_status()
    return [
        {"id": row["id"], "label": row.get("name") or row["id"]}
        for row in response.json()["data"]
        if isinstance(row, dict) and isinstance(row.get("id"), str) and row["id"]
        and not row["id"].endswith(":batch")
        and (provider != "openai" or row["id"].startswith("text-embedding-"))
        and (provider != "custom" or not (row.get("architecture") or {}).get("output_modalities")
             or "embeddings" in row["architecture"]["output_modalities"])
    ]


def run_setup(data_dir, _template, operation, provider, address, key, model, chat_config_path=None):
    try:
        parsed = urlsplit(address)
        if (parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username
                or parsed.password or parsed.query or parsed.fragment):
            return '{"error":"address"}'
        endpoint = embedding_endpoint(address)
        key = key or _saved_key(data_dir, provider, endpoint, chat_config_path)
        if provider != "custom" and not key:
            return '{"error":"key"}'
        configure_android_tls(data_dir)
        if operation == "catalog":
            models = _catalog(provider, endpoint, key)
            return json.dumps({"models": models} if models else {"error": "catalog"})
        if not model:
            return '{"error":"model"}'

        config_path = _service_config_path(data_dir, chat_config_path)
        original = config_path.read_text(encoding="utf-8")
        config = json.loads(original)
        services = config.setdefault("embedding_services", [])
        existing = next(
            (index for index, entry in enumerate(services)
             if embedding_endpoint(entry["url"]) == endpoint and entry.get("model", EMBED_MODEL) == model),
            None,
        )
        service = {} if existing is None else services[existing].copy()
        service.update(url=endpoint, model=model, api_key=key)
        if model.rsplit("/", 1)[-1].startswith("text-embedding-3-"):
            service["dimensions"] = EXPECTED_DIMS
        asyncio.run(request_embedding(service, "AI-Lamp memory connection test"))
        if config_path.read_text(encoding="utf-8") != original:
            return '{"error":"changed"}'

        if existing is None:
            services.append(service)
        else:
            services[existing] = service
        write_text_atomic(config_path, json.dumps(config, ensure_ascii=False, indent=2) + "\n")
        return "{}"
    except EmbeddingDimensionError as exc:
        return json.dumps({"error": "dimensions", "actual": exc.actual, "expected": EXPECTED_DIMS})
    except httpx.HTTPStatusError as exc:
        if operation == "catalog" and exc.response.status_code not in (401, 403):
            return '{"error":"catalog"}'
        return json.dumps({"error": "request", "http": exc.response.status_code})
    except httpx.TimeoutException:
        return '{"error":"timeout"}'
    except httpx.RequestError:
        return '{"error":"connection"}'
    except (KeyError, IndexError, TypeError, ValueError, OSError):
        return json.dumps({"error": "catalog" if operation == "catalog" else "request"})
