/**
 * Observability middleware for Express/Node.js.
 *
 * Usage:
 *
 * import express from 'express';
 * import {
 *   requestIdMiddleware,
 *   tracingMiddleware,
 *   metricsMiddleware,
 *   loggingMiddleware,
 *   errorHandlerMiddleware,
 * } from './middleware';
 *
 * const app = express();
 * app.use(requestIdMiddleware());
 * app.use(tracingMiddleware({ serviceName: 'my-service' }));
 * app.use(metricsMiddleware({ serviceName: 'my-service' }));
 * app.use(loggingMiddleware());
 * // ... routes
 * app.use(errorHandlerMiddleware());
 */

import { Request, Response, NextFunction, RequestHandler, ErrorRequestHandler } from 'express';
import { v4 as uuidv4 } from 'uuid';
import { trace, SpanKind, SpanStatusCode, propagation, context } from '@opentelemetry/api';
import { SemanticAttributes } from '@opentelemetry/semantic-conventions';
import { Counter, Histogram, Gauge, Registry, register } from 'prom-client';
import pino from 'pino';

// -----------------------------------------------------------------------------
// Types
// -----------------------------------------------------------------------------

declare global {
  namespace Express {
    interface Request {
      requestId: string;
      startTime: number;
    }
  }
}

interface MiddlewareConfig {
  serviceName: string;
  skipPaths?: Set<string>;
}

// -----------------------------------------------------------------------------
// Request ID Middleware
// -----------------------------------------------------------------------------

const REQUEST_ID_HEADER = 'X-Request-ID';
const TRACE_ID_HEADER = 'X-Trace-ID';

export function requestIdMiddleware(): RequestHandler {
  return (req: Request, res: Response, next: NextFunction) => {
    // Extract or generate request ID
    const requestId = (req.headers[REQUEST_ID_HEADER.toLowerCase()] as string) || uuidv4();

    // Attach to request
    req.requestId = requestId;
    req.startTime = Date.now();

    // Add to response headers
    res.setHeader(REQUEST_ID_HEADER, requestId);

    next();
  };
}

// -----------------------------------------------------------------------------
// Tracing Middleware
// -----------------------------------------------------------------------------

interface TracingConfig extends MiddlewareConfig {
  recordRequestId?: boolean;
  recordUserAgent?: boolean;
}

export function tracingMiddleware(config: TracingConfig): RequestHandler {
  const tracer = trace.getTracer(config.serviceName);
  const skipPaths = config.skipPaths || new Set(['/health', '/ready', '/metrics']);

  return (req: Request, res: Response, next: NextFunction) => {
    // Skip configured paths
    if (skipPaths.has(req.path)) {
      return next();
    }

    // Extract trace context from incoming request
    const ctx = propagation.extract(context.active(), req.headers);

    // Start span
    const spanName = `${req.method} ${getRoutePattern(req)}`;
    const span = tracer.startSpan(
      spanName,
      {
        kind: SpanKind.SERVER,
        attributes: {
          [SemanticAttributes.HTTP_METHOD]: req.method,
          [SemanticAttributes.HTTP_URL]: req.url,
          [SemanticAttributes.HTTP_SCHEME]: req.protocol,
          [SemanticAttributes.NET_HOST_NAME]: req.hostname,
          [SemanticAttributes.HTTP_ROUTE]: getRoutePattern(req),
        },
      },
      ctx
    );

    // Add optional attributes
    if (config.recordRequestId !== false && req.requestId) {
      span.setAttribute('request.id', req.requestId);
    }

    if (config.recordUserAgent !== false) {
      span.setAttribute(SemanticAttributes.HTTP_USER_AGENT, req.get('user-agent') || '');
    }

    // Add trace ID to response
    const traceId = span.spanContext().traceId;
    res.setHeader(TRACE_ID_HEADER, traceId);

    // Capture response
    const originalEnd = res.end;
    res.end = function (this: Response, ...args: any[]): Response {
      // Record response attributes
      span.setAttribute(SemanticAttributes.HTTP_STATUS_CODE, res.statusCode);

      // Set span status
      if (res.statusCode >= 400) {
        span.setStatus({ code: SpanStatusCode.ERROR });
      }

      span.end();
      return originalEnd.apply(this, args);
    };

    // Run in trace context
    context.with(trace.setSpan(ctx, span), () => {
      next();
    });
  };
}

// -----------------------------------------------------------------------------
// Metrics Middleware
// -----------------------------------------------------------------------------

interface MetricsConfig extends MiddlewareConfig {
  buckets?: number[];
  registry?: Registry;
}

// Metrics instances (singleton pattern)
let requestDuration: Histogram<string> | null = null;
let requestTotal: Counter<string> | null = null;
let requestsInFlight: Gauge<string> | null = null;
let responseSize: Histogram<string> | null = null;

function initMetrics(registry: Registry, buckets: number[]) {
  if (requestDuration) return;

  requestDuration = new Histogram({
    name: 'http_request_duration_seconds',
    help: 'HTTP request duration in seconds',
    labelNames: ['method', 'route', 'status_code'],
    buckets,
    registers: [registry],
  });

  requestTotal = new Counter({
    name: 'http_requests_total',
    help: 'Total HTTP requests',
    labelNames: ['method', 'route', 'status_code'],
    registers: [registry],
  });

  requestsInFlight = new Gauge({
    name: 'http_requests_in_flight',
    help: 'Current number of HTTP requests being processed',
    registers: [registry],
  });

  responseSize = new Histogram({
    name: 'http_response_size_bytes',
    help: 'HTTP response size in bytes',
    labelNames: ['method', 'route'],
    buckets: [100, 1000, 10000, 100000, 1000000],
    registers: [registry],
  });
}

export function metricsMiddleware(config: MetricsConfig): RequestHandler {
  const skipPaths = config.skipPaths || new Set(['/health', '/ready', '/metrics']);
  const buckets = config.buckets || [0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10];
  const registry = config.registry || register;

  initMetrics(registry, buckets);

  return (req: Request, res: Response, next: NextFunction) => {
    // Skip configured paths
    if (skipPaths.has(req.path)) {
      return next();
    }

    requestsInFlight!.inc();
    const startTime = Date.now();

    // Capture response
    const originalEnd = res.end;
    res.end = function (this: Response, ...args: any[]): Response {
      const duration = (Date.now() - startTime) / 1000;
      const route = getRoutePattern(req);
      const statusCode = statusCodeLabel(res.statusCode);

      requestDuration!.labels(req.method, route, statusCode).observe(duration);
      requestTotal!.labels(req.method, route, statusCode).inc();
      requestsInFlight!.dec();

      // Record response size
      const contentLength = res.get('content-length');
      if (contentLength) {
        responseSize!.labels(req.method, route).observe(parseInt(contentLength, 10));
      }

      return originalEnd.apply(this, args);
    };

    next();
  };
}

// -----------------------------------------------------------------------------
// Logging Middleware
// -----------------------------------------------------------------------------

interface LoggingConfig {
  logger?: pino.Logger;
  skipPaths?: Set<string>;
  slowRequestThreshold?: number;
}

export function loggingMiddleware(config: LoggingConfig = {}): RequestHandler {
  const logger = config.logger || pino();
  const skipPaths = config.skipPaths || new Set(['/health', '/ready']);
  const slowRequestThreshold = config.slowRequestThreshold || 1000;

  return (req: Request, res: Response, next: NextFunction) => {
    // Skip configured paths
    if (skipPaths.has(req.path)) {
      return next();
    }

    const startTime = Date.now();

    // Get trace context
    const span = trace.getSpan(context.active());
    const spanContext = span?.spanContext();
    const traceId = spanContext?.traceId || '';
    const spanId = spanContext?.spanId || '';

    // Capture response
    const originalEnd = res.end;
    res.end = function (this: Response, ...args: any[]): Response {
      const duration = Date.now() - startTime;

      const logData = {
        method: req.method,
        path: req.path,
        status: res.statusCode,
        duration_ms: duration,
        trace_id: traceId,
        span_id: spanId,
        request_id: req.requestId,
      };

      // Log level based on status and duration
      if (res.statusCode >= 500) {
        logger.error(logData, 'HTTP request completed with server error');
      } else if (res.statusCode >= 400) {
        logger.warn(logData, 'HTTP request completed with client error');
      } else if (duration > slowRequestThreshold) {
        logger.warn(logData, 'HTTP request completed (slow)');
      } else {
        logger.info(logData, 'HTTP request completed');
      }

      return originalEnd.apply(this, args);
    };

    next();
  };
}

// -----------------------------------------------------------------------------
// Error Handler Middleware
// -----------------------------------------------------------------------------

interface ErrorHandlerConfig {
  logger?: pino.Logger;
  includeStackTrace?: boolean;
}

export function errorHandlerMiddleware(config: ErrorHandlerConfig = {}): ErrorRequestHandler {
  const logger = config.logger || pino();
  const includeStackTrace = config.includeStackTrace || false;

  return (err: Error, req: Request, res: Response, _next: NextFunction) => {
    // Record error in current span
    const span = trace.getSpan(context.active());
    if (span) {
      span.recordException(err);
      span.setStatus({ code: SpanStatusCode.ERROR, message: err.message });
    }

    // Log the error
    logger.error(
      {
        error: err.message,
        error_type: err.name,
        stack: includeStackTrace ? err.stack : undefined,
        request_id: req.requestId,
        path: req.path,
        trace_id: span?.spanContext().traceId,
      },
      'Unhandled error'
    );

    // Send error response
    const statusCode = (err as any).statusCode || 500;
    res.status(statusCode).json({
      error: statusCode >= 500 ? 'Internal Server Error' : err.message,
      trace_id: span?.spanContext().traceId,
      request_id: req.requestId,
    });
  };
}

// -----------------------------------------------------------------------------
// Timeout Middleware
// -----------------------------------------------------------------------------

interface TimeoutConfig {
  timeout: number;
  skipPaths?: Set<string>;
}

export function timeoutMiddleware(config: TimeoutConfig): RequestHandler {
  const skipPaths = config.skipPaths || new Set();

  return (req: Request, res: Response, next: NextFunction) => {
    // Skip configured paths
    if (skipPaths.has(req.path)) {
      return next();
    }

    const timeoutId = setTimeout(() => {
      if (!res.headersSent) {
        const span = trace.getSpan(context.active());
        if (span) {
          span.setStatus({ code: SpanStatusCode.ERROR, message: 'Request timeout' });
          span.setAttribute('timeout_ms', config.timeout);
        }

        res.status(504).json({
          error: 'Request Timeout',
          timeout_ms: config.timeout,
          request_id: req.requestId,
        });
      }
    }, config.timeout);

    // Clear timeout when response finishes
    res.on('finish', () => clearTimeout(timeoutId));
    res.on('close', () => clearTimeout(timeoutId));

    next();
  };
}

// -----------------------------------------------------------------------------
// Health Check Endpoints
// -----------------------------------------------------------------------------

interface HealthCheckConfig {
  checks?: Record<string, () => Promise<{ status: string; [key: string]: any }>>;
}

export function healthCheckHandler(config: HealthCheckConfig = {}): RequestHandler {
  return async (_req: Request, res: Response) => {
    const results: Record<string, any> = {};
    let healthy = true;

    for (const [name, check] of Object.entries(config.checks || {})) {
      try {
        results[name] = await check();
        if (results[name].status !== 'healthy') {
          healthy = false;
        }
      } catch (error) {
        healthy = false;
        results[name] = {
          status: 'unhealthy',
          error: (error as Error).message,
        };
      }
    }

    res.status(healthy ? 200 : 503).json({
      status: healthy ? 'healthy' : 'unhealthy',
      checks: results,
      timestamp: new Date().toISOString(),
    });
  };
}

export function readinessHandler(): RequestHandler {
  return (_req: Request, res: Response) => {
    res.status(200).json({ status: 'ready' });
  };
}

export function livenessHandler(): RequestHandler {
  return (_req: Request, res: Response) => {
    res.status(200).json({ status: 'alive' });
  };
}

// -----------------------------------------------------------------------------
// Helper Functions
// -----------------------------------------------------------------------------

function getRoutePattern(req: Request): string {
  // Try to get the matched route pattern
  if (req.route?.path) {
    return req.baseUrl + req.route.path;
  }
  return req.path;
}

function statusCodeLabel(status: number): string {
  if (status >= 200 && status < 300) return '2xx';
  if (status >= 300 && status < 400) return '3xx';
  if (status >= 400 && status < 500) return '4xx';
  if (status >= 500) return '5xx';
  return 'unknown';
}

// -----------------------------------------------------------------------------
// Decorators for Functions
// -----------------------------------------------------------------------------

/**
 * Decorator to trace a function execution.
 *
 * Usage:
 *   const processOrder = traced('process.order', async (orderId: string) => {
 *     // ...
 *   });
 */
export function traced<T extends (...args: any[]) => Promise<any>>(
  name: string,
  fn: T,
  attributes?: Record<string, string>
): T {
  const tracer = trace.getTracer('default');

  return (async (...args: Parameters<T>): Promise<ReturnType<T>> => {
    return tracer.startActiveSpan(name, { attributes }, async (span) => {
      try {
        const result = await fn(...args);
        return result;
      } catch (error) {
        span.recordException(error as Error);
        span.setStatus({ code: SpanStatusCode.ERROR, message: (error as Error).message });
        throw error;
      } finally {
        span.end();
      }
    });
  }) as T;
}

/**
 * Decorator to measure function duration.
 */
export function metered<T extends (...args: any[]) => Promise<any>>(
  name: string,
  fn: T,
  registry: Registry = register
): T {
  const histogram = new Histogram({
    name: `${name}_duration_seconds`,
    help: `Duration of ${name}`,
    labelNames: ['status'],
    registers: [registry],
  });

  const counter = new Counter({
    name: `${name}_total`,
    help: `Total calls to ${name}`,
    labelNames: ['status'],
    registers: [registry],
  });

  return (async (...args: Parameters<T>): Promise<ReturnType<T>> => {
    const start = Date.now();
    let status = 'success';

    try {
      const result = await fn(...args);
      return result;
    } catch (error) {
      status = 'error';
      throw error;
    } finally {
      const duration = (Date.now() - start) / 1000;
      histogram.labels(status).observe(duration);
      counter.labels(status).inc();
    }
  }) as T;
}
