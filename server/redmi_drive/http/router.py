from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Callable


@dataclass
class Route:
    method: str
    pattern: re.Pattern
    handler: Callable
    # None = public (only GET / and GET /health); otherwise the scope
    # the credential must carry: "drive" for the normal API, "admin"
    # for device management (master passphrase only in practice).
    required_scope: str | None = "drive"

    @property
    def auth_required(self) -> bool:
        return self.required_scope is not None


class Router:
    """Tiny reusable router: /api/files/{id}/restore style patterns."""

    def __init__(self):
        self.routes: list[Route] = []

    def add(self, method: str, path: str, handler: Callable, *,
            required_scope: str | None = "drive", auth_required: bool | None = None):
        if auth_required is not None:
            # Backwards-compatible spelling: auth_required=False is the
            # only way to declare a public route besides required_scope=None.
            required_scope = "drive" if auth_required else None
        pattern = re.sub(r"\{(\w+):path\}", r"(?P<\1>.+)", path)
        pattern = re.sub(r"\{(\w+)\}", r"(?P<\1>[^/]+)", pattern)
        self.routes.append(Route(method, re.compile(f"^{pattern}$"), handler,
                                 required_scope))
        return handler

    def route(self, method: str, path: str, *, required_scope: str | None = "drive"):
        def decorator(handler):
            self.add(method, path, handler, required_scope=required_scope)
            return handler
        return decorator

    def match(self, method: str, path: str):
        for route in self.routes:
            if route.method != method:
                continue
            matched = route.pattern.match(path)
            if matched:
                return route, matched.groupdict()
        return None, {}
