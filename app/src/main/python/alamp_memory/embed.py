"""Получение эмбеддинга через bge-m3 (массив сервисов из alamp_config.json).

Порядок:
  1. Загружает список сервисов из alamp_config.json (секция embedding_services)
  2. Проходит по массиву по порядку (первый доступный = приоритетный)
  3. Для каждого сервиса определяет таймаут:
     - localhost / частный IP → 0.5с
     - внешний → 3с (или из поля timeout в конфиге)
  4. Если сервис недоступен — переходит к следующему
"""

from __future__ import annotations

import math
import os
import re
from urllib.parse import urlparse, urlsplit, urlunsplit

import httpx

from .config import load_services

EMBED_MODEL = "BAAI/bge-m3"
EXPECTED_DIMS = 1024


def _connect_timeout(url: str, override: float | None = None) -> float:
    """Определяет таймаут подключения по IP.

    - localhost / частный IP → 0.5с
    - внешний домен → 3с
    - override из конфига → берём его
    """
    if override is not None:
        return override
    host = urlparse(url).hostname or ""
    if host in ("localhost", "127.0.0.1", "::1"):
        return 0.5
    try:
        import ipaddress
        ip = ipaddress.ip_address(host)
        return 0.5 if ip.is_private else 3.0
    except ValueError:
        return 3.0  # домен — внешний


class EmbeddingDimensionError(ValueError):
    def __init__(self, actual: int):
        self.actual = actual
        super().__init__(f"Expected {EXPECTED_DIMS} embedding dimensions, got {actual}")


def embedding_endpoint(address: str) -> str:
    parsed = urlsplit(address)
    path = parsed.path.rstrip("/")
    if not path.endswith("/embeddings"):
        if not re.search(r"/v\d+$", path):
            path += "/api/v1" if parsed.hostname == "openrouter.ai" else "/v1"
        path += "/embeddings"
    return urlunsplit(parsed._replace(path=path))


async def _request_embeddings(service, inputs, fallback_key="", timeout=None):
    address = service["url"]
    connect_timeout = _connect_timeout(address, service.get("timeout"))
    request_timeout = timeout if timeout is not None else connect_timeout + 2
    token = service.get("api_key", "") or fallback_key
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    payload = {"input": inputs, "model": service.get("model", EMBED_MODEL)}
    if service.get("dimensions") is not None:
        payload["dimensions"] = service["dimensions"]
    async with httpx.AsyncClient(timeout=httpx.Timeout(request_timeout, connect=connect_timeout)) as client:
        response = await client.post(embedding_endpoint(address), json=payload, headers=headers)
        response.raise_for_status()
        return response.json()["data"]


def _validate_vector(vector):
    if not isinstance(vector, list):
        raise ValueError("Invalid embedding response")
    if len(vector) != EXPECTED_DIMS:
        raise EmbeddingDimensionError(len(vector))
    if not all(type(value) in (float, int) and math.isfinite(value) for value in vector):
        raise ValueError("Invalid embedding values")
    return vector


async def request_embedding(service, text, fallback_key="") -> list[float]:
    data = await _request_embeddings(service, text, fallback_key)
    return _validate_vector(data[0]["embedding"])


async def request_embedding_batch(service, texts, fallback_key="") -> list[list[float]]:
    data = await _request_embeddings(service, texts, fallback_key, timeout=60)
    if len(data) != len(texts):
        raise ValueError("Incomplete embedding batch")
    if any("index" in item for item in data):
        data = sorted(data, key=lambda item: item["index"])
        if [item["index"] for item in data] != list(range(len(texts))):
            raise ValueError("Invalid embedding batch indexes")
    return [_validate_vector(item["embedding"]) for item in data]


async def embed_text(
    text: str,
    api_key: str = "",
    db_path: str = "",
    for_indexing: bool = False,
) -> list[float]:
    """Получает эмбеддинг текста через первый доступный сервис.

    Args:
        text: Текст для эмбеддинга.
        api_key: Запасной ключ OpenRouter (если нет в конфиге).
        db_path: Путь к БД (для поиска alamp_config.json).
        for_indexing: Если True — используются только сервисы с indexing=true.

    Returns:
        Список из 1024 float.

    Raises:
        RuntimeError: Если ни один сервис не доступен.
    """
    services = load_services(db_path)

    # Если конфига нет — fallback на старый способ (env vars)
    if not services:
        return await _embed_fallback(text, api_key)

    # Фильтруем по indexing, если нужно
    candidates = [
        s for s in services
        if not for_indexing or s.get("indexing", True)
    ]
    if not candidates:
        candidates = services  # если все отфильтровались — берём все

    last_error = None
    for svc in candidates:
        try:
            return await request_embedding(svc, text, api_key)
        except Exception as exc:
            last_error = exc

    raise RuntimeError(
        f"Все сервисы эмбеддинга недоступны. Последняя ошибка: {last_error}"
    )


async def _embed_fallback(text: str, api_key: str = "") -> list[float]:
    """Старый fallback: LOCAL_EMBED_URL или OpenRouter из env."""
    local_url = os.environ.get("LOCAL_EMBED_URL", "")
    if local_url:
        url = local_url.rstrip("/") + "/v1/embeddings"
        headers = {}
    else:
        url = "https://openrouter.ai/api/v1/embeddings"
        token = os.environ.get("OPENROUTER_API_KEY", "") or api_key
        headers = {}
        if token:
            headers["Authorization"] = f"Bearer {token}"

    ssl_verify: str | bool = os.environ.get("SSL_CERT_FILE", "")
    if not ssl_verify or not os.path.exists(ssl_verify):
        ssl_verify = True

    async with httpx.AsyncClient(timeout=10, verify=ssl_verify) as client:
        resp = await client.post(
            url,
            json={"input": text, "model": EMBED_MODEL},
            headers=headers,
        )
        resp.raise_for_status()
        data = resp.json()

    emb = data["data"][0]["embedding"]
    if len(emb) != EXPECTED_DIMS:
        raise ValueError(
            f"Неверная размерность эмбеддинга: "
            f"ожидалось {EXPECTED_DIMS}, получено {len(emb)}"
        )
    return emb
