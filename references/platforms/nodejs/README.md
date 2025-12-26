# Node.js/TypeScript Observability Guide

Comprehensive guide for instrumenting Node.js backend services with OpenTelemetry.

## Quick Start

### Dependencies

```bash
npm install @opentelemetry/api
npm install @opentelemetry/sdk-node
npm install @opentelemetry/auto-instrumentations-node
npm install @opentelemetry/exporter-trace-otlp-grpc
npm install @opentelemetry/exporter-metrics-otlp-grpc
npm install prom-client
npm install pino
```

### Basic Setup

```typescript
// tracing.ts - MUST be imported first
import { NodeSDK } from '@opentelemetry/sdk-node';
import { getNodeAutoInstrumentations } from '@opentelemetry/auto-instrumentations-node';
import { OTLPTraceExporter } from '@opentelemetry/exporter-trace-otlp-grpc';
import { Resource } from '@opentelemetry/resources';
import {
  SEMRESATTRS_SERVICE_NAME,
  SEMRESATTRS_SERVICE_VERSION,
  SEMRESATTRS_DEPLOYMENT_ENVIRONMENT,
} from '@opentelemetry/semantic-conventions';
import { TraceIdRatioBasedSampler, ParentBasedSampler } from '@opentelemetry/sdk-trace-base';

const sdk = new NodeSDK({
  resource: new Resource({
    [SEMRESATTRS_SERVICE_NAME]: 'my-service',
    [SEMRESATTRS_SERVICE_VERSION]: '1.0.0',
    [SEMRESATTRS_DEPLOYMENT_ENVIRONMENT]: process.env.NODE_ENV || 'development',
  }),
  traceExporter: new OTLPTraceExporter({
    url: process.env.OTEL_EXPORTER_OTLP_ENDPOINT || 'http://localhost:4317',
  }),
  sampler: new ParentBasedSampler({
    root: new TraceIdRatioBasedSampler(0.1), // 10% sampling in prod
  }),
  instrumentations: [
    getNodeAutoInstrumentations({
      '@opentelemetry/instrumentation-fs': { enabled: false },
    }),
  ],
});

sdk.start();

process.on('SIGTERM', () => {
  sdk.shutdown()
    .then(() => console.log('Tracing terminated'))
    .catch((error) => console.error('Error terminating tracing', error))
    .finally(() => process.exit(0));
});
```

### Entry Point

```typescript
// index.ts
import './tracing'; // MUST be first import
import express from 'express';
import { metricsMiddleware, metricsEndpoint } from './middleware/metrics';
import { tracingMiddleware } from './middleware/tracing';

const app = express();

app.use(tracingMiddleware);
app.use(metricsMiddleware);

app.get('/metrics', metricsEndpoint);

// Your routes...
```

---

## Express Instrumentation

### Metrics Middleware

```typescript
// middleware/metrics.ts
import { Request, Response, NextFunction } from 'express';
import client, { Registry, Counter, Histogram } from 'prom-client';

const register = new Registry();
client.collectDefaultMetrics({ register });

export const httpRequestsTotal = new Counter({
  name: 'http_requests_total',
  help: 'Total HTTP requests',
  labelNames: ['method', 'route', 'status'],
  registers: [register],
});

export const httpRequestDuration = new Histogram({
  name: 'http_request_duration_seconds',
  help: 'HTTP request duration',
  labelNames: ['method', 'route'],
  buckets: [0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10],
  registers: [register],
});

export const metricsMiddleware = (req: Request, res: Response, next: NextFunction) => {
  const start = Date.now();

  res.on('finish', () => {
    const duration = (Date.now() - start) / 1000;
    const route = req.route?.path || req.path;

    httpRequestsTotal.labels({
      method: req.method,
      route,
      status: res.statusCode.toString(),
    }).inc();

    httpRequestDuration.labels({
      method: req.method,
      route,
    }).observe(duration);
  });

  next();
};

export const metricsEndpoint = async (_req: Request, res: Response) => {
  res.set('Content-Type', register.contentType);
  res.end(await register.metrics());
};
```

### Tracing Middleware

```typescript
// middleware/tracing.ts
import { Request, Response, NextFunction } from 'express';
import { trace, context, SpanStatusCode, propagation } from '@opentelemetry/api';

const tracer = trace.getTracer('http-server');

export const tracingMiddleware = (req: Request, res: Response, next: NextFunction) => {
  // Extract context from incoming headers
  const parentContext = propagation.extract(context.active(), req.headers);

  const span = tracer.startSpan(
    `${req.method} ${req.route?.path || req.path}`,
    {
      attributes: {
        'http.method': req.method,
        'http.url': req.url,
        'http.route': req.route?.path || req.path,
        'http.user_agent': req.get('user-agent'),
      },
    },
    parentContext
  );

  // Store span in request for later access
  (req as any).span = span;

  res.on('finish', () => {
    span.setAttributes({
      'http.status_code': res.statusCode,
    });

    if (res.statusCode >= 500) {
      span.setStatus({ code: SpanStatusCode.ERROR });
    }

    span.end();
  });

  context.with(trace.setSpan(parentContext, span), () => {
    next();
  });
};
```

---

## Database Instrumentation

### Prisma

```typescript
// Auto-instrumentation handles Prisma, but add custom metrics:
import { PrismaClient } from '@prisma/client';
import { Histogram, Gauge } from 'prom-client';

const dbQueryDuration = new Histogram({
  name: 'db_query_duration_seconds',
  help: 'Database query duration',
  labelNames: ['operation', 'model'],
  buckets: [0.001, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1],
});

const dbConnectionsActive = new Gauge({
  name: 'db_connections_active',
  help: 'Active database connections',
});

const prisma = new PrismaClient().$extends({
  query: {
    $allOperations({ operation, model, args, query }) {
      const start = Date.now();
      return query(args).finally(() => {
        const duration = (Date.now() - start) / 1000;
        dbQueryDuration.labels({
          operation,
          model: model || 'unknown',
        }).observe(duration);
      });
    },
  },
});

export default prisma;
```

### TypeORM

```typescript
import { DataSource, EntitySubscriberInterface, InsertEvent, UpdateEvent } from 'typeorm';
import { trace } from '@opentelemetry/api';

const tracer = trace.getTracer('typeorm');

export const dataSource = new DataSource({
  // ... config
  subscribers: [QuerySubscriber],
});

class QuerySubscriber implements EntitySubscriberInterface {
  beforeInsert(event: InsertEvent<any>) {
    const span = tracer.startSpan(`INSERT ${event.metadata.tableName}`);
    span.setAttribute('db.system', 'postgresql');
    span.setAttribute('db.operation', 'INSERT');
    span.setAttribute('db.sql.table', event.metadata.tableName);
    (event as any).__span = span;
  }

  afterInsert(event: InsertEvent<any>) {
    (event as any).__span?.end();
  }

  // Similar for update, delete...
}
```

---

## Structured Logging

### Using Pino

```typescript
// logger.ts
import pino from 'pino';
import { trace, context } from '@opentelemetry/api';

const logger = pino({
  level: process.env.LOG_LEVEL || 'info',
  formatters: {
    level: (label) => ({ level: label }),
  },
  mixin() {
    const span = trace.getSpan(context.active());
    if (span) {
      const spanContext = span.spanContext();
      return {
        trace_id: spanContext.traceId,
        span_id: spanContext.spanId,
      };
    }
    return {};
  },
});

export default logger;

// Usage
import logger from './logger';

function processOrder(orderId: string) {
  logger.info({ orderId, action: 'processing' }, 'Processing order');
}
```

---

## Error Handling

```typescript
// errors.ts
import { trace, SpanStatusCode } from '@opentelemetry/api';
import { Counter } from 'prom-client';
import logger from './logger';

export const errorsTotal = new Counter({
  name: 'errors_total',
  help: 'Total errors',
  labelNames: ['error_type', 'job', 'step'],
});

export class AppError extends Error {
  constructor(
    public type: string,
    message: string,
    public code?: string,
    public retryable: boolean = false
  ) {
    super(message);
    this.name = 'AppError';
  }
}

export function captureError(error: Error, job: string, step: string) {
  const span = trace.getActiveSpan();

  const errorType = error instanceof AppError ? error.type : error.name;

  if (span) {
    span.recordException(error, {
      'error.type': errorType,
      'job.name': job,
      'job.step': step,
      'error.retryable': error instanceof AppError ? error.retryable : false,
    });
    span.setStatus({ code: SpanStatusCode.ERROR, message: error.message });
  }

  logger.error({
    err: error,
    errorType,
    job,
    step,
  }, 'Operation failed');

  errorsTotal.labels({ error_type: errorType, job, step }).inc();
}

// Usage in route handler
app.post('/api/orders', async (req, res, next) => {
  try {
    const order = await createOrder(req.body);
    res.json(order);
  } catch (error) {
    captureError(error as Error, 'checkout', 'create_order');
    next(error);
  }
});
```

---

## Redis Instrumentation

```typescript
// Auto-instrumentation handles ioredis, add custom metrics:
import Redis from 'ioredis';
import { Histogram, Counter } from 'prom-client';

const redis = new Redis(process.env.REDIS_URL);

const redisOperationDuration = new Histogram({
  name: 'redis_operation_duration_seconds',
  help: 'Redis operation duration',
  labelNames: ['operation'],
  buckets: [0.001, 0.005, 0.01, 0.025, 0.05, 0.1],
});

const cacheHits = new Counter({
  name: 'redis_cache_hits_total',
  help: 'Redis cache hits',
  labelNames: ['key_prefix'],
});

const cacheMisses = new Counter({
  name: 'redis_cache_misses_total',
  help: 'Redis cache misses',
  labelNames: ['key_prefix'],
});

export async function cachedGet<T>(key: string): Promise<T | null> {
  const prefix = key.split(':')[0];
  const start = Date.now();

  const value = await redis.get(key);

  redisOperationDuration.labels({ operation: 'get' }).observe((Date.now() - start) / 1000);

  if (value !== null) {
    cacheHits.labels({ key_prefix: prefix }).inc();
    return JSON.parse(value);
  }

  cacheMisses.labels({ key_prefix: prefix }).inc();
  return null;
}

export { redis };
```

---

## Health Checks

```typescript
// health.ts
import { Router, Request, Response } from 'express';
import prisma from './db';
import { redis } from './cache';

const router = Router();
let startupComplete = false;

router.get('/health/live', (_req: Request, res: Response) => {
  res.json({ status: 'ok' });
});

router.get('/health/ready', async (_req: Request, res: Response) => {
  const checks: Record<string, string> = {};

  // Check database
  try {
    await Promise.race([
      prisma.$queryRaw`SELECT 1`,
      new Promise((_, reject) => setTimeout(() => reject(new Error('timeout')), 2000)),
    ]);
    checks.database = 'healthy';
  } catch (error) {
    checks.database = `unhealthy: ${(error as Error).message}`;
  }

  // Check Redis
  try {
    await Promise.race([
      redis.ping(),
      new Promise((_, reject) => setTimeout(() => reject(new Error('timeout')), 2000)),
    ]);
    checks.cache = 'healthy';
  } catch (error) {
    checks.cache = `unhealthy: ${(error as Error).message}`;
  }

  const allHealthy = Object.values(checks).every((v) => v === 'healthy');

  res.status(allHealthy ? 200 : 503).json({
    status: allHealthy ? 'healthy' : 'unhealthy',
    dependencies: checks,
  });
});

router.get('/health/startup', (_req: Request, res: Response) => {
  if (!startupComplete) {
    res.status(503).json({ status: 'starting' });
    return;
  }
  res.json({ status: 'ok' });
});

export function markStartupComplete() {
  startupComplete = true;
}

export default router;
```

---

## BullMQ Background Jobs

```typescript
import { Worker, Queue } from 'bullmq';
import { trace, context, propagation, SpanKind, SpanStatusCode } from '@opentelemetry/api';
import { Histogram, Counter } from 'prom-client';

const tracer = trace.getTracer('bullmq');

const jobDuration = new Histogram({
  name: 'job_duration_seconds',
  help: 'Job processing duration',
  labelNames: ['queue', 'job_name'],
  buckets: [0.1, 0.5, 1, 2.5, 5, 10, 30, 60],
});

const jobFailures = new Counter({
  name: 'job_failures_total',
  help: 'Job failures',
  labelNames: ['queue', 'job_name'],
});

// Producer - inject trace context
export async function enqueueJob(queue: Queue, name: string, data: any) {
  const headers: Record<string, string> = {};
  propagation.inject(context.active(), headers);

  await queue.add(name, {
    ...data,
    __traceHeaders: headers,
  });
}

// Consumer - extract trace context
const worker = new Worker('orders', async (job) => {
  const parentContext = propagation.extract(
    context.active(),
    job.data.__traceHeaders || {}
  );

  return tracer.startActiveSpan(
    `process ${job.name}`,
    { kind: SpanKind.CONSUMER },
    parentContext,
    async (span) => {
      const start = Date.now();
      try {
        await processJob(job);
        span.setStatus({ code: SpanStatusCode.OK });
      } catch (error) {
        span.recordException(error as Error);
        span.setStatus({ code: SpanStatusCode.ERROR });
        jobFailures.labels({ queue: 'orders', job_name: job.name }).inc();
        throw error;
      } finally {
        span.end();
        jobDuration.labels({
          queue: 'orders',
          job_name: job.name,
        }).observe((Date.now() - start) / 1000);
      }
    }
  );
});
```

---

## Anti-Patterns to Avoid

### 1. Memory Leaks with Spans
```typescript
// BAD: Span never ended
const span = tracer.startSpan('operation');
await doSomething();
// Forgot to end span!

// GOOD: Use try/finally
const span = tracer.startSpan('operation');
try {
  await doSomething();
} finally {
  span.end();
}
```

### 2. High Cardinality Labels
```typescript
// BAD: User ID as label
httpRequestsTotal.labels({
  method: req.method,
  route: req.path,  // Full path with IDs!
  userId: req.userId,
}).inc();

// GOOD: Use route template
httpRequestsTotal.labels({
  method: req.method,
  route: req.route?.path || '/unknown',
  status: res.statusCode,
}).inc();
```

### 3. Template Literals in Logs
```typescript
// BAD: Eager string construction
console.log(`Processing order ${orderId} for user ${userId}`);

// GOOD: Structured logging
logger.info({ orderId, userId }, 'Processing order');
```

### 4. Blocking Event Loop
```typescript
// BAD: Synchronous operations
fs.readFileSync(path);
JSON.parse(hugeString); // Can block

// GOOD: Async or chunked
await fs.promises.readFile(path);
```

---

## Full Example

See `templates/nodejs/middleware.ts` for a complete middleware implementation.

## Related

- `../vendors/datadog/nodejs.md` - Datadog-specific setup
- `../vendors/grafana/nodejs.md` - Prometheus/Grafana setup
- `../../patterns/async-patterns.md` - Async best practices
