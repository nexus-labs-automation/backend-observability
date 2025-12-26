// Package database provides observability wrappers for database operations.
//
// Usage:
//
//	db := database.WrapDB(sqlDB, database.Config{
//		ServiceName: "my-service",
//		Database:    "users",
//		Registry:    prometheus.DefaultRegisterer,
//	})
//
//	rows, err := db.QueryContext(ctx, "SELECT * FROM users WHERE id = $1", userID)
package database

import (
	"context"
	"database/sql"
	"regexp"
	"strings"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/codes"
	semconv "go.opentelemetry.io/otel/semconv/v1.21.0"
	"go.opentelemetry.io/otel/trace"
)

// Config configures the database wrapper.
type Config struct {
	ServiceName    string
	Database       string
	System         string // postgresql, mysql, etc.
	Registry       prometheus.Registerer
	Tracer         trace.Tracer
	SlowQueryThreshold time.Duration
	RecordStatement bool // Set to false in production for security
}

// DefaultConfig returns sensible defaults.
func DefaultConfig(serviceName, database string, registry prometheus.Registerer) Config {
	return Config{
		ServiceName:        serviceName,
		Database:           database,
		System:             "postgresql",
		Registry:           registry,
		Tracer:             otel.Tracer(serviceName),
		SlowQueryThreshold: 100 * time.Millisecond,
		RecordStatement:    false,
	}
}

// DB wraps *sql.DB with observability.
type DB struct {
	*sql.DB
	cfg     Config
	metrics *dbMetrics
}

type dbMetrics struct {
	queryDuration   *prometheus.HistogramVec
	queryTotal      *prometheus.CounterVec
	connectionPool  *prometheus.GaugeVec
	slowQueries     prometheus.Counter
}

// WrapDB wraps a sql.DB with observability.
func WrapDB(db *sql.DB, cfg Config) *DB {
	m := &dbMetrics{
		queryDuration: prometheus.NewHistogramVec(
			prometheus.HistogramOpts{
				Name:    "db_query_duration_seconds",
				Help:    "Database query duration in seconds",
				Buckets: []float64{.001, .005, .01, .025, .05, .1, .25, .5, 1, 2.5, 5},
			},
			[]string{"database", "operation", "status"},
		),
		queryTotal: prometheus.NewCounterVec(
			prometheus.CounterOpts{
				Name: "db_queries_total",
				Help: "Total database queries",
			},
			[]string{"database", "operation", "status"},
		),
		connectionPool: prometheus.NewGaugeVec(
			prometheus.GaugeOpts{
				Name: "db_pool_connections",
				Help: "Database connection pool statistics",
			},
			[]string{"database", "state"},
		),
		slowQueries: prometheus.NewCounter(
			prometheus.CounterOpts{
				Name: "db_slow_queries_total",
				Help: "Total slow database queries",
			},
		),
	}

	cfg.Registry.MustRegister(m.queryDuration, m.queryTotal, m.connectionPool, m.slowQueries)

	wrapped := &DB{
		DB:      db,
		cfg:     cfg,
		metrics: m,
	}

	// Start pool metrics collection
	go wrapped.collectPoolMetrics()

	return wrapped
}

func (d *DB) collectPoolMetrics() {
	ticker := time.NewTicker(15 * time.Second)
	for range ticker.C {
		stats := d.DB.Stats()
		d.metrics.connectionPool.WithLabelValues(d.cfg.Database, "open").Set(float64(stats.OpenConnections))
		d.metrics.connectionPool.WithLabelValues(d.cfg.Database, "in_use").Set(float64(stats.InUse))
		d.metrics.connectionPool.WithLabelValues(d.cfg.Database, "idle").Set(float64(stats.Idle))
		d.metrics.connectionPool.WithLabelValues(d.cfg.Database, "max_open").Set(float64(stats.MaxOpenConnections))
	}
}

// QueryContext executes a query with observability.
func (d *DB) QueryContext(ctx context.Context, query string, args ...any) (*sql.Rows, error) {
	return d.observe(ctx, "SELECT", query, func() (*sql.Rows, error) {
		return d.DB.QueryContext(ctx, query, args...)
	})
}

// QueryRowContext executes a single-row query with observability.
func (d *DB) QueryRowContext(ctx context.Context, query string, args ...any) *sql.Row {
	_, _ = d.observe(ctx, "SELECT", query, func() (*sql.Rows, error) {
		// We can't return *sql.Row from observe, so we just trace and return
		return nil, nil
	})
	return d.DB.QueryRowContext(ctx, query, args...)
}

// ExecContext executes a statement with observability.
func (d *DB) ExecContext(ctx context.Context, query string, args ...any) (sql.Result, error) {
	operation := detectOperation(query)

	ctx, span := d.startSpan(ctx, operation, query)
	defer span.End()

	start := time.Now()
	result, err := d.DB.ExecContext(ctx, query, args...)
	duration := time.Since(start)

	d.recordMetrics(operation, duration, err)
	d.endSpan(span, duration, err)

	if err == nil && result != nil {
		if affected, err := result.RowsAffected(); err == nil {
			span.SetAttributes(attribute.Int64("db.rows_affected", affected))
		}
	}

	return result, err
}

func (d *DB) observe(ctx context.Context, operation, query string, fn func() (*sql.Rows, error)) (*sql.Rows, error) {
	ctx, span := d.startSpan(ctx, operation, query)
	defer span.End()

	start := time.Now()
	rows, err := fn()
	duration := time.Since(start)

	d.recordMetrics(operation, duration, err)
	d.endSpan(span, duration, err)

	return rows, err
}

func (d *DB) startSpan(ctx context.Context, operation, query string) (context.Context, trace.Span) {
	spanName := "db." + strings.ToLower(operation)

	ctx, span := d.cfg.Tracer.Start(ctx, spanName,
		trace.WithSpanKind(trace.SpanKindClient),
		trace.WithAttributes(
			semconv.DBSystemKey.String(d.cfg.System),
			semconv.DBName(d.cfg.Database),
			semconv.DBOperation(operation),
		),
	)

	if d.cfg.RecordStatement {
		span.SetAttributes(semconv.DBStatement(sanitizeQuery(query)))
	}

	return ctx, span
}

func (d *DB) recordMetrics(operation string, duration time.Duration, err error) {
	status := "success"
	if err != nil {
		status = "error"
	}

	d.metrics.queryDuration.WithLabelValues(d.cfg.Database, operation, status).Observe(duration.Seconds())
	d.metrics.queryTotal.WithLabelValues(d.cfg.Database, operation, status).Inc()

	if duration > d.cfg.SlowQueryThreshold {
		d.metrics.slowQueries.Inc()
	}
}

func (d *DB) endSpan(span trace.Span, duration time.Duration, err error) {
	span.SetAttributes(attribute.Float64("db.duration_ms", float64(duration.Milliseconds())))

	if duration > d.cfg.SlowQueryThreshold {
		span.SetAttributes(attribute.Bool("db.slow_query", true))
		span.AddEvent("slow_query", trace.WithAttributes(
			attribute.Float64("threshold_ms", float64(d.cfg.SlowQueryThreshold.Milliseconds())),
		))
	}

	if err != nil {
		span.RecordError(err)
		span.SetStatus(codes.Error, err.Error())
	}
}

// BeginTx starts a transaction with observability.
func (d *DB) BeginTx(ctx context.Context, opts *sql.TxOptions) (*Tx, error) {
	ctx, span := d.cfg.Tracer.Start(ctx, "db.transaction",
		trace.WithSpanKind(trace.SpanKindClient),
		trace.WithAttributes(
			semconv.DBSystemKey.String(d.cfg.System),
			semconv.DBName(d.cfg.Database),
		),
	)

	tx, err := d.DB.BeginTx(ctx, opts)
	if err != nil {
		span.RecordError(err)
		span.SetStatus(codes.Error, err.Error())
		span.End()
		return nil, err
	}

	return &Tx{
		Tx:      tx,
		db:      d,
		span:    span,
		ctx:     ctx,
		start:   time.Now(),
	}, nil
}

// Tx wraps *sql.Tx with observability.
type Tx struct {
	*sql.Tx
	db      *DB
	span    trace.Span
	ctx     context.Context
	start   time.Time
	queries int
}

// QueryContext executes a query within the transaction.
func (t *Tx) QueryContext(ctx context.Context, query string, args ...any) (*sql.Rows, error) {
	t.queries++
	return t.db.observe(ctx, "SELECT", query, func() (*sql.Rows, error) {
		return t.Tx.QueryContext(ctx, query, args...)
	})
}

// ExecContext executes a statement within the transaction.
func (t *Tx) ExecContext(ctx context.Context, query string, args ...any) (sql.Result, error) {
	t.queries++
	operation := detectOperation(query)

	_, span := t.db.startSpan(ctx, operation, query)
	defer span.End()

	start := time.Now()
	result, err := t.Tx.ExecContext(ctx, query, args...)
	duration := time.Since(start)

	t.db.recordMetrics(operation, duration, err)
	t.db.endSpan(span, duration, err)

	return result, err
}

// Commit commits the transaction.
func (t *Tx) Commit() error {
	err := t.Tx.Commit()

	duration := time.Since(t.start)
	t.span.SetAttributes(
		attribute.Int("db.transaction_queries", t.queries),
		attribute.Float64("db.transaction_duration_ms", float64(duration.Milliseconds())),
		attribute.String("db.transaction_result", "commit"),
	)

	if err != nil {
		t.span.RecordError(err)
		t.span.SetStatus(codes.Error, err.Error())
	}
	t.span.End()

	return err
}

// Rollback rolls back the transaction.
func (t *Tx) Rollback() error {
	err := t.Tx.Rollback()

	duration := time.Since(t.start)
	t.span.SetAttributes(
		attribute.Int("db.transaction_queries", t.queries),
		attribute.Float64("db.transaction_duration_ms", float64(duration.Milliseconds())),
		attribute.String("db.transaction_result", "rollback"),
	)

	// Rollback is not necessarily an error
	t.span.End()

	return err
}

// -----------------------------------------------------------------------------
// Helper Functions
// -----------------------------------------------------------------------------

var operationRegex = regexp.MustCompile(`(?i)^\s*(SELECT|INSERT|UPDATE|DELETE|CREATE|DROP|ALTER|TRUNCATE)`)

func detectOperation(query string) string {
	matches := operationRegex.FindStringSubmatch(query)
	if len(matches) > 1 {
		return strings.ToUpper(matches[1])
	}
	return "UNKNOWN"
}

func sanitizeQuery(query string) string {
	// Remove excessive whitespace
	query = strings.Join(strings.Fields(query), " ")
	// Truncate long queries
	if len(query) > 500 {
		query = query[:500] + "..."
	}
	return query
}
