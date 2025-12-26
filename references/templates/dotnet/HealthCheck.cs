using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Data.Common;
using System.Linq;
using System.Net.Http;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Diagnostics.HealthChecks;

namespace Observability.Health;

/// <summary>
/// Health Check utilities for .NET backend applications.
///
/// Supports ASP.NET Core integration with proper liveness, readiness,
/// and startup probe patterns.
///
/// <example>
/// <code>
/// var builder = WebApplication.CreateBuilder(args);
///
/// builder.Services.AddHealthRegistry("1.0.0")
///     .AddLiveness("process", new ProcessHealthCheck())
///     .AddReadiness("database", new DbContextHealthCheck&lt;MyDbContext&gt;())
///     .AddReadiness("redis", new RedisHealthCheck(redisConnection));
///
/// var app = builder.Build();
/// app.MapHealthEndpoints();
/// </code>
/// </example>
/// </summary>

// -----------------------------------------------------------------------------
// Types
// -----------------------------------------------------------------------------

[JsonConverter(typeof(JsonStringEnumConverter))]
public enum HealthStatus
{
    Healthy,
    Unhealthy,
    Degraded
}

public class ComponentHealth
{
    public string Name { get; set; } = "";

    [JsonConverter(typeof(JsonStringEnumConverter))]
    public HealthStatus Status { get; set; } = HealthStatus.Healthy;

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Message { get; set; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public long? LatencyMs { get; set; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingDefault)]
    public Dictionary<string, object> Details { get; set; } = new();

    public static ComponentHealth Healthy() => new() { Status = HealthStatus.Healthy };

    public static ComponentHealth Unhealthy(string message) => new()
    {
        Status = HealthStatus.Unhealthy,
        Message = message
    };

    public ComponentHealth WithDetail(string key, object value)
    {
        Details[key] = value;
        return this;
    }
}

public class HealthResponse
{
    [JsonConverter(typeof(JsonStringEnumConverter))]
    public HealthStatus Status { get; set; } = HealthStatus.Healthy;

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Version { get; set; }

    public List<ComponentHealth> Components { get; set; } = new();
    public string Timestamp { get; set; } = DateTime.UtcNow.ToString("O");
}

public interface IHealthChecker
{
    Task<ComponentHealth> CheckAsync(CancellationToken cancellationToken = default);
}

// -----------------------------------------------------------------------------
// Health Registry
// -----------------------------------------------------------------------------

/// <summary>
/// Manages health checks for different probes.
///
/// - Liveness: Process is alive (DO NOT check external dependencies)
/// - Readiness: Service can handle requests (check dependencies)
/// - Startup: Initial setup complete (migrations, warmup)
/// </summary>
public class HealthRegistry
{
    private readonly string _version;
    private readonly TimeSpan _timeout;
    private readonly ConcurrentDictionary<string, IHealthChecker> _livenessChecks = new();
    private readonly ConcurrentDictionary<string, IHealthChecker> _readinessChecks = new();
    private readonly ConcurrentDictionary<string, IHealthChecker> _startupChecks = new();

    public HealthRegistry(string version, TimeSpan? timeout = null)
    {
        _version = version;
        _timeout = timeout ?? TimeSpan.FromSeconds(5);
    }

    /// <summary>
    /// Register a liveness check.
    ///
    /// WARNING: Liveness checks should ONLY verify the process is alive.
    /// DO NOT check external dependencies - it causes unnecessary pod restarts.
    /// </summary>
    public HealthRegistry AddLiveness(string name, IHealthChecker checker)
    {
        _livenessChecks[name] = checker;
        return this;
    }

    /// <summary>
    /// Register a readiness check.
    ///
    /// Include database, cache, and critical dependency checks here.
    /// Failure removes the pod from the service load balancer.
    /// </summary>
    public HealthRegistry AddReadiness(string name, IHealthChecker checker)
    {
        _readinessChecks[name] = checker;
        return this;
    }

    /// <summary>
    /// Register a startup check.
    ///
    /// Check that initialization is complete (migrations, cache warmup).
    /// Prevents liveness/readiness from running until startup passes.
    /// </summary>
    public HealthRegistry AddStartup(string name, IHealthChecker checker)
    {
        _startupChecks[name] = checker;
        return this;
    }

    private async Task<ComponentHealth> RunCheckAsync(
        string name,
        IHealthChecker checker,
        CancellationToken cancellationToken)
    {
        var stopwatch = System.Diagnostics.Stopwatch.StartNew();

        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
            cts.CancelAfter(_timeout);

            var result = await checker.CheckAsync(cts.Token);
            result.Name = name;
            result.LatencyMs = stopwatch.ElapsedMilliseconds;
            return result;
        }
        catch (OperationCanceledException)
        {
            return new ComponentHealth
            {
                Name = name,
                Status = HealthStatus.Unhealthy,
                Message = "Health check timeout",
                LatencyMs = stopwatch.ElapsedMilliseconds
            };
        }
        catch (Exception ex)
        {
            return new ComponentHealth
            {
                Name = name,
                Status = HealthStatus.Unhealthy,
                Message = ex.Message,
                LatencyMs = stopwatch.ElapsedMilliseconds
            };
        }
    }

    private async Task<HealthResponse> RunChecksAsync(
        ConcurrentDictionary<string, IHealthChecker> checks,
        CancellationToken cancellationToken)
    {
        if (checks.IsEmpty)
        {
            return new HealthResponse
            {
                Status = HealthStatus.Healthy,
                Version = _version,
                Timestamp = DateTime.UtcNow.ToString("O")
            };
        }

        var tasks = checks.Select(kvp =>
            RunCheckAsync(kvp.Key, kvp.Value, cancellationToken));

        var components = await Task.WhenAll(tasks);

        var overallStatus = HealthStatus.Healthy;
        foreach (var component in components)
        {
            if (component.Status == HealthStatus.Unhealthy)
            {
                overallStatus = HealthStatus.Unhealthy;
            }
            else if (component.Status == HealthStatus.Degraded &&
                     overallStatus == HealthStatus.Healthy)
            {
                overallStatus = HealthStatus.Degraded;
            }
        }

        return new HealthResponse
        {
            Status = overallStatus,
            Version = _version,
            Components = components.ToList(),
            Timestamp = DateTime.UtcNow.ToString("O")
        };
    }

    public Task<HealthResponse> CheckLivenessAsync(CancellationToken ct = default) =>
        RunChecksAsync(_livenessChecks, ct);

    public Task<HealthResponse> CheckReadinessAsync(CancellationToken ct = default) =>
        RunChecksAsync(_readinessChecks, ct);

    public Task<HealthResponse> CheckStartupAsync(CancellationToken ct = default) =>
        RunChecksAsync(_startupChecks, ct);
}

// -----------------------------------------------------------------------------
// Common Health Checkers
// -----------------------------------------------------------------------------

/// <summary>
/// Basic liveness check.
///
/// This should ALWAYS return healthy unless the process is deadlocked.
/// DO NOT add external dependency checks to liveness.
/// </summary>
public class ProcessHealthCheck : IHealthChecker
{
    public Task<ComponentHealth> CheckAsync(CancellationToken cancellationToken = default)
    {
        return Task.FromResult(ComponentHealth.Healthy());
    }
}

/// <summary>
/// Health check for Entity Framework Core DbContext.
/// </summary>
public class DbContextHealthCheck<TContext> : IHealthChecker where TContext : DbContext
{
    private readonly TContext _context;

    public DbContextHealthCheck(TContext context)
    {
        _context = context;
    }

    public async Task<ComponentHealth> CheckAsync(CancellationToken cancellationToken = default)
    {
        try
        {
            var canConnect = await _context.Database.CanConnectAsync(cancellationToken);
            return canConnect
                ? ComponentHealth.Healthy()
                : ComponentHealth.Unhealthy("Cannot connect to database");
        }
        catch (Exception ex)
        {
            return ComponentHealth.Unhealthy(ex.Message);
        }
    }
}

/// <summary>
/// Health check for a raw DbConnection.
/// </summary>
public class DatabaseHealthCheck : IHealthChecker
{
    private readonly DbConnection _connection;

    public DatabaseHealthCheck(DbConnection connection)
    {
        _connection = connection;
    }

    public async Task<ComponentHealth> CheckAsync(CancellationToken cancellationToken = default)
    {
        try
        {
            await _connection.OpenAsync(cancellationToken);
            using var command = _connection.CreateCommand();
            command.CommandText = "SELECT 1";
            await command.ExecuteScalarAsync(cancellationToken);
            return ComponentHealth.Healthy();
        }
        catch (Exception ex)
        {
            return ComponentHealth.Unhealthy(ex.Message);
        }
        finally
        {
            if (_connection.State == System.Data.ConnectionState.Open)
            {
                await _connection.CloseAsync();
            }
        }
    }
}

/// <summary>
/// Health check for Redis using StackExchange.Redis.
/// </summary>
public class RedisHealthCheck : IHealthChecker
{
    private readonly object _connection; // IConnectionMultiplexer

    public RedisHealthCheck(object connection)
    {
        _connection = connection;
    }

    public async Task<ComponentHealth> CheckAsync(CancellationToken cancellationToken = default)
    {
        try
        {
            // Using reflection to avoid hard dependency on StackExchange.Redis
            var getDb = _connection.GetType().GetMethod("GetDatabase");
            var db = getDb?.Invoke(_connection, new object?[] { -1, null });

            if (db == null)
                return ComponentHealth.Unhealthy("Could not get database");

            var pingAsync = db.GetType().GetMethod("PingAsync");
            var result = pingAsync?.Invoke(db, new object?[] { 0 });

            if (result is Task<TimeSpan> pingTask)
            {
                var latency = await pingTask;
                return ComponentHealth.Healthy()
                    .WithDetail("ping_ms", latency.TotalMilliseconds);
            }

            return ComponentHealth.Healthy();
        }
        catch (Exception ex)
        {
            return ComponentHealth.Unhealthy(ex.Message);
        }
    }
}

/// <summary>
/// Health check for an HTTP endpoint.
/// </summary>
public class HttpHealthCheck : IHealthChecker
{
    private readonly string _url;
    private readonly HttpClient _client;

    public HttpHealthCheck(string url, HttpClient? client = null)
    {
        _url = url;
        _client = client ?? new HttpClient { Timeout = TimeSpan.FromSeconds(5) };
    }

    public async Task<ComponentHealth> CheckAsync(CancellationToken cancellationToken = default)
    {
        try
        {
            var response = await _client.GetAsync(_url, cancellationToken);

            if (response.IsSuccessStatusCode)
            {
                return ComponentHealth.Healthy()
                    .WithDetail("status_code", (int)response.StatusCode);
            }

            return ComponentHealth.Unhealthy($"Unhealthy status: {response.StatusCode}")
                .WithDetail("status_code", (int)response.StatusCode);
        }
        catch (Exception ex)
        {
            return ComponentHealth.Unhealthy(ex.Message);
        }
    }
}

/// <summary>
/// Health check from a boolean function.
/// </summary>
public class FuncHealthCheck : IHealthChecker
{
    private readonly Func<CancellationToken, Task<bool>> _check;
    private readonly string _unhealthyMessage;

    public FuncHealthCheck(Func<bool> check, string unhealthyMessage)
    {
        _check = _ => Task.FromResult(check());
        _unhealthyMessage = unhealthyMessage;
    }

    public FuncHealthCheck(Func<CancellationToken, Task<bool>> check, string unhealthyMessage)
    {
        _check = check;
        _unhealthyMessage = unhealthyMessage;
    }

    public async Task<ComponentHealth> CheckAsync(CancellationToken cancellationToken = default)
    {
        var result = await _check(cancellationToken);
        return result
            ? ComponentHealth.Healthy()
            : ComponentHealth.Unhealthy(_unhealthyMessage);
    }
}

/// <summary>
/// Memory usage health check.
/// </summary>
public class MemoryHealthCheck : IHealthChecker
{
    private readonly double _thresholdRatio;

    public MemoryHealthCheck(double thresholdRatio = 0.9)
    {
        _thresholdRatio = thresholdRatio;
    }

    public Task<ComponentHealth> CheckAsync(CancellationToken cancellationToken = default)
    {
        var gcInfo = GC.GetGCMemoryInfo();
        var usedMemory = GC.GetTotalMemory(false);
        var totalMemory = gcInfo.TotalAvailableMemoryBytes;
        var ratio = (double)usedMemory / totalMemory;

        if (ratio >= _thresholdRatio)
        {
            return Task.FromResult(
                ComponentHealth.Unhealthy($"Memory usage {ratio:P1} exceeds threshold")
                    .WithDetail("used_mb", usedMemory / 1024 / 1024)
                    .WithDetail("total_mb", totalMemory / 1024 / 1024)
                    .WithDetail("ratio", ratio));
        }

        return Task.FromResult(
            ComponentHealth.Healthy()
                .WithDetail("used_mb", usedMemory / 1024 / 1024)
                .WithDetail("ratio", ratio));
    }
}

// -----------------------------------------------------------------------------
// ASP.NET Core Integration
// -----------------------------------------------------------------------------

public static class HealthRegistryExtensions
{
    public static IServiceCollection AddHealthRegistry(
        this IServiceCollection services,
        string version,
        TimeSpan? timeout = null)
    {
        services.AddSingleton(new HealthRegistry(version, timeout));
        return services;
    }

    public static IEndpointRouteBuilder MapHealthEndpoints(
        this IEndpointRouteBuilder endpoints,
        string prefix = "")
    {
        var options = new JsonSerializerOptions
        {
            PropertyNamingPolicy = JsonNamingPolicy.SnakeCaseLower,
            WriteIndented = false
        };

        endpoints.MapGet($"{prefix}/healthz", async (HttpContext context, HealthRegistry health) =>
        {
            var response = await health.CheckLivenessAsync(context.RequestAborted);
            context.Response.StatusCode = response.Status == HealthStatus.Unhealthy ? 503 : 200;
            context.Response.ContentType = "application/json";
            await context.Response.WriteAsync(JsonSerializer.Serialize(response, options));
        });

        endpoints.MapGet($"{prefix}/readyz", async (HttpContext context, HealthRegistry health) =>
        {
            var response = await health.CheckReadinessAsync(context.RequestAborted);
            context.Response.StatusCode = response.Status == HealthStatus.Unhealthy ? 503 : 200;
            context.Response.ContentType = "application/json";
            await context.Response.WriteAsync(JsonSerializer.Serialize(response, options));
        });

        endpoints.MapGet($"{prefix}/startupz", async (HttpContext context, HealthRegistry health) =>
        {
            var response = await health.CheckStartupAsync(context.RequestAborted);
            context.Response.StatusCode = response.Status == HealthStatus.Unhealthy ? 503 : 200;
            context.Response.ContentType = "application/json";
            await context.Response.WriteAsync(JsonSerializer.Serialize(response, options));
        });

        return endpoints;
    }
}

// -----------------------------------------------------------------------------
// Usage Example
// -----------------------------------------------------------------------------

/*
var builder = WebApplication.CreateBuilder(args);

// Add services
builder.Services.AddDbContext<MyDbContext>(options =>
    options.UseSqlServer(builder.Configuration.GetConnectionString("Default")));

// Add health registry with checks
builder.Services.AddSingleton(sp =>
{
    var health = new HealthRegistry("1.0.0");

    // Liveness: Only process health - DO NOT check external deps
    health.AddLiveness("process", new ProcessHealthCheck());

    // Readiness: All dependencies required for traffic
    health.AddReadiness("database", new DbContextHealthCheck<MyDbContext>(
        sp.GetRequiredService<MyDbContext>()));
    health.AddReadiness("redis", new RedisHealthCheck(
        sp.GetRequiredService<IConnectionMultiplexer>()));
    health.AddReadiness("memory", new MemoryHealthCheck(0.9));

    // Startup: One-time initialization
    var migrationsComplete = false;
    health.AddStartup("migrations", new FuncHealthCheck(
        () => migrationsComplete,
        "Migrations pending"));

    return health;
});

var app = builder.Build();

// Map health endpoints
app.MapHealthEndpoints();

// Endpoints created:
// GET /healthz  - Kubernetes liveness probe
// GET /readyz   - Kubernetes readiness probe
// GET /startupz - Kubernetes startup probe

app.Run();
*/
