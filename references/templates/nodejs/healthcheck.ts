/**
 * Health Check utilities for Node.js backend applications.
 *
 * Supports Express, Fastify, and standalone usage with proper liveness,
 * readiness, and startup probe patterns.
 *
 * @example
 * ```typescript
 * import express from 'express';
 * import { HealthRegistry, DatabaseHealthChecker } from './healthcheck';
 *
 * const app = express();
 * const health = new HealthRegistry({ version: '1.0.0' });
 *
 * health.registerReadiness('database', DatabaseHealthChecker(pool));
 * health.mountExpress(app);
 * ```
 */

// -----------------------------------------------------------------------------
// Types
// -----------------------------------------------------------------------------

export enum HealthStatus {
  HEALTHY = 'healthy',
  UNHEALTHY = 'unhealthy',
  DEGRADED = 'degraded',
}

export interface ComponentHealth {
  name: string;
  status: HealthStatus;
  message?: string;
  latencyMs?: number;
  details?: Record<string, unknown>;
}

export interface HealthResponse {
  status: HealthStatus;
  version?: string;
  components: ComponentHealth[];
  timestamp: string;
}

export type HealthChecker = () => Promise<ComponentHealth> | ComponentHealth;

export interface HealthRegistryOptions {
  version?: string;
  timeout?: number; // milliseconds
}

// -----------------------------------------------------------------------------
// Health Registry
// -----------------------------------------------------------------------------

/**
 * Manages health checks for different probes.
 *
 * - Liveness: Process is alive (DO NOT check external dependencies)
 * - Readiness: Service can handle requests (check dependencies)
 * - Startup: Initial setup complete (migrations, warmup)
 */
export class HealthRegistry {
  private readonly version: string;
  private readonly timeout: number;
  private readonly livenessChecks = new Map<string, HealthChecker>();
  private readonly readinessChecks = new Map<string, HealthChecker>();
  private readonly startupChecks = new Map<string, HealthChecker>();

  constructor(options: HealthRegistryOptions = {}) {
    this.version = options.version ?? 'unknown';
    this.timeout = options.timeout ?? 5000;
  }

  /**
   * Register a liveness check.
   *
   * WARNING: Liveness checks should ONLY verify the process is alive.
   * DO NOT check external dependencies - it causes unnecessary pod restarts.
   */
  registerLiveness(name: string, checker: HealthChecker): void {
    this.livenessChecks.set(name, checker);
  }

  /**
   * Register a readiness check.
   *
   * Include database, cache, and critical dependency checks here.
   * Failure removes the pod from the service load balancer.
   */
  registerReadiness(name: string, checker: HealthChecker): void {
    this.readinessChecks.set(name, checker);
  }

  /**
   * Register a startup check.
   *
   * Check that initialization is complete (migrations, cache warmup).
   * Prevents liveness/readiness from running until startup passes.
   */
  registerStartup(name: string, checker: HealthChecker): void {
    this.startupChecks.set(name, checker);
  }

  private async runCheck(name: string, checker: HealthChecker): Promise<ComponentHealth> {
    const start = Date.now();

    try {
      const result = await Promise.race([
        Promise.resolve(checker()),
        new Promise<ComponentHealth>((_, reject) =>
          setTimeout(() => reject(new Error('Health check timeout')), this.timeout)
        ),
      ]);

      return {
        ...result,
        name,
        latencyMs: Date.now() - start,
      };
    } catch (error) {
      return {
        name,
        status: HealthStatus.UNHEALTHY,
        message: error instanceof Error ? error.message : 'Unknown error',
        latencyMs: Date.now() - start,
      };
    }
  }

  private async runChecks(checks: Map<string, HealthChecker>): Promise<HealthResponse> {
    if (checks.size === 0) {
      return {
        status: HealthStatus.HEALTHY,
        version: this.version,
        components: [],
        timestamp: new Date().toISOString(),
      };
    }

    const results = await Promise.all(
      Array.from(checks.entries()).map(([name, checker]) => this.runCheck(name, checker))
    );

    let overallStatus = HealthStatus.HEALTHY;
    for (const result of results) {
      if (result.status === HealthStatus.UNHEALTHY) {
        overallStatus = HealthStatus.UNHEALTHY;
      } else if (result.status === HealthStatus.DEGRADED && overallStatus === HealthStatus.HEALTHY) {
        overallStatus = HealthStatus.DEGRADED;
      }
    }

    return {
      status: overallStatus,
      version: this.version,
      components: results,
      timestamp: new Date().toISOString(),
    };
  }

  async checkLiveness(): Promise<HealthResponse> {
    return this.runChecks(this.livenessChecks);
  }

  async checkReadiness(): Promise<HealthResponse> {
    return this.runChecks(this.readinessChecks);
  }

  async checkStartup(): Promise<HealthResponse> {
    return this.runChecks(this.startupChecks);
  }

  // ---------------------------------------------------------------------------
  // Framework Integration
  // ---------------------------------------------------------------------------

  /**
   * Mount health endpoints on an Express app.
   */
  mountExpress(app: any, prefix = ''): void {
    const handler = (checker: () => Promise<HealthResponse>) => async (req: any, res: any) => {
      const response = await checker();
      const statusCode = response.status === HealthStatus.UNHEALTHY ? 503 : 200;
      res.status(statusCode).json(response);
    };

    app.get(`${prefix}/healthz`, handler(() => this.checkLiveness()));
    app.get(`${prefix}/readyz`, handler(() => this.checkReadiness()));
    app.get(`${prefix}/startupz`, handler(() => this.checkStartup()));
  }

  /**
   * Mount health endpoints on a Fastify app.
   */
  mountFastify(app: any, prefix = ''): void {
    const handler = (checker: () => Promise<HealthResponse>) => async (request: any, reply: any) => {
      const response = await checker();
      const statusCode = response.status === HealthStatus.UNHEALTHY ? 503 : 200;
      reply.status(statusCode).send(response);
    };

    app.get(`${prefix}/healthz`, handler(() => this.checkLiveness()));
    app.get(`${prefix}/readyz`, handler(() => this.checkReadiness()));
    app.get(`${prefix}/startupz`, handler(() => this.checkStartup()));
  }

  /**
   * Mount health endpoints on a Hono app.
   */
  mountHono(app: any, prefix = ''): void {
    const handler = (checker: () => Promise<HealthResponse>) => async (c: any) => {
      const response = await checker();
      const statusCode = response.status === HealthStatus.UNHEALTHY ? 503 : 200;
      return c.json(response, statusCode);
    };

    app.get(`${prefix}/healthz`, handler(() => this.checkLiveness()));
    app.get(`${prefix}/readyz`, handler(() => this.checkReadiness()));
    app.get(`${prefix}/startupz`, handler(() => this.checkStartup()));
  }
}

// -----------------------------------------------------------------------------
// Common Health Checkers
// -----------------------------------------------------------------------------

/**
 * Create a health checker for a database pool (pg, mysql2, etc.)
 *
 * @example
 * ```typescript
 * health.registerReadiness('database', DatabaseHealthChecker(pool));
 * ```
 */
export function DatabaseHealthChecker(pool: { query: (sql: string) => Promise<any> }): HealthChecker {
  return async (): Promise<ComponentHealth> => {
    try {
      await pool.query('SELECT 1');
      return { name: '', status: HealthStatus.HEALTHY };
    } catch (error) {
      return {
        name: '',
        status: HealthStatus.UNHEALTHY,
        message: error instanceof Error ? error.message : 'Database error',
      };
    }
  };
}

/**
 * Create a health checker for Prisma.
 *
 * @example
 * ```typescript
 * health.registerReadiness('database', PrismaHealthChecker(prisma));
 * ```
 */
export function PrismaHealthChecker(prisma: { $queryRaw: (query: any) => Promise<any> }): HealthChecker {
  return async (): Promise<ComponentHealth> => {
    try {
      await prisma.$queryRaw`SELECT 1`;
      return { name: '', status: HealthStatus.HEALTHY };
    } catch (error) {
      return {
        name: '',
        status: HealthStatus.UNHEALTHY,
        message: error instanceof Error ? error.message : 'Database error',
      };
    }
  };
}

/**
 * Create a health checker for Redis (ioredis).
 *
 * @example
 * ```typescript
 * health.registerReadiness('redis', RedisHealthChecker(redis));
 * ```
 */
export function RedisHealthChecker(redis: { ping: () => Promise<string> }): HealthChecker {
  return async (): Promise<ComponentHealth> => {
    try {
      const result = await redis.ping();
      if (result === 'PONG') {
        return { name: '', status: HealthStatus.HEALTHY };
      }
      return {
        name: '',
        status: HealthStatus.UNHEALTHY,
        message: `Unexpected ping response: ${result}`,
      };
    } catch (error) {
      return {
        name: '',
        status: HealthStatus.UNHEALTHY,
        message: error instanceof Error ? error.message : 'Redis error',
      };
    }
  };
}

/**
 * Create a health checker for an HTTP endpoint.
 *
 * @example
 * ```typescript
 * health.registerReadiness('payment-api', HTTPHealthChecker('https://api.stripe.com/health'));
 * ```
 */
export function HTTPHealthChecker(url: string, timeout = 5000): HealthChecker {
  return async (): Promise<ComponentHealth> => {
    try {
      const controller = new AbortController();
      const timeoutId = setTimeout(() => controller.abort(), timeout);

      const response = await fetch(url, { signal: controller.signal });
      clearTimeout(timeoutId);

      if (response.ok) {
        return {
          name: '',
          status: HealthStatus.HEALTHY,
          details: { statusCode: response.status },
        };
      }

      return {
        name: '',
        status: HealthStatus.UNHEALTHY,
        message: `Unhealthy status: ${response.status}`,
        details: { statusCode: response.status },
      };
    } catch (error) {
      return {
        name: '',
        status: HealthStatus.UNHEALTHY,
        message: error instanceof Error ? error.message : 'HTTP error',
      };
    }
  };
}

/**
 * Create a basic liveness check.
 *
 * This should ALWAYS return healthy unless the process is deadlocked.
 * DO NOT add external dependency checks to liveness.
 */
export function ProcessHealthChecker(): HealthChecker {
  return (): ComponentHealth => ({
    name: '',
    status: HealthStatus.HEALTHY,
  });
}

/**
 * Create a memory usage health checker.
 *
 * @example
 * ```typescript
 * health.registerReadiness('memory', MemoryHealthChecker(0.9)); // 90% threshold
 * ```
 */
export function MemoryHealthChecker(thresholdRatio = 0.9): HealthChecker {
  return (): ComponentHealth => {
    const used = process.memoryUsage();
    const heapUsedRatio = used.heapUsed / used.heapTotal;

    if (heapUsedRatio >= thresholdRatio) {
      return {
        name: '',
        status: HealthStatus.UNHEALTHY,
        message: `Heap usage ${(heapUsedRatio * 100).toFixed(1)}% exceeds threshold`,
        details: {
          heapUsedMB: Math.round(used.heapUsed / 1024 / 1024),
          heapTotalMB: Math.round(used.heapTotal / 1024 / 1024),
          heapUsedRatio: heapUsedRatio.toFixed(3),
        },
      };
    }

    return {
      name: '',
      status: HealthStatus.HEALTHY,
      details: {
        heapUsedMB: Math.round(used.heapUsed / 1024 / 1024),
        heapUsedRatio: heapUsedRatio.toFixed(3),
      },
    };
  };
}

// -----------------------------------------------------------------------------
// Usage Example
// -----------------------------------------------------------------------------

/*
import express from 'express';
import { Pool } from 'pg';
import Redis from 'ioredis';

const app = express();
const pool = new Pool({ connectionString: process.env.DATABASE_URL });
const redis = new Redis(process.env.REDIS_URL);

// Create health registry
const health = new HealthRegistry({ version: '1.0.0' });

// Liveness: Only process health - DO NOT check external deps
health.registerLiveness('process', ProcessHealthChecker());

// Readiness: All dependencies required for traffic
health.registerReadiness('database', DatabaseHealthChecker(pool));
health.registerReadiness('redis', RedisHealthChecker(redis));
health.registerReadiness('memory', MemoryHealthChecker(0.9));

// Startup: One-time initialization
let migrationsComplete = false;

health.registerStartup('migrations', () => {
  if (migrationsComplete) {
    return { name: '', status: HealthStatus.HEALTHY };
  }
  return {
    name: '',
    status: HealthStatus.UNHEALTHY,
    message: 'Migrations pending',
  };
});

// Mount endpoints
health.mountExpress(app);

// Endpoints created:
// GET /healthz  - Kubernetes liveness probe
// GET /readyz   - Kubernetes readiness probe
// GET /startupz - Kubernetes startup probe

app.listen(3000);
*/
