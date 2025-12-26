using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Diagnostics.Metrics;
using System.Threading.Tasks;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using OpenTelemetry;
using OpenTelemetry.Context.Propagation;
using OpenTelemetry.Trace;

namespace Observability.Middleware;

/// <summary>
/// Observability middleware components for ASP.NET Core applications.
///
/// Usage in Program.cs:
/// <code>
/// var builder = WebApplication.CreateBuilder(args);
/// builder.Services.AddObservability("my-service");
///
/// var app = builder.Build();
/// app.UseRequestId();
/// app.UseTracing();
/// app.UseMetrics();
/// app.UseRequestLogging();
/// </code>
/// </summary>

// -----------------------------------------------------------------------------
// Service Registration
// -----------------------------------------------------------------------------

public static class ServiceCollectionExtensions
{
    public static IServiceCollection AddObservability(
        this IServiceCollection services,
        string serviceName,
        Action<ObservabilityOptions>? configure = null)
    {
        var options = new ObservabilityOptions { ServiceName = serviceName };
        configure?.Invoke(options);

        services.AddSingleton(options);
        services.AddSingleton<ObservabilityMetrics>();

        return services;
    }
}

public class ObservabilityOptions
{
    public string ServiceName { get; set; } = "unknown";
    public HashSet<string> SkipPaths { get; set; } = new() { "/health", "/ready", "/metrics" };
    public TimeSpan SlowRequestThreshold { get; set; } = TimeSpan.FromSeconds(1);
}

// -----------------------------------------------------------------------------
// Metrics
// -----------------------------------------------------------------------------

public class ObservabilityMetrics
{
    private readonly Meter _meter;

    public Counter<long> RequestsTotal { get; }
    public Histogram<double> RequestDuration { get; }
    public UpDownCounter<long> RequestsInFlight { get; }
    public Histogram<double> ResponseSize { get; }

    public ObservabilityMetrics(ObservabilityOptions options)
    {
        _meter = new Meter(options.ServiceName, "1.0.0");

        RequestsTotal = _meter.CreateCounter<long>(
            "http_requests_total",
            description: "Total HTTP requests");

        RequestDuration = _meter.CreateHistogram<double>(
            "http_request_duration_seconds",
            unit: "s",
            description: "HTTP request duration in seconds");

        RequestsInFlight = _meter.CreateUpDownCounter<long>(
            "http_requests_in_flight",
            description: "Current number of HTTP requests being processed");

        ResponseSize = _meter.CreateHistogram<double>(
            "http_response_size_bytes",
            unit: "By",
            description: "HTTP response size in bytes");
    }
}

// -----------------------------------------------------------------------------
// Constants
// -----------------------------------------------------------------------------

public static class ObservabilityConstants
{
    public const string RequestIdHeader = "X-Request-ID";
    public const string TraceIdHeader = "X-Trace-ID";
    public const string RequestIdKey = "RequestId";
    public const string StartTimeKey = "StartTime";
}

// -----------------------------------------------------------------------------
// Request ID Middleware
// -----------------------------------------------------------------------------

public class RequestIdMiddleware
{
    private readonly RequestDelegate _next;

    public RequestIdMiddleware(RequestDelegate next)
    {
        _next = next;
    }

    public async Task InvokeAsync(HttpContext context)
    {
        // Extract or generate request ID
        var requestId = context.Request.Headers[ObservabilityConstants.RequestIdHeader].FirstOrDefault()
            ?? Guid.NewGuid().ToString();

        // Store in items and response
        context.Items[ObservabilityConstants.RequestIdKey] = requestId;
        context.Items[ObservabilityConstants.StartTimeKey] = Stopwatch.GetTimestamp();
        context.Response.Headers[ObservabilityConstants.RequestIdHeader] = requestId;

        await _next(context);
    }
}

public static class RequestIdMiddlewareExtensions
{
    public static IApplicationBuilder UseRequestId(this IApplicationBuilder builder)
    {
        return builder.UseMiddleware<RequestIdMiddleware>();
    }
}

// -----------------------------------------------------------------------------
// Tracing Middleware
// -----------------------------------------------------------------------------

public class TracingMiddleware
{
    private readonly RequestDelegate _next;
    private readonly ObservabilityOptions _options;
    private readonly ActivitySource _activitySource;
    private readonly TextMapPropagator _propagator;

    public TracingMiddleware(RequestDelegate next, ObservabilityOptions options)
    {
        _next = next;
        _options = options;
        _activitySource = new ActivitySource(options.ServiceName);
        _propagator = Propagators.DefaultTextMapPropagator;
    }

    public async Task InvokeAsync(HttpContext context)
    {
        // Skip configured paths
        if (_options.SkipPaths.Contains(context.Request.Path.Value ?? ""))
        {
            await _next(context);
            return;
        }

        // Extract trace context from headers
        var parentContext = _propagator.Extract(
            default,
            context.Request.Headers,
            (headers, key) => headers[key].ToArray());

        Baggage.Current = parentContext.Baggage;

        // Start activity/span
        var spanName = $"{context.Request.Method} {GetRoutePattern(context)}";

        using var activity = _activitySource.StartActivity(
            spanName,
            ActivityKind.Server,
            parentContext.ActivityContext);

        if (activity != null)
        {
            // Set standard attributes
            activity.SetTag("http.method", context.Request.Method);
            activity.SetTag("http.url", context.Request.GetDisplayUrl());
            activity.SetTag("http.scheme", context.Request.Scheme);
            activity.SetTag("http.host", context.Request.Host.Value);
            activity.SetTag("http.route", GetRoutePattern(context));

            // Add request ID
            if (context.Items.TryGetValue(ObservabilityConstants.RequestIdKey, out var requestId))
            {
                activity.SetTag("request.id", requestId?.ToString());
            }

            // Add trace ID to response
            context.Response.Headers[ObservabilityConstants.TraceIdHeader] = activity.TraceId.ToString();
        }

        try
        {
            await _next(context);

            // Record response status
            activity?.SetTag("http.status_code", context.Response.StatusCode);

            if (context.Response.StatusCode >= 400)
            {
                activity?.SetStatus(ActivityStatusCode.Error);
            }
        }
        catch (Exception ex)
        {
            activity?.RecordException(ex);
            activity?.SetStatus(ActivityStatusCode.Error, ex.Message);
            throw;
        }
    }

    private static string GetRoutePattern(HttpContext context)
    {
        var endpoint = context.GetEndpoint();
        if (endpoint is RouteEndpoint routeEndpoint)
        {
            return routeEndpoint.RoutePattern.RawText ?? context.Request.Path.Value ?? "/";
        }
        return context.Request.Path.Value ?? "/";
    }
}

public static class TracingMiddlewareExtensions
{
    public static IApplicationBuilder UseTracing(this IApplicationBuilder builder)
    {
        return builder.UseMiddleware<TracingMiddleware>();
    }
}

// -----------------------------------------------------------------------------
// Metrics Middleware
// -----------------------------------------------------------------------------

public class MetricsMiddleware
{
    private readonly RequestDelegate _next;
    private readonly ObservabilityOptions _options;
    private readonly ObservabilityMetrics _metrics;

    public MetricsMiddleware(
        RequestDelegate next,
        ObservabilityOptions options,
        ObservabilityMetrics metrics)
    {
        _next = next;
        _options = options;
        _metrics = metrics;
    }

    public async Task InvokeAsync(HttpContext context)
    {
        // Skip configured paths
        if (_options.SkipPaths.Contains(context.Request.Path.Value ?? ""))
        {
            await _next(context);
            return;
        }

        var stopwatch = Stopwatch.StartNew();
        _metrics.RequestsInFlight.Add(1);

        try
        {
            await _next(context);
        }
        finally
        {
            stopwatch.Stop();
            _metrics.RequestsInFlight.Add(-1);

            var route = GetRoutePattern(context);
            var statusCode = GetStatusCodeGroup(context.Response.StatusCode);
            var tags = new TagList
            {
                { "method", context.Request.Method },
                { "route", route },
                { "status_code", statusCode }
            };

            _metrics.RequestDuration.Record(stopwatch.Elapsed.TotalSeconds, tags);
            _metrics.RequestsTotal.Add(1, tags);

            // Record response size
            if (context.Response.ContentLength.HasValue)
            {
                _metrics.ResponseSize.Record(
                    context.Response.ContentLength.Value,
                    new TagList { { "method", context.Request.Method }, { "route", route } });
            }
        }
    }

    private static string GetRoutePattern(HttpContext context)
    {
        var endpoint = context.GetEndpoint();
        if (endpoint is RouteEndpoint routeEndpoint)
        {
            return routeEndpoint.RoutePattern.RawText ?? context.Request.Path.Value ?? "/";
        }
        return context.Request.Path.Value ?? "/";
    }

    private static string GetStatusCodeGroup(int statusCode) => statusCode switch
    {
        >= 200 and < 300 => "2xx",
        >= 300 and < 400 => "3xx",
        >= 400 and < 500 => "4xx",
        >= 500 => "5xx",
        _ => "unknown"
    };
}

public static class MetricsMiddlewareExtensions
{
    public static IApplicationBuilder UseMetrics(this IApplicationBuilder builder)
    {
        return builder.UseMiddleware<MetricsMiddleware>();
    }
}

// -----------------------------------------------------------------------------
// Logging Middleware
// -----------------------------------------------------------------------------

public class RequestLoggingMiddleware
{
    private readonly RequestDelegate _next;
    private readonly ObservabilityOptions _options;
    private readonly ILogger<RequestLoggingMiddleware> _logger;

    public RequestLoggingMiddleware(
        RequestDelegate next,
        ObservabilityOptions options,
        ILogger<RequestLoggingMiddleware> logger)
    {
        _next = next;
        _options = options;
        _logger = logger;
    }

    public async Task InvokeAsync(HttpContext context)
    {
        // Skip configured paths
        if (_options.SkipPaths.Contains(context.Request.Path.Value ?? ""))
        {
            await _next(context);
            return;
        }

        var stopwatch = Stopwatch.StartNew();

        try
        {
            await _next(context);
        }
        finally
        {
            stopwatch.Stop();

            var requestId = context.Items[ObservabilityConstants.RequestIdKey]?.ToString() ?? "";
            var traceId = Activity.Current?.TraceId.ToString() ?? "";
            var spanId = Activity.Current?.SpanId.ToString() ?? "";

            var statusCode = context.Response.StatusCode;
            var duration = stopwatch.ElapsedMilliseconds;

            // Log based on status and duration
            if (statusCode >= 500)
            {
                _logger.LogError(
                    "HTTP {Method} {Path} - {StatusCode} ({Duration}ms) [RequestId: {RequestId}, TraceId: {TraceId}]",
                    context.Request.Method,
                    context.Request.Path,
                    statusCode,
                    duration,
                    requestId,
                    traceId);
            }
            else if (statusCode >= 400)
            {
                _logger.LogWarning(
                    "HTTP {Method} {Path} - {StatusCode} ({Duration}ms) [RequestId: {RequestId}, TraceId: {TraceId}]",
                    context.Request.Method,
                    context.Request.Path,
                    statusCode,
                    duration,
                    requestId,
                    traceId);
            }
            else if (stopwatch.Elapsed > _options.SlowRequestThreshold)
            {
                _logger.LogWarning(
                    "HTTP {Method} {Path} - {StatusCode} ({Duration}ms) [SLOW] [RequestId: {RequestId}, TraceId: {TraceId}]",
                    context.Request.Method,
                    context.Request.Path,
                    statusCode,
                    duration,
                    requestId,
                    traceId);
            }
            else
            {
                _logger.LogInformation(
                    "HTTP {Method} {Path} - {StatusCode} ({Duration}ms) [RequestId: {RequestId}, TraceId: {TraceId}]",
                    context.Request.Method,
                    context.Request.Path,
                    statusCode,
                    duration,
                    requestId,
                    traceId);
            }
        }
    }
}

public static class RequestLoggingMiddlewareExtensions
{
    public static IApplicationBuilder UseRequestLogging(this IApplicationBuilder builder)
    {
        return builder.UseMiddleware<RequestLoggingMiddleware>();
    }
}

// -----------------------------------------------------------------------------
// Exception Handler Middleware
// -----------------------------------------------------------------------------

public class ExceptionHandlerMiddleware
{
    private readonly RequestDelegate _next;
    private readonly ILogger<ExceptionHandlerMiddleware> _logger;

    public ExceptionHandlerMiddleware(RequestDelegate next, ILogger<ExceptionHandlerMiddleware> logger)
    {
        _next = next;
        _logger = logger;
    }

    public async Task InvokeAsync(HttpContext context)
    {
        try
        {
            await _next(context);
        }
        catch (Exception ex)
        {
            // Record in activity
            Activity.Current?.RecordException(ex);
            Activity.Current?.SetStatus(ActivityStatusCode.Error, ex.Message);

            var requestId = context.Items[ObservabilityConstants.RequestIdKey]?.ToString() ?? "";
            var traceId = Activity.Current?.TraceId.ToString() ?? "";

            _logger.LogError(
                ex,
                "Unhandled exception - RequestId: {RequestId}, TraceId: {TraceId}, Path: {Path}",
                requestId,
                traceId,
                context.Request.Path);

            context.Response.StatusCode = StatusCodes.Status500InternalServerError;
            context.Response.ContentType = "application/json";

            await context.Response.WriteAsJsonAsync(new
            {
                error = "Internal Server Error",
                traceId,
                requestId
            });
        }
    }
}

public static class ExceptionHandlerMiddlewareExtensions
{
    public static IApplicationBuilder UseExceptionHandling(this IApplicationBuilder builder)
    {
        return builder.UseMiddleware<ExceptionHandlerMiddleware>();
    }
}

// -----------------------------------------------------------------------------
// Health Check Endpoints
// -----------------------------------------------------------------------------

public static class HealthCheckEndpoints
{
    public static IEndpointRouteBuilder MapHealthEndpoints(this IEndpointRouteBuilder endpoints)
    {
        endpoints.MapGet("/health", async (HttpContext context) =>
        {
            // Add health checks here
            await context.Response.WriteAsJsonAsync(new
            {
                status = "healthy",
                timestamp = DateTime.UtcNow.ToString("O")
            });
        });

        endpoints.MapGet("/ready", async (HttpContext context) =>
        {
            await context.Response.WriteAsJsonAsync(new { status = "ready" });
        });

        endpoints.MapGet("/live", async (HttpContext context) =>
        {
            await context.Response.WriteAsJsonAsync(new { status = "alive" });
        });

        return endpoints;
    }
}

// -----------------------------------------------------------------------------
// Helper Extensions
// -----------------------------------------------------------------------------

public static class HttpRequestExtensions
{
    public static string GetDisplayUrl(this HttpRequest request)
    {
        return $"{request.Scheme}://{request.Host}{request.Path}{request.QueryString}";
    }
}
