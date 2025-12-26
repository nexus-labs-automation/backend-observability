"""
Health Check utilities for Python backend applications.

Supports FastAPI, Flask, and standalone usage with proper liveness,
readiness, and startup probe patterns.

Usage with FastAPI:
    from fastapi import FastAPI
    from healthcheck import HealthRegistry, DatabaseHealthChecker

    app = FastAPI()
    health = HealthRegistry(version="1.0.0")

    health.register_readiness("database", DatabaseHealthChecker(engine))
    health.mount_fastapi(app)
"""

import asyncio
from abc import ABC, abstractmethod
from dataclasses import dataclass, field
from datetime import datetime, timezone
from enum import Enum
from typing import Any, Callable, Coroutine, Dict, List, Optional, Union
import time


# -----------------------------------------------------------------------------
# Types
# -----------------------------------------------------------------------------

class HealthStatus(str, Enum):
    HEALTHY = "healthy"
    UNHEALTHY = "unhealthy"
    DEGRADED = "degraded"


@dataclass
class ComponentHealth:
    name: str = ""
    status: HealthStatus = HealthStatus.HEALTHY
    message: Optional[str] = None
    latency_ms: Optional[int] = None
    details: Dict[str, Any] = field(default_factory=dict)

    def to_dict(self) -> Dict[str, Any]:
        result = {
            "name": self.name,
            "status": self.status.value,
        }
        if self.message:
            result["message"] = self.message
        if self.latency_ms is not None:
            result["latency_ms"] = self.latency_ms
        if self.details:
            result["details"] = self.details
        return result


@dataclass
class HealthResponse:
    status: HealthStatus = HealthStatus.HEALTHY
    version: Optional[str] = None
    components: List[ComponentHealth] = field(default_factory=list)
    timestamp: str = ""

    def to_dict(self) -> Dict[str, Any]:
        return {
            "status": self.status.value,
            "version": self.version,
            "components": [c.to_dict() for c in self.components],
            "timestamp": self.timestamp,
        }


# Health checker can be sync or async
HealthChecker = Callable[[], Union[ComponentHealth, Coroutine[Any, Any, ComponentHealth]]]


# -----------------------------------------------------------------------------
# Health Registry
# -----------------------------------------------------------------------------

class HealthRegistry:
    """
    Manages health checks for different probes.

    Liveness: Process is alive (DO NOT check external dependencies)
    Readiness: Service can handle requests (check dependencies)
    Startup: Initial setup complete (migrations, warmup)
    """

    def __init__(self, version: str = "unknown", timeout: float = 5.0):
        self.version = version
        self.timeout = timeout
        self._liveness_checks: Dict[str, HealthChecker] = {}
        self._readiness_checks: Dict[str, HealthChecker] = {}
        self._startup_checks: Dict[str, HealthChecker] = {}

    def register_liveness(self, name: str, checker: HealthChecker) -> None:
        """
        Register a liveness check.

        WARNING: Liveness checks should ONLY verify the process is alive.
        DO NOT check external dependencies - it causes unnecessary pod restarts.
        """
        self._liveness_checks[name] = checker

    def register_readiness(self, name: str, checker: HealthChecker) -> None:
        """
        Register a readiness check.

        Include database, cache, and critical dependency checks here.
        Failure removes the pod from the service load balancer.
        """
        self._readiness_checks[name] = checker

    def register_startup(self, name: str, checker: HealthChecker) -> None:
        """
        Register a startup check.

        Check that initialization is complete (migrations, cache warmup).
        Prevents liveness/readiness from running until startup passes.
        """
        self._startup_checks[name] = checker

    async def _run_check(self, name: str, checker: HealthChecker) -> ComponentHealth:
        """Run a single health check with timing."""
        start = time.monotonic()
        try:
            result = checker()
            if asyncio.iscoroutine(result):
                result = await asyncio.wait_for(result, timeout=self.timeout)
            result.name = name
            result.latency_ms = int((time.monotonic() - start) * 1000)
            return result
        except asyncio.TimeoutError:
            return ComponentHealth(
                name=name,
                status=HealthStatus.UNHEALTHY,
                message="Health check timeout",
                latency_ms=int(self.timeout * 1000),
            )
        except Exception as e:
            return ComponentHealth(
                name=name,
                status=HealthStatus.UNHEALTHY,
                message=str(e),
                latency_ms=int((time.monotonic() - start) * 1000),
            )

    async def _run_checks(self, checks: Dict[str, HealthChecker]) -> HealthResponse:
        """Run all checks concurrently."""
        if not checks:
            return HealthResponse(
                status=HealthStatus.HEALTHY,
                version=self.version,
                timestamp=datetime.now(timezone.utc).isoformat(),
            )

        tasks = [self._run_check(name, checker) for name, checker in checks.items()]
        components = await asyncio.gather(*tasks)

        overall_status = HealthStatus.HEALTHY
        for component in components:
            if component.status == HealthStatus.UNHEALTHY:
                overall_status = HealthStatus.UNHEALTHY
            elif component.status == HealthStatus.DEGRADED and overall_status == HealthStatus.HEALTHY:
                overall_status = HealthStatus.DEGRADED

        return HealthResponse(
            status=overall_status,
            version=self.version,
            components=list(components),
            timestamp=datetime.now(timezone.utc).isoformat(),
        )

    async def check_liveness(self) -> HealthResponse:
        """Run liveness checks."""
        return await self._run_checks(self._liveness_checks)

    async def check_readiness(self) -> HealthResponse:
        """Run readiness checks."""
        return await self._run_checks(self._readiness_checks)

    async def check_startup(self) -> HealthResponse:
        """Run startup checks."""
        return await self._run_checks(self._startup_checks)

    # -------------------------------------------------------------------------
    # Framework Integration
    # -------------------------------------------------------------------------

    def mount_fastapi(self, app, prefix: str = "") -> None:
        """Mount health endpoints on a FastAPI app."""
        from fastapi import Response
        from fastapi.responses import JSONResponse

        @app.get(f"{prefix}/healthz")
        async def liveness():
            response = await self.check_liveness()
            status_code = 200 if response.status != HealthStatus.UNHEALTHY else 503
            return JSONResponse(content=response.to_dict(), status_code=status_code)

        @app.get(f"{prefix}/readyz")
        async def readiness():
            response = await self.check_readiness()
            status_code = 200 if response.status != HealthStatus.UNHEALTHY else 503
            return JSONResponse(content=response.to_dict(), status_code=status_code)

        @app.get(f"{prefix}/startupz")
        async def startup():
            response = await self.check_startup()
            status_code = 200 if response.status != HealthStatus.UNHEALTHY else 503
            return JSONResponse(content=response.to_dict(), status_code=status_code)

    def mount_flask(self, app, prefix: str = "") -> None:
        """Mount health endpoints on a Flask app."""
        import asyncio
        from flask import jsonify

        def run_async(coro):
            loop = asyncio.new_event_loop()
            try:
                return loop.run_until_complete(coro)
            finally:
                loop.close()

        @app.route(f"{prefix}/healthz")
        def liveness():
            response = run_async(self.check_liveness())
            status_code = 200 if response.status != HealthStatus.UNHEALTHY else 503
            return jsonify(response.to_dict()), status_code

        @app.route(f"{prefix}/readyz")
        def readiness():
            response = run_async(self.check_readiness())
            status_code = 200 if response.status != HealthStatus.UNHEALTHY else 503
            return jsonify(response.to_dict()), status_code

        @app.route(f"{prefix}/startupz")
        def startup():
            response = run_async(self.check_startup())
            status_code = 200 if response.status != HealthStatus.UNHEALTHY else 503
            return jsonify(response.to_dict()), status_code


# -----------------------------------------------------------------------------
# Common Health Checkers
# -----------------------------------------------------------------------------

def DatabaseHealthChecker(engine) -> HealthChecker:
    """
    Create a health checker for SQLAlchemy engine.

    Usage:
        health.register_readiness("database", DatabaseHealthChecker(engine))
    """
    async def check() -> ComponentHealth:
        try:
            # For async engine
            if hasattr(engine, 'execute'):
                async with engine.connect() as conn:
                    await conn.execute("SELECT 1")
            else:
                # For sync engine
                with engine.connect() as conn:
                    conn.execute("SELECT 1")
            return ComponentHealth(status=HealthStatus.HEALTHY)
        except Exception as e:
            return ComponentHealth(
                status=HealthStatus.UNHEALTHY,
                message=str(e),
            )
    return check


def RedisHealthChecker(redis_client) -> HealthChecker:
    """
    Create a health checker for Redis.

    Usage:
        health.register_readiness("redis", RedisHealthChecker(redis))
    """
    async def check() -> ComponentHealth:
        try:
            result = await redis_client.ping()
            if result:
                return ComponentHealth(status=HealthStatus.HEALTHY)
            return ComponentHealth(
                status=HealthStatus.UNHEALTHY,
                message="Ping returned false",
            )
        except Exception as e:
            return ComponentHealth(
                status=HealthStatus.UNHEALTHY,
                message=str(e),
            )
    return check


def HTTPHealthChecker(url: str, timeout: float = 5.0) -> HealthChecker:
    """
    Create a health checker for an HTTP endpoint.

    Usage:
        health.register_readiness("payment-api", HTTPHealthChecker("https://api.stripe.com/health"))
    """
    async def check() -> ComponentHealth:
        try:
            import aiohttp
            async with aiohttp.ClientSession() as session:
                async with session.get(url, timeout=aiohttp.ClientTimeout(total=timeout)) as resp:
                    if 200 <= resp.status < 300:
                        return ComponentHealth(
                            status=HealthStatus.HEALTHY,
                            details={"status_code": resp.status},
                        )
                    return ComponentHealth(
                        status=HealthStatus.UNHEALTHY,
                        message=f"Unhealthy status: {resp.status}",
                        details={"status_code": resp.status},
                    )
        except Exception as e:
            return ComponentHealth(
                status=HealthStatus.UNHEALTHY,
                message=str(e),
            )
    return check


def ProcessHealthChecker() -> HealthChecker:
    """
    Create a basic liveness check.

    This should ALWAYS return healthy unless the process is deadlocked.
    DO NOT add external dependency checks to liveness.
    """
    def check() -> ComponentHealth:
        return ComponentHealth(status=HealthStatus.HEALTHY)
    return check


def DiskSpaceHealthChecker(path: str = "/", threshold_percent: float = 90.0) -> HealthChecker:
    """
    Create a disk space health checker.

    Usage:
        health.register_readiness("disk", DiskSpaceHealthChecker("/data", threshold_percent=85))
    """
    def check() -> ComponentHealth:
        import shutil
        total, used, free = shutil.disk_usage(path)
        percent_used = (used / total) * 100

        if percent_used >= threshold_percent:
            return ComponentHealth(
                status=HealthStatus.UNHEALTHY,
                message=f"Disk usage {percent_used:.1f}% exceeds threshold {threshold_percent}%",
                details={
                    "total_gb": round(total / (1024**3), 2),
                    "used_gb": round(used / (1024**3), 2),
                    "free_gb": round(free / (1024**3), 2),
                    "percent_used": round(percent_used, 1),
                },
            )

        return ComponentHealth(
            status=HealthStatus.HEALTHY,
            details={
                "percent_used": round(percent_used, 1),
                "free_gb": round(free / (1024**3), 2),
            },
        )
    return check


# -----------------------------------------------------------------------------
# Usage Example
# -----------------------------------------------------------------------------

"""
from fastapi import FastAPI
from sqlalchemy.ext.asyncio import create_async_engine

app = FastAPI()
engine = create_async_engine("postgresql+asyncpg://...")

# Create health registry
health = HealthRegistry(version="1.0.0")

# Liveness: Only process health - DO NOT check external deps
health.register_liveness("process", ProcessHealthChecker())

# Readiness: All dependencies required for traffic
health.register_readiness("database", DatabaseHealthChecker(engine))
health.register_readiness("redis", RedisHealthChecker(redis_client))
health.register_readiness("disk", DiskSpaceHealthChecker("/data"))

# Startup: One-time initialization
migrations_complete = False

def MigrationChecker():
    def check():
        if migrations_complete:
            return ComponentHealth(status=HealthStatus.HEALTHY)
        return ComponentHealth(
            status=HealthStatus.UNHEALTHY,
            message="Migrations pending",
        )
    return check

health.register_startup("migrations", MigrationChecker())

# Mount endpoints
health.mount_fastapi(app)

# Endpoints created:
# GET /healthz  - Kubernetes liveness probe
# GET /readyz   - Kubernetes readiness probe
# GET /startupz - Kubernetes startup probe
"""
