#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Управление эмбеддером (bge-m3 / llama-server) для векторной памяти.

Ищет живой постоянный эмбеддер (STATIC), иначе поднимает динамический
llama-server на свободном GPU выбранной машины.

STATIC — список (host, port) для проверки «жив ли».
MACHINES — словарь имя_машины → {host, user} для динамического подъёма.

Динамический эмбеддер:
  - порт = 8785 + номер GPU (GPU0→8785, GPU1→8786, …)
  - state-файл per-schema: /tmp/embedder_dynamic_{schema}.json
  - на fox — локальный subprocess, на worker* — через ssh
"""

import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request

# ─── Постоянные эмбеддеры (systemd-сервисы) ──────────────────────────
# Каждый кортеж (host, port) — проверяем HEAD /health
STATIC = [
    ("127.0.0.1", 8788),      # fox/bge-m3.service (Quadro P400)
    ("192.168.0.102", 8785),  # worker102, GPU0, systemd
    ("192.168.0.104", 8785),  # worker104, GPU0, systemd
]

MACHINES = {
    "fox":     {"host": "127.0.0.1",     "user": None},
    "worker102": {"host": "192.168.0.102", "user": "ubuntu"},
    "worker104": {"host": "192.168.0.104", "user": "ubuntu"},
}

# Путь к llama-server в venv (везде одинаковый после установки через pip)
LLAMA_SERVER = "/home/ubuntu/llama.cpp-src/build-cuda/bin/llama-server"
LLAMA_SERVER_ALT = os.path.expanduser("~/.local/bin/llama-server")


def statefile(schema: str = "lana") -> str:
    return f"/tmp/embedder_dynamic_{schema}.json"


def check_embedder(host: str, port: int, timeout: float = 3.0) -> bool:
    """Проверить, отвечает ли эмбеддер по адресу."""
    url = f"http://{host}:{port}/health"
    try:
        req = urllib.request.Request(url, method="HEAD")
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status == 200
    except Exception:
        return False


def find_static() -> tuple | None:
    """Найти первый живой статический эмбеддер.
    Возвращает (url, False) — False означает «не наш, гасить не надо»."""
    for host, port in STATIC:
        if check_embedder(host, port):
            return f"http://{host}:{port}", False
    return None


def get_free_gpu(machine: str) -> int:
    """Определить номер свободного GPU на машине через nvidia-smi.
    Возвращает номер GPU (0-based) с наименьшей занятой памятью."""
    host_info = MACHINES.get(machine)
    if not host_info:
        return 0

    if machine == "fox" or host_info["host"] in ("127.0.0.1", "localhost"):
        cmd = (
            "nvidia-smi --query-gpu=index,memory.used --format=csv,noheader,nounits "
            "2>/dev/null | sort -t, -k2 -n | head -1 | cut -d, -f1"
        )
        try:
            result = subprocess.run(cmd, shell=True, capture_output=True, text=True, timeout=10)
            gpu = int(result.stdout.strip())
            return gpu
        except Exception:
            return 0
    else:
        # remote — через ssh
        ssh_cmd = (
            f"ssh -o StrictHostKeyChecking=no -o ConnectTimeout=5 {host_info['user']}@{host_info['host']} "
            f"\"nvidia-smi --query-gpu=index,memory.used --format=csv,noheader,nounits "
            f"2>/dev/null | sort -t, -k2 -n | head -1 | cut -d, -f1\""
        )
        try:
            result = subprocess.run(ssh_cmd, shell=True, capture_output=True, text=True, timeout=15)
            gpu = int(result.stdout.strip())
            return gpu
        except Exception:
            return 0


def start_dynamic(machine: str = None, schema: str = "lana") -> tuple:
    """Поднять llama-server на свободном GPU машины.
    Возвращает (url, True) — True означает «наш, нужно гасить при завершении»."""
    if machine is None:
        machine = "fox"

    host_info = MACHINES.get(machine)
    if not host_info:
        print(f"ensureembedder: неизвестная машина '{machine}'", file=sys.stderr)
        return None, False

    gpu = get_free_gpu(machine)
    port = 8785 + gpu
    url = f"http://{host_info['host']}:{port}"

    # Проверим, не занят ли уже порт (может, там уже живой эмбеддер)
    if check_embedder(host_info['host'], port):
        print(f"ensureembedder: порт {port} уже занят живым эмбеддером — используем", file=sys.stderr)
        return url, False

    model_path = "/home/ubuntu/FAMILY/models/stt/bge-m3-q4_k_m.gguf"
    if not os.path.exists(model_path):
        # fallback
        alt = os.path.expanduser("~/models/bge-m3-q4km.gguf")
        if os.path.exists(alt):
            model_path = alt
        else:
            print(f"ensureembedder: модель не найдена ({model_path})", file=sys.stderr)
            return None, False

    # Выбираем путь к llama-server
    ls_path = LLAMA_SERVER if os.path.exists(LLAMA_SERVER) else LLAMA_SERVER_ALT
    if not os.path.exists(ls_path):
        print(f"ensureembedder: llama-server не найден", file=sys.stderr)
        return None, False

    cmd = (
        f"{ls_path} --host 0.0.0.0 --port {port} "
        f"--embedding --pooling mean "
        f"-m {model_path} "
        f"--ctx-size 8192 --batch-size 2048 --ubatch-size 2048 "
        f"--n-gpu-layers 99 "
        f"-ngl 99 "
        f"--device CUDA{'' if machine == 'fox' else gpu} "
    )

    if machine == "fox":
        # Локальный запуск
        logfile = f"/tmp/embedder_{machine}_{port}.log"
        env = os.environ.copy()
        env["CUDA_VISIBLE_DEVICES"] = str(gpu)
        proc = subprocess.Popen(
            cmd.split(),
            stdout=open(logfile, "w"),
            stderr=subprocess.STDOUT,
            env=env,
        )
        pid = proc.pid
    else:
        # Удалённый запуск через ssh
        logfile = f"/tmp/embedder_{machine}_{port}_remote.log"
        ssh_cmd = (
            f"ssh -o StrictHostKeyChecking=no -o ConnectTimeout=5 "
            f"{host_info['user']}@{host_info['host']} "
            f"'export CUDA_VISIBLE_DEVICES={gpu}; nohup {ls_path} "
            f"--host 0.0.0.0 --port {port} "
            f"--embedding --pooling mean "
            f"-m {model_path} "
            f"--ctx-size 8192 --batch-size 2048 --ubatch-size 2048 "
            f"--n-gpu-layers 99 "
            f"-ngl 99 "
            f"> /tmp/embedder_{machine}_{port}.log 2>&1 & echo $!'"
        )
        result = subprocess.run(ssh_cmd, shell=True, capture_output=True, text=True, timeout=30)
        try:
            pid = int(result.stdout.strip())
        except ValueError:
            print(f"ensureembedder: не удалось получить PID от {machine}", file=sys.stderr)
            print(f"  stdout: {result.stdout}", file=sys.stderr)
            print(f"  stderr: {result.stderr}", file=sys.stderr)
            return None, False

    # Сохраняем state
    st = {"machine": machine, "host": host_info["host"], "port": port,
          "gpu": gpu, "pid": pid, "schema": schema}
    with open(statefile(schema), "w") as f:
        json.dump(st, f)

    # Ждём, пока эмбеддер запустится (до 30 секунд)
    for i in range(30):
        if check_embedder(host_info["host"], port):
            print(f"ensureembedder: поднят {url} (PID {pid}, GPU {gpu})", file=sys.stderr)
            return url, True
        time.sleep(1)

    print(f"ensureembedder: таймаут ожидания {url}", file=sys.stderr)
    return None, False


def stop_dynamic(schema: str = "lana") -> bool:
    """Погасить динамический эмбеддер для указанной схемы."""
    sf = statefile(schema)
    if not os.path.exists(sf):
        print(f"ensureembedder: нет state-файла для схемы '{schema}'", file=sys.stderr)
        return False

    st = json.load(open(sf))
    print(f"ensureembedder: гашу {st['machine']}:{st['port']} (PID {st['pid']})", file=sys.stderr)

    machine = st["machine"]
    pid = st["pid"]
    host_info = MACHINES.get(machine)

    if machine == "fox" or (host_info and host_info["host"] in ("127.0.0.1", "localhost")):
        subprocess.run(["kill", str(pid)], timeout=5, capture_output=True)
    else:
        if host_info:
            ssh_cmd = (
                f"ssh -o StrictHostKeyChecking=no -o ConnectTimeout=5 "
                f"{host_info['user']}@{host_info['host']} "
                f"kill {pid} 2>/dev/null; true"
            )
            subprocess.run(ssh_cmd, shell=True, timeout=10)

    os.unlink(sf)
    return True


def ensure(machine: str = None, schema: str = "lana") -> tuple:
    """Найти живой постоянный эмбеддер или поднять динамический.
    Возвращает (url, is_ours): is_ours=True только если подняли сами.
    """
    # 1. Сначала пробуем статический
    result = find_static()
    if result:
        return result

    # 2. Пробуем порт, который мог остаться от нашего же динамического
    sf = statefile(schema)
    if os.path.exists(sf):
        try:
            st = json.load(open(sf))
            if check_embedder(st["host"], st["port"]):
                return f"http://{st['host']}:{st['port']}", True
        except Exception:
            pass
        # State-файл есть, но эмбеддер мёртв — удаляем
        os.unlink(sf)

    # 3. Поднимаем новый динамический
    return start_dynamic(machine, schema)


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser(description="Управление эмбеддером")
    parser.add_argument("action", choices=["ensure", "stop", "check", "start"],
                        help="действие")
    parser.add_argument("--machine", default=None, help="имя машины")
    parser.add_argument("--schema", default="lana", help="схема БД")
    args = parser.parse_args()

    if args.action == "ensure":
        url, ours = ensure(args.machine, args.schema)
        if url:
            print(url)
            sys.exit(0)
        else:
            print("FAIL", file=sys.stderr)
            sys.exit(1)
    elif args.action == "stop":
        stop_dynamic(args.schema)
    elif args.action == "check":
        result = find_static()
        if result:
            print(result[0])
        else:
            print("no static embedder available", file=sys.stderr)
            sys.exit(1)
    elif args.action == "start":
        url, ours = start_dynamic(args.machine, args.schema)
        if url:
            print(url)
            sys.exit(0)
        else:
            print("FAIL", file=sys.stderr)
            sys.exit(1)
