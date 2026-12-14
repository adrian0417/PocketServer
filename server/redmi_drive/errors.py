from __future__ import annotations


class DriveError(Exception):
    status = 500

    def __init__(self, message: str, *, headers: dict | None = None, **extra):
        super().__init__(message)
        self.message = message
        self.extra = extra
        # Extra response headers (e.g. Retry-After on 429). Never put
        # secrets here: headers end up in client-visible responses/logs.
        self.headers = dict(headers or {})


class ValidationError(DriveError):
    status = 400


class UnauthorizedError(DriveError):
    status = 401


class ForbiddenError(DriveError):
    status = 403


class NotFoundError(DriveError):
    status = 404


class ConflictError(DriveError):
    status = 409


class PayloadTooLargeError(DriveError):
    status = 413


class UnsupportedMediaTypeError(DriveError):
    status = 415


class UnprocessableError(DriveError):
    status = 422


class ServiceUnavailableError(DriveError):
    status = 503


class RateLimitedError(DriveError):
    status = 429

    def __init__(self, message: str, *, retry_after: int, **extra):
        retry_after = max(1, int(retry_after))
        super().__init__(
            message,
            headers={"Retry-After": str(retry_after)},
            code="rate_limited",
            retry_after=retry_after,
            **extra,
        )
        self.retry_after = retry_after
