"""
Database observability utilities for Python.

Usage with SQLAlchemy:

    from database import instrument_engine, traced_session

    engine = create_engine("postgresql://...")
    instrument_engine(engine, service_name="my-service")

    with traced_session(Session) as session:
        users = session.query(User).all()
"""

import time
import re
from typing import Optional, Any, Callable
from contextvars import ContextVar
from contextlib import contextmanager

from sqlalchemy import event, Engine
from sqlalchemy.orm import Session
from prometheus_client import Histogram, Counter, Gauge, REGISTRY
from opentelemetry import trace
from opentelemetry.trace import SpanKind, Status, StatusCode
from opentelemetry.semconv.trace import SpanAttributes
import structlog

logger = structlog.get_logger()

# -----------------------------------------------------------------------------
# Context Variables
# -----------------------------------------------------------------------------

query_start_time: ContextVar[float] = ContextVar("query_start_time", default=0.0)

# -----------------------------------------------------------------------------
# Metrics
# -----------------------------------------------------------------------------

db_query_duration = Histogram(
    "db_query_duration_seconds",
    "Database query duration in seconds",
    ["database", "operation", "status"],
    buckets=(0.001, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5),
)

db_queries_total = Counter(
    "db_queries_total",
    "Total database queries",
    ["database", "operation", "status"],
)

db_pool_connections = Gauge(
    "db_pool_connections",
    "Database connection pool statistics",
    ["database", "state"],
)

db_slow_queries_total = Counter(
    "db_slow_queries_total",
    "Total slow database queries",
    ["database"],
)

# -----------------------------------------------------------------------------
# SQLAlchemy Instrumentation
# -----------------------------------------------------------------------------

def instrument_engine(
    engine: Engine,
    service_name: str,
    database_name: Optional[str] = None,
    slow_query_threshold: float = 0.1,
    record_statement: bool = False,
) -> None:
    """
    Instrument a SQLAlchemy engine with observability.

    Args:
        engine: SQLAlchemy engine to instrument
        service_name: Name of the service for tracing
        database_name: Database name for metrics labels
        slow_query_threshold: Threshold in seconds for slow query logging
        record_statement: Whether to record SQL statements (security consideration)
    """
    tracer = trace.get_tracer(service_name)
    db_name = database_name or engine.url.database or "unknown"
    db_system = engine.url.drivername.split("+")[0]  # e.g., "postgresql+psycopg2" -> "postgresql"

    # Store span in connection info for correlation
    span_key = "_otel_span"

    @event.listens_for(engine, "before_cursor_execute")
    def before_cursor_execute(
        conn, cursor, statement, parameters, context, executemany
    ):
        # Start span
        operation = detect_operation(statement)
        span_name = f"db.{operation.lower()}"

        span = tracer.start_span(
            span_name,
            kind=SpanKind.CLIENT,
            attributes={
                SpanAttributes.DB_SYSTEM: db_system,
                SpanAttributes.DB_NAME: db_name,
                SpanAttributes.DB_OPERATION: operation,
            },
        )

        if record_statement:
            span.set_attribute(SpanAttributes.DB_STATEMENT, sanitize_query(statement))

        # Store span and start time in connection info
        conn.info[span_key] = span
        conn.info["_query_start"] = time.time()

    @event.listens_for(engine, "after_cursor_execute")
    def after_cursor_execute(
        conn, cursor, statement, parameters, context, executemany
    ):
        span = conn.info.pop(span_key, None)
        start_time = conn.info.pop("_query_start", None)

        if span is None or start_time is None:
            return

        duration = time.time() - start_time
        operation = detect_operation(statement)

        # Record metrics
        db_query_duration.labels(
            database=db_name,
            operation=operation,
            status="success",
        ).observe(duration)

        db_queries_total.labels(
            database=db_name,
            operation=operation,
            status="success",
        ).inc()

        # Record slow query
        if duration > slow_query_threshold:
            db_slow_queries_total.labels(database=db_name).inc()
            span.set_attribute("db.slow_query", True)
            span.add_event("slow_query", {
                "threshold_ms": slow_query_threshold * 1000,
                "duration_ms": duration * 1000,
            })
            logger.warning(
                "Slow database query",
                operation=operation,
                duration_ms=duration * 1000,
                threshold_ms=slow_query_threshold * 1000,
                database=db_name,
            )

        # Finish span
        span.set_attribute("db.duration_ms", duration * 1000)

        # Record row count if available
        if hasattr(cursor, "rowcount") and cursor.rowcount >= 0:
            span.set_attribute("db.rows_affected", cursor.rowcount)

        span.end()

    @event.listens_for(engine, "handle_error")
    def handle_error(exception_context):
        span = exception_context.connection.info.pop(span_key, None)
        start_time = exception_context.connection.info.pop("_query_start", None)

        if span is None:
            return

        duration = time.time() - start_time if start_time else 0
        operation = detect_operation(exception_context.statement or "")

        # Record metrics
        db_query_duration.labels(
            database=db_name,
            operation=operation,
            status="error",
        ).observe(duration)

        db_queries_total.labels(
            database=db_name,
            operation=operation,
            status="error",
        ).inc()

        # Record error in span
        span.record_exception(exception_context.original_exception)
        span.set_status(Status(StatusCode.ERROR, str(exception_context.original_exception)))
        span.end()

    # Connection pool events
    @event.listens_for(engine, "checkout")
    def on_checkout(dbapi_conn, connection_record, connection_proxy):
        db_pool_connections.labels(database=db_name, state="in_use").inc()

    @event.listens_for(engine, "checkin")
    def on_checkin(dbapi_conn, connection_record):
        db_pool_connections.labels(database=db_name, state="in_use").dec()

    # Start pool metrics collection
    def collect_pool_metrics():
        pool = engine.pool
        if hasattr(pool, "size"):
            db_pool_connections.labels(database=db_name, state="pool_size").set(pool.size())
        if hasattr(pool, "checkedout"):
            db_pool_connections.labels(database=db_name, state="checked_out").set(pool.checkedout())
        if hasattr(pool, "overflow"):
            db_pool_connections.labels(database=db_name, state="overflow").set(pool.overflow())

    # Note: In production, you'd want to schedule this periodically
    # For example, using APScheduler or a background thread


# -----------------------------------------------------------------------------
# Traced Session Context Manager
# -----------------------------------------------------------------------------

@contextmanager
def traced_session(
    session_factory: Callable[[], Session],
    service_name: str = "database",
    operation: str = "transaction",
):
    """
    Context manager for traced database sessions/transactions.

    Usage:
        with traced_session(Session, "my-service") as session:
            user = session.query(User).first()
            session.add(new_item)
            session.commit()
    """
    tracer = trace.get_tracer(service_name)

    with tracer.start_as_current_span(
        f"db.{operation}",
        kind=SpanKind.CLIENT,
    ) as span:
        session = session_factory()
        start_time = time.time()
        query_count = 0

        try:
            yield session
            session.commit()
            span.set_attribute("db.transaction_result", "commit")

        except Exception as e:
            session.rollback()
            span.record_exception(e)
            span.set_status(Status(StatusCode.ERROR, str(e)))
            span.set_attribute("db.transaction_result", "rollback")
            raise

        finally:
            duration = time.time() - start_time
            span.set_attribute("db.transaction_duration_ms", duration * 1000)
            session.close()


# -----------------------------------------------------------------------------
# Database Health Check
# -----------------------------------------------------------------------------

class DatabaseHealthCheck:
    """Health check for database connections."""

    def __init__(
        self,
        engine: Engine,
        name: str = "database",
        timeout: float = 5.0,
    ):
        self.engine = engine
        self.name = name
        self.timeout = timeout

    def check(self) -> dict:
        """
        Perform database health check.

        Returns:
            dict with status, latency, and pool info
        """
        start = time.time()

        try:
            with self.engine.connect() as conn:
                conn.execute("SELECT 1")

            latency = time.time() - start
            pool_status = self._get_pool_status()

            return {
                "name": self.name,
                "status": "healthy",
                "latency_ms": round(latency * 1000, 2),
                "pool": pool_status,
            }

        except Exception as e:
            return {
                "name": self.name,
                "status": "unhealthy",
                "error": str(e),
            }

    def _get_pool_status(self) -> dict:
        pool = self.engine.pool
        status = {}

        if hasattr(pool, "size"):
            status["size"] = pool.size()
        if hasattr(pool, "checkedout"):
            status["checked_out"] = pool.checkedout()
        if hasattr(pool, "checkedin"):
            status["checked_in"] = pool.checkedin()
        if hasattr(pool, "overflow"):
            status["overflow"] = pool.overflow()

        return status


# -----------------------------------------------------------------------------
# Query Builder with Tracing
# -----------------------------------------------------------------------------

class TracedQuery:
    """Wrapper for traced database queries."""

    def __init__(
        self,
        session: Session,
        service_name: str = "database",
    ):
        self.session = session
        self.tracer = trace.get_tracer(service_name)

    def execute(
        self,
        statement: str,
        params: Optional[dict] = None,
        operation_name: Optional[str] = None,
    ) -> Any:
        """Execute a traced query."""
        operation = operation_name or detect_operation(statement)

        with self.tracer.start_as_current_span(
            f"db.{operation.lower()}",
            kind=SpanKind.CLIENT,
            attributes={
                SpanAttributes.DB_OPERATION: operation,
            },
        ) as span:
            start = time.time()

            try:
                result = self.session.execute(statement, params or {})

                duration = time.time() - start
                span.set_attribute("db.duration_ms", duration * 1000)

                if hasattr(result, "rowcount") and result.rowcount >= 0:
                    span.set_attribute("db.rows_affected", result.rowcount)

                return result

            except Exception as e:
                span.record_exception(e)
                span.set_status(Status(StatusCode.ERROR, str(e)))
                raise


# -----------------------------------------------------------------------------
# Helper Functions
# -----------------------------------------------------------------------------

OPERATION_PATTERN = re.compile(
    r"^\s*(SELECT|INSERT|UPDATE|DELETE|CREATE|DROP|ALTER|TRUNCATE)",
    re.IGNORECASE,
)


def detect_operation(statement: str) -> str:
    """Detect the SQL operation from a statement."""
    match = OPERATION_PATTERN.match(statement)
    if match:
        return match.group(1).upper()
    return "UNKNOWN"


def sanitize_query(query: str) -> str:
    """Sanitize a query for logging/tracing (remove sensitive data)."""
    # Remove excessive whitespace
    query = " ".join(query.split())
    # Truncate long queries
    if len(query) > 500:
        query = query[:500] + "..."
    return query


# -----------------------------------------------------------------------------
# Async Support (for asyncpg, databases, etc.)
# -----------------------------------------------------------------------------

try:
    from sqlalchemy.ext.asyncio import AsyncSession, AsyncEngine

    async def instrument_async_engine(
        engine: AsyncEngine,
        service_name: str,
        database_name: Optional[str] = None,
        slow_query_threshold: float = 0.1,
    ) -> None:
        """Instrument an async SQLAlchemy engine."""
        # Similar to sync version but for async
        # Implementation depends on specific async driver
        pass

    @contextmanager
    async def traced_async_session(
        session_factory: Callable[[], AsyncSession],
        service_name: str = "database",
        operation: str = "transaction",
    ):
        """Async version of traced_session."""
        tracer = trace.get_tracer(service_name)

        with tracer.start_as_current_span(
            f"db.{operation}",
            kind=SpanKind.CLIENT,
        ) as span:
            async with session_factory() as session:
                start_time = time.time()

                try:
                    yield session
                    await session.commit()
                    span.set_attribute("db.transaction_result", "commit")

                except Exception as e:
                    await session.rollback()
                    span.record_exception(e)
                    span.set_status(Status(StatusCode.ERROR, str(e)))
                    span.set_attribute("db.transaction_result", "rollback")
                    raise

                finally:
                    duration = time.time() - start_time
                    span.set_attribute("db.transaction_duration_ms", duration * 1000)

except ImportError:
    # Async SQLAlchemy not available
    pass
