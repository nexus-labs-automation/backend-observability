# .NET/C# Observability Guide

Comprehensive guide for instrumenting .NET backend services with OpenTelemetry and System.Diagnostics.

## Quick Start

### Dependencies

```xml
<!-- .csproj -->
<PackageReference Include="OpenTelemetry" Version="1.7.0" />
<PackageReference Include="OpenTelemetry.Extensions.Hosting" Version="1.7.0" />
<PackageReference Include="OpenTelemetry.Exporter.OpenTelemetryProtocol" Version="1.7.0" />
<PackageReference Include="OpenTelemetry.Instrumentation.AspNetCore" Version="1.7.0" />
<PackageReference Include="OpenTelemetry.Instrumentation.Http" Version="1.7.0" />
<PackageReference Include="OpenTelemetry.Instrumentation.SqlClient" Version="1.7.0-beta.1" />
<PackageReference Include="prometheus-net.AspNetCore" Version="8.2.1" />
<PackageReference Include="Serilog.AspNetCore" Version="8.0.0" />
<PackageReference Include="Serilog.Sinks.Console" Version="5.0.1" />
<PackageReference Include="Serilog.Enrichers.Span" Version="3.1.0" />
```

### Basic Setup

```csharp
// Program.cs
using OpenTelemetry.Resources;
using OpenTelemetry.Trace;
using OpenTelemetry.Metrics;
using Serilog;
using Prometheus;

var builder = WebApplication.CreateBuilder(args);

// Configure Serilog
Log.Logger = new LoggerConfiguration()
    .Enrich.FromLogContext()
    .Enrich.WithSpan()
    .WriteTo.Console(new Serilog.Formatting.Json.JsonFormatter())
    .CreateLogger();

builder.Host.UseSerilog();

// Configure OpenTelemetry
builder.Services.AddOpenTelemetry()
    .ConfigureResource(resource => resource
        .AddService(
            serviceName: "my-service",
            serviceVersion: "1.0.0")
        .AddAttributes(new Dictionary<string, object>
        {
            ["deployment.environment"] = builder.Environment.EnvironmentName
        }))
    .WithTracing(tracing => tracing
        .AddAspNetCoreInstrumentation(options =>
        {
            options.RecordException = true;
            options.EnrichWithHttpRequest = (activity, request) =>
            {
                activity.SetTag("http.route", request.Path);
            };
        })
        .AddHttpClientInstrumentation()
        .AddSqlClientInstrumentation(options =>
        {
            options.SetDbStatementForText = true;
            options.RecordException = true;
        })
        .AddOtlpExporter(options =>
        {
            options.Endpoint = new Uri(
                Environment.GetEnvironmentVariable("OTEL_EXPORTER_OTLP_ENDPOINT")
                ?? "http://localhost:4317");
        })
        .SetSampler(new ParentBasedSampler(
            new TraceIdRatioBasedSampler(0.1)))) // 10% sampling
    .WithMetrics(metrics => metrics
        .AddAspNetCoreInstrumentation()
        .AddHttpClientInstrumentation()
        .AddPrometheusExporter());

var app = builder.Build();

// Prometheus metrics endpoint
app.UseHttpMetrics();
app.MapMetrics();

app.Run();
```

---

## ASP.NET Core Instrumentation

### Custom Middleware

```csharp
// Middleware/MetricsMiddleware.cs
using Prometheus;
using System.Diagnostics;

public class MetricsMiddleware
{
    private readonly RequestDelegate _next;

    private static readonly Counter HttpRequestsTotal = Metrics.CreateCounter(
        "http_requests_total",
        "Total HTTP requests",
        new CounterConfiguration
        {
            LabelNames = new[] { "method", "route", "status" }
        });

    private static readonly Histogram HttpRequestDuration = Metrics.CreateHistogram(
        "http_request_duration_seconds",
        "HTTP request duration",
        new HistogramConfiguration
        {
            LabelNames = new[] { "method", "route" },
            Buckets = new[] { .005, .01, .025, .05, .1, .25, .5, 1, 2.5, 5, 10 }
        });

    public MetricsMiddleware(RequestDelegate next)
    {
        _next = next;
    }

    public async Task InvokeAsync(HttpContext context)
    {
        var stopwatch = Stopwatch.StartNew();

        try
        {
            await _next(context);
        }
        finally
        {
            stopwatch.Stop();

            var route = context.GetEndpoint()?.DisplayName ?? context.Request.Path;

            HttpRequestsTotal.Labels(
                context.Request.Method,
                route,
                context.Response.StatusCode.ToString()
            ).Inc();

            HttpRequestDuration.Labels(
                context.Request.Method,
                route
            ).Observe(stopwatch.Elapsed.TotalSeconds);
        }
    }
}

// Extension method
public static class MetricsMiddlewareExtensions
{
    public static IApplicationBuilder UseCustomMetrics(this IApplicationBuilder builder)
    {
        return builder.UseMiddleware<MetricsMiddleware>();
    }
}
```

### Controller with Tracing

```csharp
using System.Diagnostics;
using Microsoft.AspNetCore.Mvc;

[ApiController]
[Route("api/[controller]")]
public class OrdersController : ControllerBase
{
    private static readonly ActivitySource ActivitySource = new("MyService.Orders");
    private readonly IOrderService _orderService;
    private readonly ILogger<OrdersController> _logger;

    public OrdersController(IOrderService orderService, ILogger<OrdersController> logger)
    {
        _orderService = orderService;
        _logger = logger;
    }

    [HttpGet("{id}")]
    public async Task<ActionResult<Order>> GetOrder(string id)
    {
        using var activity = ActivitySource.StartActivity("GetOrder");
        activity?.SetTag("order.id", id);

        _logger.LogInformation("Fetching order {OrderId}", id);

        var order = await _orderService.GetOrderAsync(id);

        if (order == null)
        {
            _logger.LogInformation("Order {OrderId} not found", id);
            return NotFound();
        }

        return Ok(order);
    }

    [HttpPost]
    public async Task<ActionResult<Order>> CreateOrder([FromBody] CreateOrderRequest request)
    {
        using var activity = ActivitySource.StartActivity("CreateOrder");
        activity?.SetTag("user.id", request.UserId);
        activity?.SetTag("order.items_count", request.Items.Count);

        _logger.LogInformation(
            "Creating order for user {UserId} with {ItemCount} items",
            request.UserId, request.Items.Count);

        try
        {
            var order = await _orderService.CreateOrderAsync(request);
            return CreatedAtAction(nameof(GetOrder), new { id = order.Id }, order);
        }
        catch (Exception ex)
        {
            activity?.SetStatus(ActivityStatusCode.Error, ex.Message);
            activity?.RecordException(ex);
            throw;
        }
    }
}
```

---

## Database Instrumentation

### Entity Framework Core

```csharp
// DbContext with interceptors
public class AppDbContext : DbContext
{
    protected override void OnConfiguring(DbContextOptionsBuilder optionsBuilder)
    {
        optionsBuilder
            .UseNpgsql(connectionString)
            .AddInterceptors(new QueryTimingInterceptor());
    }
}

// Custom interceptor for metrics
public class QueryTimingInterceptor : DbCommandInterceptor
{
    private static readonly Histogram QueryDuration = Metrics.CreateHistogram(
        "db_query_duration_seconds",
        "Database query duration",
        new HistogramConfiguration
        {
            LabelNames = new[] { "operation" },
            Buckets = new[] { .001, .005, .01, .025, .05, .1, .25, .5, 1 }
        });

    public override async ValueTask<DbDataReader> ReaderExecutedAsync(
        DbCommand command,
        CommandExecutedEventData eventData,
        DbDataReader result,
        CancellationToken cancellationToken = default)
    {
        RecordMetrics(command, eventData.Duration);
        return await base.ReaderExecutedAsync(command, eventData, result, cancellationToken);
    }

    private void RecordMetrics(DbCommand command, TimeSpan duration)
    {
        var operation = command.CommandText.Split(' ')[0].ToUpper();
        QueryDuration.Labels(operation).Observe(duration.TotalSeconds);
    }
}
```

### Connection Pool Metrics

```csharp
// Background service for pool metrics
public class DbPoolMetricsService : BackgroundService
{
    private static readonly Gauge ConnectionsActive = Metrics.CreateGauge(
        "db_connections_active",
        "Active database connections");

    private static readonly Gauge ConnectionsIdle = Metrics.CreateGauge(
        "db_connections_idle",
        "Idle database connections");

    private readonly NpgsqlDataSource _dataSource;

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        while (!stoppingToken.IsCancellationRequested)
        {
            var stats = _dataSource.Statistics;
            ConnectionsActive.Set(stats.Busy);
            ConnectionsIdle.Set(stats.Idle);

            await Task.Delay(TimeSpan.FromSeconds(15), stoppingToken);
        }
    }
}
```

---

## Structured Logging

### Serilog Configuration

```csharp
// Program.cs
Log.Logger = new LoggerConfiguration()
    .MinimumLevel.Information()
    .Enrich.FromLogContext()
    .Enrich.WithSpan() // Adds trace_id and span_id
    .Enrich.WithProperty("Application", "my-service")
    .WriteTo.Console(new Serilog.Formatting.Json.JsonFormatter())
    .CreateLogger();
```

### Usage

```csharp
public class OrderService
{
    private readonly ILogger<OrderService> _logger;

    public async Task<Order> CreateOrderAsync(CreateOrderRequest request)
    {
        // Structured logging with context
        using (LogContext.PushProperty("UserId", request.UserId))
        using (LogContext.PushProperty("OrderTotal", request.Total))
        {
            _logger.LogInformation(
                "Processing order for {ItemCount} items",
                request.Items.Count);

            // Process order...

            _logger.LogInformation("Order created successfully with id {OrderId}", order.Id);
            return order;
        }
    }
}
```

---

## Error Handling

```csharp
using System.Diagnostics;
using Prometheus;

public class ErrorHandler
{
    private static readonly Counter ErrorsTotal = Metrics.CreateCounter(
        "errors_total",
        "Total errors",
        new CounterConfiguration
        {
            LabelNames = new[] { "error_type", "job", "step" }
        });

    private readonly ILogger<ErrorHandler> _logger;

    public void CaptureError(Exception error, string job, string step)
    {
        var activity = Activity.Current;
        var errorType = error.GetType().Name;

        // Record on activity
        activity?.SetStatus(ActivityStatusCode.Error, error.Message);
        activity?.RecordException(error, new TagList
        {
            { "error.type", errorType },
            { "job.name", job },
            { "job.step", step }
        });

        // Log
        _logger.LogError(error,
            "Operation failed - Job: {Job}, Step: {Step}, ErrorType: {ErrorType}",
            job, step, errorType);

        // Metric
        ErrorsTotal.Labels(errorType, job, step).Inc();
    }
}

// Custom exception
public class AppException : Exception
{
    public string ErrorType { get; }
    public string ErrorCode { get; }
    public bool Retryable { get; }

    public AppException(
        string errorType,
        string message,
        string? errorCode = null,
        bool retryable = false,
        Exception? innerException = null)
        : base(message, innerException)
    {
        ErrorType = errorType;
        ErrorCode = errorCode ?? errorType;
        Retryable = retryable;
    }
}
```

### Global Exception Handler

```csharp
// ExceptionHandlingMiddleware.cs
public class ExceptionHandlingMiddleware
{
    private readonly RequestDelegate _next;
    private readonly ILogger<ExceptionHandlingMiddleware> _logger;
    private readonly ErrorHandler _errorHandler;

    public async Task InvokeAsync(HttpContext context)
    {
        try
        {
            await _next(context);
        }
        catch (AppException ex)
        {
            _errorHandler.CaptureError(ex, "http_request", context.Request.Path);
            await HandleExceptionAsync(context, ex);
        }
        catch (Exception ex)
        {
            _errorHandler.CaptureError(ex, "http_request", context.Request.Path);
            await HandleExceptionAsync(context, ex);
        }
    }

    private static Task HandleExceptionAsync(HttpContext context, Exception exception)
    {
        var statusCode = exception switch
        {
            AppException { ErrorType: "validation" } => StatusCodes.Status400BadRequest,
            AppException { ErrorType: "not_found" } => StatusCodes.Status404NotFound,
            _ => StatusCodes.Status500InternalServerError
        };

        context.Response.ContentType = "application/json";
        context.Response.StatusCode = statusCode;

        return context.Response.WriteAsJsonAsync(new
        {
            error = new
            {
                type = exception is AppException appEx ? appEx.ErrorType : "internal",
                message = exception.Message
            }
        });
    }
}
```

---

## Health Checks

```csharp
// Program.cs
builder.Services.AddHealthChecks()
    .AddNpgSql(connectionString, name: "database")
    .AddRedis(redisConnectionString, name: "cache")
    .AddCheck<StartupHealthCheck>("startup");

app.MapHealthChecks("/health/live", new HealthCheckOptions
{
    Predicate = _ => false // No checks, just responds if process is running
});

app.MapHealthChecks("/health/ready", new HealthCheckOptions
{
    ResponseWriter = WriteHealthCheckResponse
});

app.MapHealthChecks("/health/startup", new HealthCheckOptions
{
    Predicate = check => check.Name == "startup"
});

// Custom startup check
public class StartupHealthCheck : IHealthCheck
{
    private static bool _startupComplete = false;

    public static void MarkComplete() => _startupComplete = true;

    public Task<HealthCheckResult> CheckHealthAsync(
        HealthCheckContext context,
        CancellationToken cancellationToken = default)
    {
        return Task.FromResult(_startupComplete
            ? HealthCheckResult.Healthy("Startup complete")
            : HealthCheckResult.Unhealthy("Still starting"));
    }
}

// Response writer
private static Task WriteHealthCheckResponse(
    HttpContext context,
    HealthReport report)
{
    context.Response.ContentType = "application/json";

    var response = new
    {
        status = report.Status.ToString().ToLower(),
        dependencies = report.Entries.ToDictionary(
            e => e.Key,
            e => e.Value.Status == HealthStatus.Healthy
                ? "healthy"
                : $"unhealthy: {e.Value.Exception?.Message ?? e.Value.Description}")
    };

    return context.Response.WriteAsJsonAsync(response);
}
```

---

## Background Services

```csharp
public class OrderProcessingService : BackgroundService
{
    private static readonly ActivitySource ActivitySource = new("MyService.OrderProcessor");
    private static readonly Histogram ProcessingDuration = Metrics.CreateHistogram(
        "order_processing_duration_seconds",
        "Order processing duration");
    private static readonly Counter ProcessingErrors = Metrics.CreateCounter(
        "order_processing_errors_total",
        "Order processing errors");

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        await foreach (var order in _orderQueue.ReadAllAsync(stoppingToken))
        {
            using var activity = ActivitySource.StartActivity("ProcessOrder");
            activity?.SetTag("order.id", order.Id);

            var stopwatch = Stopwatch.StartNew();

            try
            {
                await ProcessOrderAsync(order, stoppingToken);
            }
            catch (Exception ex)
            {
                activity?.SetStatus(ActivityStatusCode.Error, ex.Message);
                activity?.RecordException(ex);
                ProcessingErrors.Inc();
                _logger.LogError(ex, "Failed to process order {OrderId}", order.Id);
            }
            finally
            {
                ProcessingDuration.Observe(stopwatch.Elapsed.TotalSeconds);
            }
        }
    }
}
```

---

## Anti-Patterns to Avoid

### 1. Blocking Async Code
```csharp
// BAD: Blocking on async
var result = GetDataAsync().Result; // Deadlock risk!

// GOOD: Await properly
var result = await GetDataAsync();
```

### 2. IDisposable Leaks
```csharp
// BAD: Activity not disposed
var activity = ActivitySource.StartActivity("Operation");
// Activity leaks!

// GOOD: Using statement
using var activity = ActivitySource.StartActivity("Operation");
```

### 3. High Cardinality Tags
```csharp
// BAD: User ID as metric label
HttpRequestsTotal.Labels(method, route, status, userId).Inc();

// GOOD: Use activity tags for high cardinality
activity?.SetTag("user.id", userId);
HttpRequestsTotal.Labels(method, route, status).Inc();
```

---

## Full Example

See `templates/dotnet/Middleware.cs` for a complete implementation.

## Related

- `../vendors/datadog/dotnet.md` - Datadog-specific setup
- `../vendors/grafana/dotnet.md` - Prometheus/Grafana setup
- `../../patterns/circuit-breaker.md` - Resilience patterns with Polly
