"""Select Android's system DNS for NanoBot's bundled DDGS client."""

from functools import partial
from types import SimpleNamespace


def configure():
    from ddgs import http_client
    from primp import Client, TimeoutError

    # The primp wheel's default DNS resolver calls ndk-context, which
    # isn't initialized when the wheel is loaded by Chaquopy.
    http_client.primp = SimpleNamespace(
        Client=partial(Client, dns_resolver="system"),
        TimeoutError=TimeoutError,
    )
