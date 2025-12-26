/**
 * Database observability utilities for Node.js.
 *
 * Usage with Prisma:
 *
 * import { PrismaClient } from '@prisma/client';
 * import { instrumentPrisma, TracedPrismaClient } from './database';
 *
 * const prisma = new PrismaClient();
 * instrumentPrisma(prisma, { serviceName: 'my-service' });
 *
 * // Or use traced wrapper
 * const tracedPrisma = new TracedPrismaClient(prisma, 'my-service');
 */

import { trace, SpanKind, SpanStatusCode, context } from '@opentelemetry/api';
import { SemanticAttributes } from '@opentelemetry/semantic-conventions';
import { Counter, Histogram, Gauge, Registry, register } from 'prom-client';
import pino from 'pino';

const logger = pino();

// -----------------------------------------------------------------------------
// Types
// -----------------------------------------------------------------------------

interface DatabaseConfig {
  serviceName: string;
  databaseName?: string;
  databaseSystem?: string;
  slowQueryThreshold?: number;
  recordStatement?: boolean;
  registry?: Registry;
}

// -----------------------------------------------------------------------------
// Metrics
// -----------------------------------------------------------------------------

let dbQueryDuration: Histogram<string> | null = null;
let dbQueriesTotal: Counter<string> | null = null;
let dbPoolConnections: Gauge<string> | null = null;
let dbSlowQueriesTotal: Counter<string> | null = null;

function initDbMetrics(registry: Registry) {
  if (dbQueryDuration) return;

  dbQueryDuration = new Histogram({
    name: 'db_query_duration_seconds',
    help: 'Database query duration in seconds',
    labelNames: ['database', 'operation', 'status'],
    buckets: [0.001, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5],
    registers: [registry],
  });

  dbQueriesTotal = new Counter({
    name: 'db_queries_total',
    help: 'Total database queries',
    labelNames: ['database', 'operation', 'status'],
    registers: [registry],
  });

  dbPoolConnections = new Gauge({
    name: 'db_pool_connections',
    help: 'Database connection pool statistics',
    labelNames: ['database', 'state'],
    registers: [registry],
  });

  dbSlowQueriesTotal = new Counter({
    name: 'db_slow_queries_total',
    help: 'Total slow database queries',
    labelNames: ['database'],
    registers: [registry],
  });
}

// -----------------------------------------------------------------------------
// Prisma Instrumentation
// -----------------------------------------------------------------------------

interface PrismaConfig extends DatabaseConfig {
  logQueries?: boolean;
}

export function instrumentPrisma(prisma: any, config: PrismaConfig): void {
  const tracer = trace.getTracer(config.serviceName);
  const dbName = config.databaseName || 'prisma';
  const dbSystem = config.databaseSystem || 'postgresql';
  const slowQueryThreshold = config.slowQueryThreshold || 100; // ms
  const registry = config.registry || register;

  initDbMetrics(registry);

  // Middleware for query tracing
  prisma.$use(async (params: any, next: any) => {
    const operation = `${params.model}.${params.action}`;
    const spanName = `db.${operation}`;

    return tracer.startActiveSpan(
      spanName,
      {
        kind: SpanKind.CLIENT,
        attributes: {
          [SemanticAttributes.DB_SYSTEM]: dbSystem,
          [SemanticAttributes.DB_NAME]: dbName,
          [SemanticAttributes.DB_OPERATION]: params.action,
          'db.model': params.model || 'unknown',
        },
      },
      async (span) => {
        const startTime = Date.now();

        try {
          const result = await next(params);
          const duration = Date.now() - startTime;

          // Record metrics
          dbQueryDuration!.labels(dbName, params.action, 'success').observe(duration / 1000);
          dbQueriesTotal!.labels(dbName, params.action, 'success').inc();

          // Check for slow query
          if (duration > slowQueryThreshold) {
            dbSlowQueriesTotal!.labels(dbName).inc();
            span.setAttribute('db.slow_query', true);
            span.addEvent('slow_query', {
              threshold_ms: slowQueryThreshold,
              duration_ms: duration,
            });
            logger.warn({
              operation,
              duration_ms: duration,
              threshold_ms: slowQueryThreshold,
              database: dbName,
            }, 'Slow database query');
          }

          span.setAttribute('db.duration_ms', duration);

          // Record result count if array
          if (Array.isArray(result)) {
            span.setAttribute('db.rows_returned', result.length);
          }

          return result;
        } catch (error) {
          const duration = Date.now() - startTime;

          // Record error metrics
          dbQueryDuration!.labels(dbName, params.action, 'error').observe(duration / 1000);
          dbQueriesTotal!.labels(dbName, params.action, 'error').inc();

          // Record error in span
          span.recordException(error as Error);
          span.setStatus({ code: SpanStatusCode.ERROR, message: (error as Error).message });

          throw error;
        } finally {
          span.end();
        }
      }
    );
  });

  // Log queries if enabled
  if (config.logQueries) {
    prisma.$on('query', (e: any) => {
      logger.debug({
        query: e.query,
        params: e.params,
        duration: e.duration,
      }, 'Prisma query');
    });
  }
}

// -----------------------------------------------------------------------------
// Traced Prisma Wrapper
// -----------------------------------------------------------------------------

export class TracedPrismaClient<T extends { $transaction: any }> {
  private readonly prisma: T;
  private readonly tracer: any;
  private readonly dbName: string;

  constructor(prisma: T, serviceName: string, databaseName = 'prisma') {
    this.prisma = prisma;
    this.tracer = trace.getTracer(serviceName);
    this.dbName = databaseName;
  }

  /**
   * Execute a traced transaction.
   */
  async transaction<R>(
    fn: (prisma: T) => Promise<R>,
    options?: { maxWait?: number; timeout?: number }
  ): Promise<R> {
    return this.tracer.startActiveSpan(
      'db.transaction',
      { kind: SpanKind.CLIENT },
      async (span: any) => {
        const startTime = Date.now();
        let queryCount = 0;

        try {
          const result = await this.prisma.$transaction(
            async (tx: T) => {
              // Count queries (approximation via proxy if needed)
              return fn(tx);
            },
            options
          );

          const duration = Date.now() - startTime;
          span.setAttribute('db.transaction_duration_ms', duration);
          span.setAttribute('db.transaction_result', 'commit');

          return result;
        } catch (error) {
          span.setAttribute('db.transaction_result', 'rollback');
          span.recordException(error as Error);
          span.setStatus({ code: SpanStatusCode.ERROR, message: (error as Error).message });
          throw error;
        } finally {
          span.end();
        }
      }
    );
  }
}

// -----------------------------------------------------------------------------
// Generic SQL Client Instrumentation
// -----------------------------------------------------------------------------

interface SqlClientConfig extends DatabaseConfig {
  client: any;
}

/**
 * Generic SQL query wrapper with tracing.
 */
export function createTracedQuery(config: SqlClientConfig) {
  const tracer = trace.getTracer(config.serviceName);
  const dbName = config.databaseName || 'database';
  const dbSystem = config.databaseSystem || 'unknown';
  const slowQueryThreshold = config.slowQueryThreshold || 100;
  const registry = config.registry || register;

  initDbMetrics(registry);

  return async function tracedQuery<T>(
    query: string,
    params?: any[],
    operationName?: string
  ): Promise<T> {
    const operation = operationName || detectOperation(query);
    const spanName = `db.${operation.toLowerCase()}`;

    return tracer.startActiveSpan(
      spanName,
      {
        kind: SpanKind.CLIENT,
        attributes: {
          [SemanticAttributes.DB_SYSTEM]: dbSystem,
          [SemanticAttributes.DB_NAME]: dbName,
          [SemanticAttributes.DB_OPERATION]: operation,
        },
      },
      async (span) => {
        // Optionally record statement
        if (config.recordStatement) {
          span.setAttribute(SemanticAttributes.DB_STATEMENT, sanitizeQuery(query));
        }

        const startTime = Date.now();

        try {
          const result = await config.client.query(query, params);
          const duration = Date.now() - startTime;

          // Record metrics
          dbQueryDuration!.labels(dbName, operation, 'success').observe(duration / 1000);
          dbQueriesTotal!.labels(dbName, operation, 'success').inc();

          // Check for slow query
          if (duration > slowQueryThreshold) {
            dbSlowQueriesTotal!.labels(dbName).inc();
            span.setAttribute('db.slow_query', true);
          }

          span.setAttribute('db.duration_ms', duration);

          // Record row count if available
          if (result.rowCount !== undefined) {
            span.setAttribute('db.rows_affected', result.rowCount);
          }

          return result;
        } catch (error) {
          const duration = Date.now() - startTime;

          dbQueryDuration!.labels(dbName, operation, 'error').observe(duration / 1000);
          dbQueriesTotal!.labels(dbName, operation, 'error').inc();

          span.recordException(error as Error);
          span.setStatus({ code: SpanStatusCode.ERROR, message: (error as Error).message });

          throw error;
        } finally {
          span.end();
        }
      }
    );
  };
}

// -----------------------------------------------------------------------------
// Connection Pool Monitoring
// -----------------------------------------------------------------------------

interface PoolConfig {
  pool: any;
  databaseName: string;
  pollInterval?: number;
  registry?: Registry;
}

export function monitorConnectionPool(config: PoolConfig): () => void {
  const registry = config.registry || register;
  const pollInterval = config.pollInterval || 15000;

  initDbMetrics(registry);

  const intervalId = setInterval(() => {
    const pool = config.pool;

    // Different pool libraries have different properties
    // Adjust based on your pool library (pg, mysql2, etc.)

    if (pool.totalCount !== undefined) {
      dbPoolConnections!.labels(config.databaseName, 'total').set(pool.totalCount);
    }
    if (pool.idleCount !== undefined) {
      dbPoolConnections!.labels(config.databaseName, 'idle').set(pool.idleCount);
    }
    if (pool.waitingCount !== undefined) {
      dbPoolConnections!.labels(config.databaseName, 'waiting').set(pool.waitingCount);
    }
  }, pollInterval);

  // Return cleanup function
  return () => clearInterval(intervalId);
}

// -----------------------------------------------------------------------------
// Database Health Check
// -----------------------------------------------------------------------------

interface DbHealthConfig {
  name: string;
  query?: string;
  timeout?: number;
}

export function createDbHealthCheck(client: any, config: DbHealthConfig) {
  const query = config.query || 'SELECT 1';
  const timeout = config.timeout || 5000;

  return async (): Promise<{ status: string; latency_ms?: number; error?: string }> => {
    const startTime = Date.now();

    try {
      await Promise.race([
        client.query(query),
        new Promise((_, reject) =>
          setTimeout(() => reject(new Error('Health check timeout')), timeout)
        ),
      ]);

      return {
        status: 'healthy',
        latency_ms: Date.now() - startTime,
      };
    } catch (error) {
      return {
        status: 'unhealthy',
        error: (error as Error).message,
      };
    }
  };
}

// -----------------------------------------------------------------------------
// Helper Functions
// -----------------------------------------------------------------------------

const OPERATION_PATTERN = /^\s*(SELECT|INSERT|UPDATE|DELETE|CREATE|DROP|ALTER|TRUNCATE)/i;

function detectOperation(query: string): string {
  const match = query.match(OPERATION_PATTERN);
  if (match) {
    return match[1].toUpperCase();
  }
  return 'UNKNOWN';
}

function sanitizeQuery(query: string): string {
  // Remove excessive whitespace
  query = query.replace(/\s+/g, ' ').trim();
  // Truncate long queries
  if (query.length > 500) {
    query = query.slice(0, 500) + '...';
  }
  return query;
}

// -----------------------------------------------------------------------------
// Redis Client Instrumentation
// -----------------------------------------------------------------------------

interface RedisConfig extends DatabaseConfig {
  client: any;
}

export function instrumentRedis(config: RedisConfig): void {
  const tracer = trace.getTracer(config.serviceName);
  const dbName = config.databaseName || 'redis';
  const registry = config.registry || register;

  // Redis-specific metrics
  const redisCommandDuration = new Histogram({
    name: 'redis_command_duration_seconds',
    help: 'Redis command duration in seconds',
    labelNames: ['command', 'status'],
    buckets: [0.0001, 0.0005, 0.001, 0.005, 0.01, 0.05, 0.1, 0.5],
    registers: [registry],
  });

  const redisCommandsTotal = new Counter({
    name: 'redis_commands_total',
    help: 'Total Redis commands',
    labelNames: ['command', 'status'],
    registers: [registry],
  });

  // Wrap command execution
  const originalSendCommand = config.client.sendCommand?.bind(config.client);
  if (originalSendCommand) {
    config.client.sendCommand = async function (args: string[]) {
      const command = args[0]?.toUpperCase() || 'UNKNOWN';
      const spanName = `redis.${command.toLowerCase()}`;

      return tracer.startActiveSpan(
        spanName,
        {
          kind: SpanKind.CLIENT,
          attributes: {
            [SemanticAttributes.DB_SYSTEM]: 'redis',
            [SemanticAttributes.DB_NAME]: dbName,
            [SemanticAttributes.DB_OPERATION]: command,
          },
        },
        async (span) => {
          const startTime = Date.now();

          try {
            const result = await originalSendCommand(args);
            const duration = (Date.now() - startTime) / 1000;

            redisCommandDuration.labels(command, 'success').observe(duration);
            redisCommandsTotal.labels(command, 'success').inc();

            span.setAttribute('db.duration_ms', duration * 1000);
            return result;
          } catch (error) {
            const duration = (Date.now() - startTime) / 1000;

            redisCommandDuration.labels(command, 'error').observe(duration);
            redisCommandsTotal.labels(command, 'error').inc();

            span.recordException(error as Error);
            span.setStatus({ code: SpanStatusCode.ERROR, message: (error as Error).message });

            throw error;
          } finally {
            span.end();
          }
        }
      );
    };
  }
}
