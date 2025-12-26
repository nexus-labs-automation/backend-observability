"""
Observability middleware for Python web frameworks.

Usage with FastAPI:

    from middleware import (
        RequestIDMiddleware,
        TracingMiddleware,
        MetricsMiddleware,
        LoggingMiddleware,
    )

    app = FastAPI()
    app.add_middleware(RequestIDMiddleware)
    app.add_middleware(TracingMiddleware, service_name="my-service")
    app.add_middleware(MetricsMiddleware, service_name="my-service")
    app.add_middleware(LoggingMiddleware)
"""

import time
import uuid
import logging
import traceback
from typing import Callable, Dict, Optional, Set
from contextvars import ContextVar

from starlette.middleware.base import BaseHTTPMiddleware
from starlette.requests import Request
from starlette.responses import Response
from starlette.types import ASGIApp
from prometheus_client import Counter, Histogram, Gauge, REGISTRY
from opentelemetry import trace
from opentelemetry.trace import SpanKind, Status, StatusCode
from opentelemetry.trace.propagation.tracecontext import TraceContextTextMapPropagator
from opentelemetry.semconv.trace import SpanAttributes
import structlog

# -----------------------------------------------------------------------------
# Context Variables
# -----------------------------------------------------------------------------

request_id_var: ContextVar[str] = ContextVar("request_id", default="")
start_time_var: ContextVar[float] = ContextVar("start_time", default=0.0)


def get_request_id() -> str:
    """Get the current request ID from context."""
    return request_id_var.get()


# -----------------------------------------------------------------------------
# Request ID Middleware
# -----------------------------------------------------------------------------

REQUEST_ID_HEADER = "X-Request-ID"
TRACE_ID_HEADER = "X-Trace-ID"


class RequestIDMiddleware(BaseHTTPMiddleware):
    """Middleware that extracts or generates a request ID."""

    async def dispatch(self, request: Request, call_next: Callable) -> Response:
        # Extract or generate request ID
        request_id = request.headers.get(REQUEST_ID_HEADER, str(uuid.uuid4()))

        # Set context variables
        request_id_var.set(request_id)
        start_time_var.set(time.time())

        # Store in request state for handlers
        request.state.request_id = request_id

        response = await call_next(request)

        # Add request ID to response headers
        response.headers[REQUEST_ID_HEADER] = request_id

        return response


# -----------------------------------------------------------------------------
# Tracing Middleware
# -----------------------------------------------------------------------------

class TracingMiddleware(BaseHTTPMiddleware):
    """Middleware that creates distributed traces for requests."""

    def __init__(
        self,
        app: ASGIApp,
        service_name: str,
        skip_paths: Optional[Set[str]] = None,
        record_request_id: bool = True,
        record_user_agent: bool = True,
    ):
        super().__init__(app)
        self.tracer = trace.get_tracer(service_name)
        self.propagator = TraceContextTextMapPropagator()
        self.skip_paths = skip_paths or {"/health", "/ready", "/metrics"}
        self.record_request_id = record_request_id
        self.record_user_agent = record_user_agent

    async def dispatch(self, request: Request, call_next: Callable) -> Response:
        # Skip configured paths
        if request.url.path in self.skip_paths:
            return await call_next(request)

        # Extract trace context from incoming request
        ctx = self.propagator.extract(carrier=dict(request.headers))

        # Start span
        span_name = f"{request.method} {self._get_route_pattern(request)}"

        with self.tracer.start_as_current_span(
            span_name,
            context=ctx,
            kind=SpanKind.SERVER,
            attributes={
                SpanAttributes.HTTP_METHOD: request.method,
                SpanAttributes.HTTP_URL: str(request.url),
                SpanAttributes.HTTP_SCHEME: request.url.scheme,
                SpanAttributes.NET_HOST_NAME: request.url.hostname or "",
                SpanAttributes.HTTP_ROUTE: self._get_route_pattern(request),
            },
        ) as span:
            # Add optional attributes
            if self.record_request_id:
                span.set_attribute("request.id", get_request_id())

            if self.record_user_agent:
                user_agent = request.headers.get("user-agent", "")
                span.set_attribute(SpanAttributes.HTTP_USER_AGENT, user_agent)

            # Add trace ID to response headers
            trace_id = format(span.get_span_context().trace_id, "032x")

            try:
                response = await call_next(request)

                # Record response attributes
                span.set_attribute(SpanAttributes.HTTP_STATUS_CODE, response.status_code)

                # Set span status based on HTTP status
                if response.status_code >= 400:
                    span.set_status(Status(StatusCode.ERROR))

                response.headers[TRACE_ID_HEADER] = trace_id
                return response

            except Exception as e:
                span.record_exception(e)
                span.set_status(Status(StatusCode.ERROR, str(e)))
                raise

    def _get_route_pattern(self, request: Request) -> str:
        """Extract route pattern from request."""
        # Try to get the route pattern from the router
        if hasattr(request, "scope") and "route" in request.scope:
            route = request.scope["route"]
            if hasattr(route, "path"):
                return route.path
        return request.url.path


# -----------------------------------------------------------------------------
# Metrics Middleware
# -----------------------------------------------------------------------------

class MetricsMiddleware(BaseHTTPMiddleware):
    """Middleware that records RED metrics for HTTP requests."""

    # Class-level metrics (shared across instances)
    _request_duration: Optional[Histogram] = None
    _request_total: Optional[Counter] = None
    _requests_in_flight: Optional[Gauge] = None
    _response_size: Optional[Histogram] = None

    def __init__(
        self,
        app: ASGIApp,
        service_name: str,
        skip_paths: Optional[Set[str]] = None,
        buckets: Optional[tuple] = None,
        registry=None,
    ):
        super().__init__(app)
        self.service_name = service_name
        self.skip_paths = skip_paths or {"/health", "/ready", "/metrics"}
        self.registry = registry or REGISTRY

        # Initialize metrics once
        if MetricsMiddleware._request_duration is None:
            buckets = buckets or (0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10)

            MetricsMiddleware._request_duration = Histogram(
                "http_request_duration_seconds",
                "HTTP request duration in seconds",
                ["method", "route", "status_code"],
                buckets=buckets,
                registry=self.registry,
            )

            MetricsMiddleware._request_total = Counter(
                "http_requests_total",
                "Total HTTP requests",
                ["method", "route", "status_code"],
                registry=self.registry,
            )

            MetricsMiddleware._requests_in_flight = Gauge(
                "http_requests_in_flight",
                "Current number of HTTP requests being processed",
                registry=self.registry,
            )

            MetricsMiddleware._response_size = Histogram(
                "http_response_size_bytes",
                "HTTP response size in bytes",
                ["method", "route"],
                buckets=(100, 1000, 10000, 100000, 1000000),
                registry=self.registry,
            )

    async def dispatch(self, request: Request, call_next: Callable) -> Response:
        # Skip configured paths
        if request.url.path in self.skip_paths:
            return await call_next(request)

        MetricsMiddleware._requests_in_flight.inc()
        start = time.time()

        try:
            response = await call_next(request)

            duration = time.time() - start
            route = self._get_route_pattern(request)
            status = self._status_code_label(response.status_code)

            MetricsMiddleware._request_duration.labels(
                method=request.method,
                route=route,
                status_code=status,
            ).observe(duration)

            MetricsMiddleware._request_total.labels(
                method=request.method,
                route=route,
                status_code=status,
            ).inc()

            # Record response size if available
            if "content-length" in response.headers:
                size = int(response.headers["content-length"])
                MetricsMiddleware._response_size.labels(
                    method=request.method,
                    route=route,
                ).observe(size)

            return response

        finally:
            MetricsMiddleware._requests_in_flight.dec()

    def _get_route_pattern(self, request: Request) -> str:
        """Extract route pattern from request."""
        if hasattr(request, "scope") and "route" in request.scope:
            route = request.scope["route"]
            if hasattr(route, "path"):
                return route.path
        return request.url.path

    def _status_code_label(self, status: int) -> str:
        """Group status codes to reduce cardinality."""
        if 200 <= status < 300:
            return "2xx"
        elif 300 <= status < 400:
            return "3xx"
        elif 400 <= status < 500:
            return "4xx"
        elif status >= 500:
            return "5xx"
        return "unknown"


# -----------------------------------------------------------------------------
# Logging Middleware
# -----------------------------------------------------------------------------

class LoggingMiddleware(BaseHTTPMiddleware):
    """Middleware that logs requests with structured logging."""

    def __init__(
        self,
        app: ASGIApp,
        logger: Optional[structlog.BoundLogger] = None,
        skip_paths: Optional[Set[str]] = None,
        slow_request_threshold: float = 1.0,
    ):
        super().__init__(app)
        self.logger = logger or structlog.get_logger()
        self.skip_paths = skip_paths or {"/health", "/ready"}
        self.slow_request_threshold = slow_request_threshold

    async def dispatch(self, request: Request, call_next: Callable) -> Response:
        # Skip configured paths
        if request.url.path in self.skip_paths:
            return await call_next(request)

        start = time.time()

        # Get trace context
        span = trace.get_current_span()
        span_context = span.get_span_context()
        trace_id = format(span_context.trace_id, "032x") if span_context.is_valid else ""
        span_id = format(span_context.span_id, "016x") if span_context.is_valid else ""

        try:
            response = await call_next(request)
            duration = time.time() - start

            log_data = {
                "method": request.method,
                "path": request.url.path,
                "status": response.status_code,
                "duration_ms": round(duration * 1000, 2),
                "trace_id": trace_id,
                "span_id": span_id,
                "request_id": get_request_id(),
            }

            # Log level based on status and duration
            if response.status_code >= 500:
                self.logger.error("HTTP request completed with server error", **log_data)
            elif response.status_code >= 400:
                self.logger.warning("HTTP request completed with client error", **log_data)
            elif duration > self.slow_request_threshold:
                self.logger.warning("HTTP request completed (slow)", **log_data)
            else:
                self.logger.info("HTTP request completed", **log_data)

            return response

        except Exception as e:
            duration = time.time() - start
            self.logger.exception(
                "HTTP request failed with exception",
                method=request.method,
                path=request.url.path,
                duration_ms=round(duration * 1000, 2),
                trace_id=trace_id,
                span_id=span_id,
                request_id=get_request_id(),
                error=str(e),
            )
            raise


# -----------------------------------------------------------------------------
# Exception Handler Middleware
# -----------------------------------------------------------------------------

class ExceptionHandlerMiddleware(BaseHTTPMiddleware):
    """Middleware that catches exceptions and records them properly."""

    def __init__(
        self,
        app: ASGIApp,
        logger: Optional[structlog.BoundLogger] = None,
        include_traceback: bool = False,
    ):
        super().__init__(app)
        self.logger = logger or structlog.get_logger()
        self.include_traceback = include_traceback

    async def dispatch(self, request: Request, call_next: Callable) -> Response:
        try:
            return await call_next(request)

        except Exception as e:
            # Record error in current span
            span = trace.get_current_span()
            span.record_exception(e)
            span.set_status(Status(StatusCode.ERROR, str(e)))

            # Log the exception
            log_data = {
                "error": str(e),
                "error_type": type(e).__name__,
                "request_id": get_request_id(),
                "path": request.url.path,
            }

            if self.include_traceback:
                log_data["traceback"] = traceback.format_exc()

            self.logger.exception("Unhandled exception", **log_data)

            # Return error response with trace ID for debugging
            span_context = span.get_span_context()
            trace_id = format(span_context.trace_id, "032x") if span_context.is_valid else ""

            from starlette.responses import JSONResponse
            return JSONResponse(
                status_code=500,
                content={
                    "error": "Internal Server Error",
                    "trace_id": trace_id,
                    "request_id": get_request_id(),
                },
            )


# -----------------------------------------------------------------------------
# Timeout Middleware
# -----------------------------------------------------------------------------

import asyncio

class TimeoutMiddleware(BaseHTTPMiddleware):
    """Middleware that enforces request timeouts."""

    def __init__(
        self,
        app: ASGIApp,
        timeout: float = 30.0,
        skip_paths: Optional[Set[str]] = None,
    ):
        super().__init__(app)
        self.timeout = timeout
        self.skip_paths = skip_paths or set()

    async def dispatch(self, request: Request, call_next: Callable) -> Response:
        # Skip configured paths
        if request.url.path in self.skip_paths:
            return await call_next(request)

        try:
            return await asyncio.wait_for(
                call_next(request),
                timeout=self.timeout,
            )
        except asyncio.TimeoutError:
            span = trace.get_current_span()
            span.set_status(Status(StatusCode.ERROR, "Request timeout"))
            span.set_attribute("timeout_seconds", self.timeout)

            from starlette.responses import JSONResponse
            return JSONResponse(
                status_code=504,
                content={
                    "error": "Request Timeout",
                    "timeout": self.timeout,
                    "request_id": get_request_id(),
                },
            )


# -----------------------------------------------------------------------------
# Decorator for Function Tracing
# -----------------------------------------------------------------------------

from functools import wraps

def traced(
    name: Optional[str] = None,
    attributes: Optional[Dict[str, str]] = None,
):
    """Decorator to trace a function execution."""
    def decorator(func: Callable):
        tracer = trace.get_tracer(__name__)
        span_name = name or func.__name__

        @wraps(func)
        async def async_wrapper(*args, **kwargs):
            with tracer.start_as_current_span(
                span_name,
                attributes=attributes or {},
            ) as span:
                try:
                    result = await func(*args, **kwargs)
                    return result
                except Exception as e:
                    span.record_exception(e)
                    span.set_status(Status(StatusCode.ERROR, str(e)))
                    raise

        @wraps(func)
        def sync_wrapper(*args, **kwargs):
            with tracer.start_as_current_span(
                span_name,
                attributes=attributes or {},
            ) as span:
                try:
                    result = func(*args, **kwargs)
                    return result
                except Exception as e:
                    span.record_exception(e)
                    span.set_status(Status(StatusCode.ERROR, str(e)))
                    raise

        if asyncio.iscoroutinefunction(func):
            return async_wrapper
        return sync_wrapper

    return decorator


# -----------------------------------------------------------------------------
# Metrics Decorator
# -----------------------------------------------------------------------------

def metered(
    name: str,
    description: str = "",
    labels: Optional[Dict[str, str]] = None,
):
    """Decorator to record metrics for a function."""
    histogram = Histogram(
        f"{name}_duration_seconds",
        description or f"Duration of {name}",
        list((labels or {}).keys()) + ["status"],
    )
    counter = Counter(
        f"{name}_total",
        f"Total calls to {name}",
        list((labels or {}).keys()) + ["status"],
    )

    def decorator(func: Callable):
        @wraps(func)
        async def async_wrapper(*args, **kwargs):
            start = time.time()
            status = "success"
            try:
                result = await func(*args, **kwargs)
                return result
            except Exception:
                status = "error"
                raise
            finally:
                duration = time.time() - start
                label_values = {**(labels or {}), "status": status}
                histogram.labels(**label_values).observe(duration)
                counter.labels(**label_values).inc()

        @wraps(func)
        def sync_wrapper(*args, **kwargs):
            start = time.time()
            status = "success"
            try:
                result = func(*args, **kwargs)
                return result
            except Exception:
                status = "error"
                raise
            finally:
                duration = time.time() - start
                label_values = {**(labels or {}), "status": status}
                histogram.labels(**label_values).observe(duration)
                counter.labels(**label_values).inc()

        if asyncio.iscoroutinefunction(func):
            return async_wrapper
        return sync_wrapper

    return decorator
