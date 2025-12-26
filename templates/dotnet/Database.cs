using System;
using System.Collections.Generic;
using System.Data;
using System.Data.Common;
using System.Diagnostics;
using System.Diagnostics.Metrics;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using OpenTelemetry.Trace;

namespace Observability.Database;

/// <summary>
/// Database observability utilities for .NET applications.
///
/// Usage with Entity Framework Core:
/// <code>
/// services.AddDbContext&lt;MyDbContext&gt;(options =&gt;
/// {
///     options.UseSqlServer(connectionString)
///            .AddInterceptors(new TracingDbCommandInterceptor("my-service", "users-db"));
/// });
/// </code>
/// </summary>

// -----------------------------------------------------------------------------
// Configuration
// -----------------------------------------------------------------------------

public class DatabaseObservabilityOptions
{
    public string ServiceName { get; set; } = "database";
    public string DatabaseName { get; set; } = "default";
    public string DatabaseSystem { get; set; } = "postgresql";
    public TimeSpan SlowQueryThreshold { get; set; } = TimeSpan.FromMilliseconds(100);
    public bool RecordStatement { get; set; } = false; // Security consideration
}

// -----------------------------------------------------------------------------
// Metrics
// -----------------------------------------------------------------------------

public class DatabaseMetrics
{
    private readonly Meter _meter;

    public Histogram<double> QueryDuration { get; }
    public Counter<long> QueriesTotal { get; }
    public Counter<long> SlowQueriesTotal { get; }
    public ObservableGauge<int> PoolConnections { get; }

    public DatabaseMetrics(string serviceName)
    {
        _meter = new Meter($"{serviceName}.database", "1.0.0");

        QueryDuration = _meter.CreateHistogram<double>(
            "db_query_duration_seconds",
            unit: "s",
            description: "Database query duration in seconds");

        QueriesTotal = _meter.CreateCounter<long>(
            "db_queries_total",
            description: "Total database queries");

        SlowQueriesTotal = _meter.CreateCounter<long>(
            "db_slow_queries_total",
            description: "Total slow database queries");
    }

    public void RecordQuery(
        string database,
        string operation,
        TimeSpan duration,
        bool success,
        TimeSpan slowThreshold)
    {
        var tags = new TagList
        {
            { "database", database },
            { "operation", operation },
            { "status", success ? "success" : "error" }
        };

        QueryDuration.Record(duration.TotalSeconds, tags);
        QueriesTotal.Add(1, tags);

        if (duration > slowThreshold)
        {
            SlowQueriesTotal.Add(1, new TagList { { "database", database } });
        }
    }
}

// -----------------------------------------------------------------------------
// EF Core Command Interceptor
// -----------------------------------------------------------------------------

public class TracingDbCommandInterceptor : DbCommandInterceptor
{
    private readonly ActivitySource _activitySource;
    private readonly DatabaseObservabilityOptions _options;
    private readonly DatabaseMetrics _metrics;
    private readonly ILogger<TracingDbCommandInterceptor>? _logger;

    private static readonly Regex OperationPattern = new(
        @"^\s*(SELECT|INSERT|UPDATE|DELETE|CREATE|DROP|ALTER|TRUNCATE)",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    public TracingDbCommandInterceptor(
        string serviceName,
        string databaseName,
        ILogger<TracingDbCommandInterceptor>? logger = null)
        : this(new DatabaseObservabilityOptions
        {
            ServiceName = serviceName,
            DatabaseName = databaseName
        }, logger)
    {
    }

    public TracingDbCommandInterceptor(
        DatabaseObservabilityOptions options,
        ILogger<TracingDbCommandInterceptor>? logger = null)
    {
        _options = options;
        _logger = logger;
        _activitySource = new ActivitySource($"{options.ServiceName}.database");
        _metrics = new DatabaseMetrics(options.ServiceName);
    }

    public override InterceptionResult<DbDataReader> ReaderExecuting(
        DbCommand command,
        CommandEventData eventData,
        InterceptionResult<DbDataReader> result)
    {
        StartActivity(command);
        return base.ReaderExecuting(command, eventData, result);
    }

    public override async ValueTask<InterceptionResult<DbDataReader>> ReaderExecutingAsync(
        DbCommand command,
        CommandEventData eventData,
        InterceptionResult<DbDataReader> result,
        CancellationToken cancellationToken = default)
    {
        StartActivity(command);
        return await base.ReaderExecutingAsync(command, eventData, result, cancellationToken);
    }

    public override DbDataReader ReaderExecuted(
        DbCommand command,
        CommandExecutedEventData eventData,
        DbDataReader result)
    {
        EndActivity(eventData, null);
        return base.ReaderExecuted(command, eventData, result);
    }

    public override async ValueTask<DbDataReader> ReaderExecutedAsync(
        DbCommand command,
        CommandExecutedEventData eventData,
        DbDataReader result,
        CancellationToken cancellationToken = default)
    {
        EndActivity(eventData, null);
        return await base.ReaderExecutedAsync(command, eventData, result, cancellationToken);
    }

    public override InterceptionResult<int> NonQueryExecuting(
        DbCommand command,
        CommandEventData eventData,
        InterceptionResult<int> result)
    {
        StartActivity(command);
        return base.NonQueryExecuting(command, eventData, result);
    }

    public override async ValueTask<InterceptionResult<int>> NonQueryExecutingAsync(
        DbCommand command,
        CommandEventData eventData,
        InterceptionResult<int> result,
        CancellationToken cancellationToken = default)
    {
        StartActivity(command);
        return await base.NonQueryExecutingAsync(command, eventData, result, cancellationToken);
    }

    public override int NonQueryExecuted(
        DbCommand command,
        CommandExecutedEventData eventData,
        int result)
    {
        var activity = Activity.Current;
        activity?.SetTag("db.rows_affected", result);
        EndActivity(eventData, null);
        return base.NonQueryExecuted(command, eventData, result);
    }

    public override async ValueTask<int> NonQueryExecutedAsync(
        DbCommand command,
        CommandExecutedEventData eventData,
        int result,
        CancellationToken cancellationToken = default)
    {
        var activity = Activity.Current;
        activity?.SetTag("db.rows_affected", result);
        EndActivity(eventData, null);
        return await base.NonQueryExecutedAsync(command, eventData, result, cancellationToken);
    }

    public override void CommandFailed(
        DbCommand command,
        CommandErrorEventData eventData)
    {
        EndActivity(eventData, eventData.Exception);
        base.CommandFailed(command, eventData);
    }

    public override async Task CommandFailedAsync(
        DbCommand command,
        CommandErrorEventData eventData,
        CancellationToken cancellationToken = default)
    {
        EndActivity(eventData, eventData.Exception);
        await base.CommandFailedAsync(command, eventData, cancellationToken);
    }

    private void StartActivity(DbCommand command)
    {
        var operation = DetectOperation(command.CommandText);
        var spanName = $"db.{operation.ToLowerInvariant()}";

        var activity = _activitySource.StartActivity(spanName, ActivityKind.Client);

        if (activity != null)
        {
            activity.SetTag("db.system", _options.DatabaseSystem);
            activity.SetTag("db.name", _options.DatabaseName);
            activity.SetTag("db.operation", operation);

            if (_options.RecordStatement)
            {
                activity.SetTag("db.statement", SanitizeQuery(command.CommandText));
            }
        }
    }

    private void EndActivity(CommandEventData eventData, Exception? exception)
    {
        var activity = Activity.Current;
        if (activity == null) return;

        var duration = eventData.Duration;
        var operation = DetectOperation(eventData.Command.CommandText);
        var success = exception == null;

        // Record metrics
        _metrics.RecordQuery(
            _options.DatabaseName,
            operation,
            duration,
            success,
            _options.SlowQueryThreshold);

        // Update activity
        activity.SetTag("db.duration_ms", duration.TotalMilliseconds);

        if (duration > _options.SlowQueryThreshold)
        {
            activity.SetTag("db.slow_query", true);
            activity.AddEvent(new ActivityEvent("slow_query", default, new ActivityTagsCollection
            {
                { "threshold_ms", _options.SlowQueryThreshold.TotalMilliseconds },
                { "duration_ms", duration.TotalMilliseconds }
            }));

            _logger?.LogWarning(
                "Slow database query - Database: {Database}, Operation: {Operation}, Duration: {Duration}ms",
                _options.DatabaseName,
                operation,
                duration.TotalMilliseconds);
        }

        if (exception != null)
        {
            activity.RecordException(exception);
            activity.SetStatus(ActivityStatusCode.Error, exception.Message);
        }

        activity.Stop();
    }

    private static string DetectOperation(string commandText)
    {
        var match = OperationPattern.Match(commandText);
        return match.Success ? match.Groups[1].Value.ToUpperInvariant() : "UNKNOWN";
    }

    private static string SanitizeQuery(string query)
    {
        // Remove excessive whitespace
        query = Regex.Replace(query, @"\s+", " ").Trim();

        // Truncate long queries
        if (query.Length > 500)
        {
            query = query[..500] + "...";
        }

        return query;
    }
}

// -----------------------------------------------------------------------------
// Connection Interceptor for Pool Monitoring
// -----------------------------------------------------------------------------

public class ConnectionPoolInterceptor : DbConnectionInterceptor
{
    private readonly DatabaseMetrics _metrics;
    private readonly string _database;
    private static int _activeConnections;

    public ConnectionPoolInterceptor(string serviceName, string database)
    {
        _metrics = new DatabaseMetrics(serviceName);
        _database = database;
    }

    public override DbConnection ConnectionOpened(
        DbConnection connection,
        ConnectionEndEventData eventData,
        DbConnection result)
    {
        Interlocked.Increment(ref _activeConnections);
        return base.ConnectionOpened(connection, eventData, result);
    }

    public override async ValueTask<DbConnection> ConnectionOpenedAsync(
        DbConnection connection,
        ConnectionEndEventData eventData,
        DbConnection result,
        CancellationToken cancellationToken = default)
    {
        Interlocked.Increment(ref _activeConnections);
        return await base.ConnectionOpenedAsync(connection, eventData, result, cancellationToken);
    }

    public override void ConnectionClosed(
        DbConnection connection,
        ConnectionEndEventData eventData)
    {
        Interlocked.Decrement(ref _activeConnections);
        base.ConnectionClosed(connection, eventData);
    }

    public override async Task ConnectionClosedAsync(
        DbConnection connection,
        ConnectionEndEventData eventData)
    {
        Interlocked.Decrement(ref _activeConnections);
        await base.ConnectionClosedAsync(connection, eventData);
    }
}

// -----------------------------------------------------------------------------
// Transaction Interceptor
// -----------------------------------------------------------------------------

public class TransactionInterceptor : DbTransactionInterceptor
{
    private readonly ActivitySource _activitySource;
    private readonly DatabaseObservabilityOptions _options;

    public TransactionInterceptor(DatabaseObservabilityOptions options)
    {
        _options = options;
        _activitySource = new ActivitySource($"{options.ServiceName}.database");
    }

    public override InterceptionResult<DbTransaction> TransactionStarting(
        DbConnection connection,
        TransactionStartingEventData eventData,
        InterceptionResult<DbTransaction> result)
    {
        var activity = _activitySource.StartActivity("db.transaction", ActivityKind.Client);
        activity?.SetTag("db.system", _options.DatabaseSystem);
        activity?.SetTag("db.name", _options.DatabaseName);

        return base.TransactionStarting(connection, eventData, result);
    }

    public override void TransactionCommitted(
        DbTransaction transaction,
        TransactionEndEventData eventData)
    {
        var activity = Activity.Current;
        activity?.SetTag("db.transaction_result", "commit");
        activity?.SetTag("db.transaction_duration_ms", eventData.Duration.TotalMilliseconds);
        activity?.Stop();

        base.TransactionCommitted(transaction, eventData);
    }

    public override void TransactionRolledBack(
        DbTransaction transaction,
        TransactionEndEventData eventData)
    {
        var activity = Activity.Current;
        activity?.SetTag("db.transaction_result", "rollback");
        activity?.SetTag("db.transaction_duration_ms", eventData.Duration.TotalMilliseconds);
        activity?.Stop();

        base.TransactionRolledBack(transaction, eventData);
    }
}

// -----------------------------------------------------------------------------
// Health Check
// -----------------------------------------------------------------------------

public class DatabaseHealthCheck
{
    private readonly DbContext _context;
    private readonly string _name;
    private readonly TimeSpan _timeout;

    public DatabaseHealthCheck(DbContext context, string name, TimeSpan? timeout = null)
    {
        _context = context;
        _name = name;
        _timeout = timeout ?? TimeSpan.FromSeconds(5);
    }

    public async Task<DatabaseHealthResult> CheckAsync(CancellationToken cancellationToken = default)
    {
        var stopwatch = Stopwatch.StartNew();

        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
            cts.CancelAfter(_timeout);

            var canConnect = await _context.Database.CanConnectAsync(cts.Token);

            stopwatch.Stop();

            if (canConnect)
            {
                return new DatabaseHealthResult
                {
                    Name = _name,
                    Status = "healthy",
                    LatencyMs = stopwatch.ElapsedMilliseconds
                };
            }

            return new DatabaseHealthResult
            {
                Name = _name,
                Status = "unhealthy",
                Error = "Cannot connect to database"
            };
        }
        catch (OperationCanceledException)
        {
            return new DatabaseHealthResult
            {
                Name = _name,
                Status = "unhealthy",
                Error = "Health check timeout"
            };
        }
        catch (Exception ex)
        {
            return new DatabaseHealthResult
            {
                Name = _name,
                Status = "unhealthy",
                Error = ex.Message
            };
        }
    }
}

public class DatabaseHealthResult
{
    public string Name { get; init; } = "";
    public string Status { get; init; } = "";
    public long? LatencyMs { get; init; }
    public string? Error { get; init; }
}

// -----------------------------------------------------------------------------
// Service Extensions
// -----------------------------------------------------------------------------

public static class DatabaseObservabilityExtensions
{
    public static IServiceCollection AddDatabaseObservability(
        this IServiceCollection services,
        string serviceName,
        string databaseName)
    {
        services.AddSingleton(new DatabaseObservabilityOptions
        {
            ServiceName = serviceName,
            DatabaseName = databaseName
        });
        services.AddSingleton<DatabaseMetrics>();

        return services;
    }

    public static DbContextOptionsBuilder AddObservabilityInterceptors(
        this DbContextOptionsBuilder options,
        string serviceName,
        string databaseName,
        IServiceProvider? serviceProvider = null)
    {
        var dbOptions = new DatabaseObservabilityOptions
        {
            ServiceName = serviceName,
            DatabaseName = databaseName
        };

        var logger = serviceProvider?.GetService<ILogger<TracingDbCommandInterceptor>>();

        options.AddInterceptors(
            new TracingDbCommandInterceptor(dbOptions, logger),
            new ConnectionPoolInterceptor(serviceName, databaseName),
            new TransactionInterceptor(dbOptions));

        return options;
    }
}
