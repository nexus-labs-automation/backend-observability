# Python Observability Guide

Comprehensive guide for instrumenting Python backend services with OpenTelemetry.

## Quick Start

### Dependencies

```bash
pip install opentelemetry-api
pip install opentelemetry-sdk
pip install opentelemetry-exporter-otlp
pip install opentelemetry-instrumentation-fastapi
pip install opentelemetry-instrumentation-sqlalchemy
pip install opentelemetry-instrumentation-redis
pip install prometheus-client
pip install structlog
```

### Basic Setup

```python
import os
from opentelemetry import trace
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor
from opentelemetry.exporter.otlp.proto.grpc.trace_exporter import OTLPSpanExporter
from opentelemetry.sdk.resources import Resource, SERVICE_NAME, SERVICE_VERSION
from opentelemetry.propagate import set_global_textmap
from opentelemetry.propagators.composite import CompositePropagator
from opentelemetry.trace.propagation.tracecontext import TraceContextTextMapPropagator
from opentelemetry.baggage.propagation import W3CBaggagePropagator
from opentelemetry.sdk.trace.sampling import TraceIdRatioBased, ParentBased

def init_tracer():
    resource = Resource(attributes={
        SERVICE_NAME: "my-service",
        SERVICE_VERSION: "1.0.0",
        "deployment.environment": os.getenv("ENV", "development"),
    })

    # 10% sampling in production
    sampler = ParentBased(root=TraceIdRatioBased(0.1))

    provider = TracerProvider(resource=resource, sampler=sampler)

    exporter = OTLPSpanExporter(
        endpoint=os.getenv("OTEL_EXPORTER_OTLP_ENDPOINT", "localhost:4317"),
        insecure=True,
    )
    provider.add_span_processor(BatchSpanProcessor(exporter))

    trace.set_tracer_provider(provider)

    # Set up propagation
    set_global_textmap(CompositePropagator([
        TraceContextTextMapPropagator(),
        W3CBaggagePropagator(),
    ]))

    return trace.get_tracer(__name__)
```

---

## FastAPI Instrumentation

### Auto-instrumentation

```python
from fastapi import FastAPI
from opentelemetry.instrumentation.fastapi import FastAPIInstrumentor

app = FastAPI()

# Auto-instrument FastAPI
FastAPIInstrumentor.instrument_app(app)
```

### Custom Middleware with Metrics

```python
from fastapi import FastAPI, Request
from prometheus_client import Counter, Histogram, generate_latest
from starlette.middleware.base import BaseHTTPMiddleware
from starlette.responses import Response
import time

# Metrics
http_requests_total = Counter(
    "http_requests_total",
    "Total HTTP requests",
    ["method", "route", "status"]
)

http_request_duration = Histogram(
    "http_request_duration_seconds",
    "HTTP request duration",
    ["method", "route"],
    buckets=[.005, .01, .025, .05, .1, .25, .5, 1, 2.5, 5, 10]
)

class MetricsMiddleware(BaseHTTPMiddleware):
    async def dispatch(self, request: Request, call_next):
        start_time = time.time()

        response = await call_next(request)

        duration = time.time() - start_time
        route = request.scope.get("route")
        route_path = route.path if route else request.url.path

        http_requests_total.labels(
            method=request.method,
            route=route_path,
            status=response.status_code
        ).inc()

        http_request_duration.labels(
            method=request.method,
            route=route_path
        ).observe(duration)

        return response

app = FastAPI()
app.add_middleware(MetricsMiddleware)

@app.get("/metrics")
async def metrics():
    return Response(
        content=generate_latest(),
        media_type="text/plain"
    )
```

---

## Database Instrumentation

### SQLAlchemy

```python
from sqlalchemy import create_engine, event
from opentelemetry.instrumentation.sqlalchemy import SQLAlchemyInstrumentor
from prometheus_client import Histogram, Gauge
import time

# Auto-instrument SQLAlchemy
SQLAlchemyInstrumentor().instrument()

engine = create_engine(os.getenv("DATABASE_URL"))

# Connection pool metrics
db_connections_active = Gauge(
    "db_connections_active",
    "Active database connections",
    ["db"]
)

db_query_duration = Histogram(
    "db_query_duration_seconds",
    "Database query duration",
    ["db", "operation"],
    buckets=[.001, .005, .01, .025, .05, .1, .25, .5, 1, 2.5]
)

# Query timing
@event.listens_for(engine, "before_cursor_execute")
def before_cursor_execute(conn, cursor, statement, parameters, context, executemany):
    conn.info.setdefault("query_start_time", []).append(time.time())

@event.listens_for(engine, "after_cursor_execute")
def after_cursor_execute(conn, cursor, statement, parameters, context, executemany):
    start_time = conn.info["query_start_time"].pop()
    duration = time.time() - start_time

    # Determine operation type
    operation = statement.split()[0].upper() if statement else "UNKNOWN"

    db_query_duration.labels(
        db="postgres",
        operation=operation
    ).observe(duration)

# Pool metrics collector
def collect_pool_metrics():
    pool = engine.pool
    db_connections_active.labels(db="postgres").set(pool.checkedout())
```

### Async SQLAlchemy (asyncpg)

```python
from sqlalchemy.ext.asyncio import create_async_engine, AsyncSession
from opentelemetry.instrumentation.asyncpg import AsyncPGInstrumentor

AsyncPGInstrumentor().instrument()

engine = create_async_engine(os.getenv("DATABASE_URL"))
```

---

## Structured Logging

### Using structlog

```python
import structlog
from opentelemetry import trace

def add_trace_context(logger, method_name, event_dict):
    """Add trace context to log entries."""
    span = trace.get_current_span()
    if span.is_recording():
        ctx = span.get_span_context()
        event_dict["trace_id"] = format(ctx.trace_id, "032x")
        event_dict["span_id"] = format(ctx.span_id, "016x")
    return event_dict

structlog.configure(
    processors=[
        structlog.stdlib.filter_by_level,
        structlog.stdlib.add_logger_name,
        structlog.stdlib.add_log_level,
        add_trace_context,
        structlog.stdlib.PositionalArgumentsFormatter(),
        structlog.processors.TimeStamper(fmt="iso"),
        structlog.processors.StackInfoRenderer(),
        structlog.processors.format_exc_info,
        structlog.processors.UnicodeDecoder(),
        structlog.processors.JSONRenderer()
    ],
    wrapper_class=structlog.stdlib.BoundLogger,
    context_class=dict,
    logger_factory=structlog.stdlib.LoggerFactory(),
    cache_logger_on_first_use=True,
)

logger = structlog.get_logger()

# Usage
async def handle_request(request):
    logger.info("processing_request",
        user_id=request.user_id,
        action="checkout"
    )
```

---

## Error Handling

```python
from opentelemetry import trace
from opentelemetry.trace import Status, StatusCode
from prometheus_client import Counter
import structlog

logger = structlog.get_logger()

errors_total = Counter(
    "errors_total",
    "Total errors",
    ["error_type", "job", "step"]
)

class AppError(Exception):
    def __init__(self, error_type: str, message: str, code: str = None,
                 retryable: bool = False):
        self.error_type = error_type
        self.message = message
        self.code = code
        self.retryable = retryable
        super().__init__(message)

def capture_error(error: Exception, job: str, step: str):
    span = trace.get_current_span()

    if isinstance(error, AppError):
        span.record_exception(error, attributes={
            "error.type": error.error_type,
            "error.code": error.code or "",
            "job.name": job,
            "job.step": step,
            "error.retryable": error.retryable,
        })
        span.set_status(Status(StatusCode.ERROR, error.message))
        error_type = error.error_type
    else:
        span.record_exception(error)
        span.set_status(Status(StatusCode.ERROR, str(error)))
        error_type = type(error).__name__

    logger.error("operation_failed",
        error_type=error_type,
        error_message=str(error),
        job=job,
        step=step
    )

    errors_total.labels(
        error_type=error_type,
        job=job,
        step=step
    ).inc()

# Usage
async def process_order(order_id: str):
    try:
        # Process order
        pass
    except Exception as e:
        capture_error(e, "checkout", "payment")
        raise
```

---

## Redis Instrumentation

```python
from opentelemetry.instrumentation.redis import RedisInstrumentor
from prometheus_client import Histogram, Counter
import redis.asyncio as redis
import time

RedisInstrumentor().instrument()

redis_client = redis.from_url(os.getenv("REDIS_URL"))

# Custom metrics
redis_operation_duration = Histogram(
    "redis_operation_duration_seconds",
    "Redis operation duration",
    ["operation"],
    buckets=[.001, .005, .01, .025, .05, .1]
)

redis_cache_hits = Counter(
    "redis_cache_hits_total",
    "Redis cache hits",
    ["key_prefix"]
)

redis_cache_misses = Counter(
    "redis_cache_misses_total",
    "Redis cache misses",
    ["key_prefix"]
)

async def cached_get(key: str):
    """Get with cache metrics."""
    prefix = key.split(":")[0] if ":" in key else "default"

    start = time.time()
    value = await redis_client.get(key)
    duration = time.time() - start

    redis_operation_duration.labels(operation="get").observe(duration)

    if value is not None:
        redis_cache_hits.labels(key_prefix=prefix).inc()
    else:
        redis_cache_misses.labels(key_prefix=prefix).inc()

    return value
```

---

## Health Checks

```python
from fastapi import FastAPI, Response
from pydantic import BaseModel
import asyncio

app = FastAPI()

class HealthResponse(BaseModel):
    status: str
    dependencies: dict[str, str] = {}

startup_complete = False

@app.get("/health/live")
async def liveness():
    return {"status": "ok"}

@app.get("/health/ready")
async def readiness(response: Response):
    checks = {}

    # Check database
    try:
        async with engine.begin() as conn:
            await asyncio.wait_for(
                conn.execute(text("SELECT 1")),
                timeout=2.0
            )
        checks["database"] = "healthy"
    except Exception as e:
        checks["database"] = f"unhealthy: {str(e)}"

    # Check Redis
    try:
        await asyncio.wait_for(
            redis_client.ping(),
            timeout=2.0
        )
        checks["cache"] = "healthy"
    except Exception as e:
        checks["cache"] = f"unhealthy: {str(e)}"

    all_healthy = all(v == "healthy" for v in checks.values())

    if not all_healthy:
        response.status_code = 503

    return HealthResponse(
        status="healthy" if all_healthy else "unhealthy",
        dependencies=checks
    )

@app.get("/health/startup")
async def startup(response: Response):
    if not startup_complete:
        response.status_code = 503
        return {"status": "starting"}
    return {"status": "ok"}

@app.on_event("startup")
async def on_startup():
    global startup_complete
    # Initialize connections, warm caches, etc.
    await init_database()
    await warm_cache()
    startup_complete = True
```

---

## Celery/Background Jobs

```python
from opentelemetry.instrumentation.celery import CeleryInstrumentor
from celery import Celery
from celery.signals import (
    before_task_publish,
    task_prerun,
    task_postrun,
    task_failure
)
from prometheus_client import Counter, Histogram
import time

CeleryInstrumentor().instrument()

app = Celery("tasks", broker=os.getenv("CELERY_BROKER_URL"))

# Metrics
task_published = Counter(
    "celery_task_published_total",
    "Tasks published",
    ["task"]
)

task_duration = Histogram(
    "celery_task_duration_seconds",
    "Task execution duration",
    ["task"],
    buckets=[.1, .5, 1, 2.5, 5, 10, 30, 60, 120]
)

task_failures = Counter(
    "celery_task_failures_total",
    "Task failures",
    ["task"]
)

task_start_times = {}

@before_task_publish.connect
def on_publish(sender, **kwargs):
    task_published.labels(task=sender).inc()

@task_prerun.connect
def on_start(sender, task_id, **kwargs):
    task_start_times[task_id] = time.time()

@task_postrun.connect
def on_complete(sender, task_id, **kwargs):
    if task_id in task_start_times:
        duration = time.time() - task_start_times.pop(task_id)
        task_duration.labels(task=sender.name).observe(duration)

@task_failure.connect
def on_failure(sender, task_id, **kwargs):
    task_failures.labels(task=sender.name).inc()
```

---

## Anti-Patterns to Avoid

### 1. Blocking Event Loop
```python
# BAD: Blocking call in async context
def get_data():
    return requests.get(url)  # Blocks!

# GOOD: Use async client
async def get_data():
    async with httpx.AsyncClient() as client:
        return await client.get(url)
```

### 2. High Cardinality Labels
```python
# BAD: User ID as label
http_requests_total.labels(
    method=method,
    route=route,
    status=status,
    user_id=user_id  # Explodes cardinality!
).inc()

# GOOD: Use span attributes for high cardinality
span.set_attribute("user.id", user_id)
http_requests_total.labels(method=method, route=route, status=status).inc()
```

### 3. f-strings in Logs
```python
# BAD: Eager string formatting
logger.info(f"Processing order {order_id} for user {user_id}")

# GOOD: Structured logging with lazy evaluation
logger.info("processing_order", order_id=order_id, user_id=user_id)
```

### 4. Missing Context Propagation
```python
# BAD: No context propagation
async with httpx.AsyncClient() as client:
    response = await client.get(url)

# GOOD: Propagate trace context
from opentelemetry.propagate import inject

headers = {}
inject(headers)
async with httpx.AsyncClient() as client:
    response = await client.get(url, headers=headers)
```

---

## Full Example

See `templates/python/middleware.py` for a complete middleware implementation.

## Related

- `../vendors/datadog/python.md` - Datadog-specific setup
- `../vendors/grafana/python.md` - Prometheus/Grafana setup
- `../../patterns/async-patterns.md` - Async best practices
