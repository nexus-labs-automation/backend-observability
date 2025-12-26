// Package middleware provides observability middleware for Go HTTP servers.
//
// Usage with chi router:
//
//	r := chi.NewRouter()
//	r.Use(middleware.RequestID)
//	r.Use(middleware.Tracing(tracer))
//	r.Use(middleware.Metrics(registry))
//	r.Use(middleware.Logger(logger))
//	r.Use(middleware.Recovery())
package middleware

import (
	"context"
	"log/slog"
	"net/http"
	"runtime/debug"
	"time"

	"github.com/google/uuid"
	"github.com/prometheus/client_golang/prometheus"
	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/codes"
	"go.opentelemetry.io/otel/propagation"
	semconv "go.opentelemetry.io/otel/semconv/v1.21.0"
	"go.opentelemetry.io/otel/trace"
)

// -----------------------------------------------------------------------------
// Context Keys
// -----------------------------------------------------------------------------

type contextKey string

const (
	RequestIDKey contextKey = "request_id"
	StartTimeKey contextKey = "start_time"
)

// GetRequestID extracts request ID from context.
func GetRequestID(ctx context.Context) string {
	if id, ok := ctx.Value(RequestIDKey).(string); ok {
		return id
	}
	return ""
}

// -----------------------------------------------------------------------------
// Response Writer Wrapper
// -----------------------------------------------------------------------------

type responseWriter struct {
	http.ResponseWriter
	status      int
	size        int
	wroteHeader bool
}

func wrapResponseWriter(w http.ResponseWriter) *responseWriter {
	return &responseWriter{ResponseWriter: w, status: http.StatusOK}
}

func (rw *responseWriter) WriteHeader(code int) {
	if rw.wroteHeader {
		return
	}
	rw.status = code
	rw.wroteHeader = true
	rw.ResponseWriter.WriteHeader(code)
}

func (rw *responseWriter) Write(b []byte) (int, error) {
	if !rw.wroteHeader {
		rw.WriteHeader(http.StatusOK)
	}
	n, err := rw.ResponseWriter.Write(b)
	rw.size += n
	return n, err
}

func (rw *responseWriter) Status() int {
	return rw.status
}

func (rw *responseWriter) Size() int {
	return rw.size
}

// -----------------------------------------------------------------------------
// Request ID Middleware
// -----------------------------------------------------------------------------

const (
	RequestIDHeader = "X-Request-ID"
	TraceIDHeader   = "X-Trace-ID"
)

// RequestID extracts or generates a request ID.
func RequestID(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requestID := r.Header.Get(RequestIDHeader)
		if requestID == "" {
			requestID = uuid.New().String()
		}

		// Add to response headers
		w.Header().Set(RequestIDHeader, requestID)

		// Add to context
		ctx := context.WithValue(r.Context(), RequestIDKey, requestID)
		ctx = context.WithValue(ctx, StartTimeKey, time.Now())

		next.ServeHTTP(w, r.WithContext(ctx))
	})
}

// -----------------------------------------------------------------------------
// Tracing Middleware
// -----------------------------------------------------------------------------

// TracingConfig configures the tracing middleware.
type TracingConfig struct {
	Tracer           trace.Tracer
	Propagator       propagation.TextMapPropagator
	ServiceName      string
	SkipPaths        map[string]bool // Paths to skip tracing (e.g., /health, /metrics)
	RecordRequestID  bool
	RecordUserAgent  bool
	RecordRemoteAddr bool
}

// DefaultTracingConfig returns sensible defaults.
func DefaultTracingConfig(serviceName string) TracingConfig {
	return TracingConfig{
		Tracer:           otel.Tracer(serviceName),
		Propagator:       otel.GetTextMapPropagator(),
		ServiceName:      serviceName,
		SkipPaths:        map[string]bool{"/health": true, "/ready": true, "/metrics": true},
		RecordRequestID:  true,
		RecordUserAgent:  true,
		RecordRemoteAddr: false, // Privacy consideration
	}
}

// Tracing creates distributed tracing middleware.
func Tracing(cfg TracingConfig) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			// Skip configured paths
			if cfg.SkipPaths[r.URL.Path] {
				next.ServeHTTP(w, r)
				return
			}

			// Extract trace context from incoming request
			ctx := cfg.Propagator.Extract(r.Context(), propagation.HeaderCarrier(r.Header))

			// Start span
			spanName := r.Method + " " + routePattern(r)
			ctx, span := cfg.Tracer.Start(ctx, spanName,
				trace.WithSpanKind(trace.SpanKindServer),
				trace.WithAttributes(
					semconv.HTTPMethod(r.Method),
					semconv.HTTPRoute(routePattern(r)),
					semconv.HTTPURL(r.URL.String()),
					semconv.HTTPScheme(scheme(r)),
					semconv.NetHostName(r.Host),
				),
			)
			defer span.End()

			// Add optional attributes
			if cfg.RecordRequestID {
				if reqID := GetRequestID(ctx); reqID != "" {
					span.SetAttributes(attribute.String("request.id", reqID))
				}
			}
			if cfg.RecordUserAgent {
				span.SetAttributes(semconv.HTTPUserAgent(r.UserAgent()))
			}
			if cfg.RecordRemoteAddr {
				span.SetAttributes(semconv.NetPeerIP(r.RemoteAddr))
			}

			// Add trace ID to response headers for debugging
			traceID := span.SpanContext().TraceID().String()
			w.Header().Set(TraceIDHeader, traceID)

			// Wrap response writer
			wrapped := wrapResponseWriter(w)

			// Serve request
			next.ServeHTTP(wrapped, r.WithContext(ctx))

			// Record response attributes
			span.SetAttributes(
				semconv.HTTPStatusCode(wrapped.Status()),
				attribute.Int("http.response_size", wrapped.Size()),
			)

			// Set span status based on HTTP status
			if wrapped.Status() >= 400 {
				span.SetStatus(codes.Error, http.StatusText(wrapped.Status()))
			}
		})
	}
}

// -----------------------------------------------------------------------------
// Metrics Middleware
// -----------------------------------------------------------------------------

// MetricsConfig configures the metrics middleware.
type MetricsConfig struct {
	Registry      prometheus.Registerer
	ServiceName   string
	SkipPaths     map[string]bool
	Buckets       []float64
	SizeBuckets   []float64
	RecordInFlight bool
}

// DefaultMetricsConfig returns sensible defaults.
func DefaultMetricsConfig(serviceName string, registry prometheus.Registerer) MetricsConfig {
	return MetricsConfig{
		Registry:       registry,
		ServiceName:    serviceName,
		SkipPaths:      map[string]bool{"/health": true, "/ready": true, "/metrics": true},
		Buckets:        []float64{.005, .01, .025, .05, .1, .25, .5, 1, 2.5, 5, 10},
		SizeBuckets:    []float64{100, 1000, 10000, 100000, 1000000},
		RecordInFlight: true,
	}
}

// Metrics creates HTTP metrics middleware implementing RED methodology.
func Metrics(cfg MetricsConfig) func(http.Handler) http.Handler {
	// Request duration histogram (Duration in RED)
	requestDuration := prometheus.NewHistogramVec(
		prometheus.HistogramOpts{
			Name:    "http_request_duration_seconds",
			Help:    "HTTP request duration in seconds",
			Buckets: cfg.Buckets,
		},
		[]string{"method", "route", "status_code"},
	)

	// Request counter (Rate in RED)
	requestTotal := prometheus.NewCounterVec(
		prometheus.CounterOpts{
			Name: "http_requests_total",
			Help: "Total HTTP requests",
		},
		[]string{"method", "route", "status_code"},
	)

	// Response size histogram
	responseSize := prometheus.NewHistogramVec(
		prometheus.HistogramOpts{
			Name:    "http_response_size_bytes",
			Help:    "HTTP response size in bytes",
			Buckets: cfg.SizeBuckets,
		},
		[]string{"method", "route"},
	)

	// In-flight requests gauge
	inFlightRequests := prometheus.NewGauge(
		prometheus.GaugeOpts{
			Name: "http_requests_in_flight",
			Help: "Current number of HTTP requests being processed",
		},
	)

	// Register metrics
	cfg.Registry.MustRegister(requestDuration, requestTotal, responseSize)
	if cfg.RecordInFlight {
		cfg.Registry.MustRegister(inFlightRequests)
	}

	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			// Skip configured paths
			if cfg.SkipPaths[r.URL.Path] {
				next.ServeHTTP(w, r)
				return
			}

			if cfg.RecordInFlight {
				inFlightRequests.Inc()
				defer inFlightRequests.Dec()
			}

			start := time.Now()
			wrapped := wrapResponseWriter(w)

			next.ServeHTTP(wrapped, r)

			duration := time.Since(start).Seconds()
			route := routePattern(r)
			status := statusCodeLabel(wrapped.Status())

			requestDuration.WithLabelValues(r.Method, route, status).Observe(duration)
			requestTotal.WithLabelValues(r.Method, route, status).Inc()
			responseSize.WithLabelValues(r.Method, route).Observe(float64(wrapped.Size()))
		})
	}
}

// -----------------------------------------------------------------------------
// Logger Middleware
// -----------------------------------------------------------------------------

// LoggerConfig configures the logging middleware.
type LoggerConfig struct {
	Logger       *slog.Logger
	SkipPaths    map[string]bool
	LogBody      bool
	MaxBodySize  int
	SlowRequest  time.Duration // Log warning if request exceeds this duration
}

// DefaultLoggerConfig returns sensible defaults.
func DefaultLoggerConfig(logger *slog.Logger) LoggerConfig {
	return LoggerConfig{
		Logger:      logger,
		SkipPaths:   map[string]bool{"/health": true, "/ready": true},
		LogBody:     false,
		MaxBodySize: 1024,
		SlowRequest: 1 * time.Second,
	}
}

// Logger creates structured logging middleware.
func Logger(cfg LoggerConfig) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			// Skip configured paths
			if cfg.SkipPaths[r.URL.Path] {
				next.ServeHTTP(w, r)
				return
			}

			start := time.Now()
			wrapped := wrapResponseWriter(w)

			// Get trace context
			span := trace.SpanFromContext(r.Context())
			traceID := span.SpanContext().TraceID().String()
			spanID := span.SpanContext().SpanID().String()

			next.ServeHTTP(wrapped, r)

			duration := time.Since(start)

			// Build log attributes
			attrs := []any{
				"method", r.Method,
				"path", r.URL.Path,
				"status", wrapped.Status(),
				"duration_ms", duration.Milliseconds(),
				"size", wrapped.Size(),
				"trace_id", traceID,
				"span_id", spanID,
			}

			if reqID := GetRequestID(r.Context()); reqID != "" {
				attrs = append(attrs, "request_id", reqID)
			}

			// Log level based on status and duration
			switch {
			case wrapped.Status() >= 500:
				cfg.Logger.Error("HTTP request completed with server error", attrs...)
			case wrapped.Status() >= 400:
				cfg.Logger.Warn("HTTP request completed with client error", attrs...)
			case duration > cfg.SlowRequest:
				cfg.Logger.Warn("HTTP request completed (slow)", attrs...)
			default:
				cfg.Logger.Info("HTTP request completed", attrs...)
			}
		})
	}
}

// -----------------------------------------------------------------------------
// Recovery Middleware
// -----------------------------------------------------------------------------

// RecoveryConfig configures the panic recovery middleware.
type RecoveryConfig struct {
	Logger        *slog.Logger
	PrintStack    bool
	StackSize     int
	PanicHandler  func(ctx context.Context, err interface{}, stack []byte)
}

// DefaultRecoveryConfig returns sensible defaults.
func DefaultRecoveryConfig(logger *slog.Logger) RecoveryConfig {
	return RecoveryConfig{
		Logger:     logger,
		PrintStack: true,
		StackSize:  4096,
	}
}

// Recovery creates panic recovery middleware.
func Recovery(cfg RecoveryConfig) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			defer func() {
				if err := recover(); err != nil {
					var stack []byte
					if cfg.PrintStack {
						stack = debug.Stack()
					}

					// Record error in span
					span := trace.SpanFromContext(r.Context())
					span.RecordError(toError(err), trace.WithStackTrace(true))
					span.SetStatus(codes.Error, "panic recovered")

					// Log the panic
					cfg.Logger.Error("Panic recovered",
						"error", err,
						"stack", string(stack),
						"request_id", GetRequestID(r.Context()),
						"path", r.URL.Path,
					)

					// Call custom handler if provided
					if cfg.PanicHandler != nil {
						cfg.PanicHandler(r.Context(), err, stack)
					}

					// Return 500
					http.Error(w, http.StatusText(http.StatusInternalServerError), http.StatusInternalServerError)
				}
			}()

			next.ServeHTTP(w, r)
		})
	}
}

// -----------------------------------------------------------------------------
// Timeout Middleware
// -----------------------------------------------------------------------------

// Timeout creates a middleware that cancels the context after duration.
func Timeout(timeout time.Duration) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			ctx, cancel := context.WithTimeout(r.Context(), timeout)
			defer cancel()

			// Create a channel to signal completion
			done := make(chan struct{})

			go func() {
				next.ServeHTTP(w, r.WithContext(ctx))
				close(done)
			}()

			select {
			case <-done:
				// Request completed
			case <-ctx.Done():
				// Timeout exceeded
				span := trace.SpanFromContext(ctx)
				span.SetStatus(codes.Error, "request timeout")
				span.SetAttributes(attribute.Float64("timeout_seconds", timeout.Seconds()))

				http.Error(w, "Request Timeout", http.StatusGatewayTimeout)
			}
		})
	}
}

// -----------------------------------------------------------------------------
// Helper Functions
// -----------------------------------------------------------------------------

func routePattern(r *http.Request) string {
	// Try to get route pattern from chi or other routers
	// This is a simplified version - actual implementation depends on router
	if pattern := r.Context().Value("routePattern"); pattern != nil {
		return pattern.(string)
	}
	return r.URL.Path
}

func scheme(r *http.Request) string {
	if r.TLS != nil {
		return "https"
	}
	if scheme := r.Header.Get("X-Forwarded-Proto"); scheme != "" {
		return scheme
	}
	return "http"
}

func statusCodeLabel(status int) string {
	// Group status codes to reduce cardinality
	switch {
	case status >= 200 && status < 300:
		return "2xx"
	case status >= 300 && status < 400:
		return "3xx"
	case status >= 400 && status < 500:
		return "4xx"
	case status >= 500:
		return "5xx"
	default:
		return "unknown"
	}
}

func toError(v interface{}) error {
	if err, ok := v.(error); ok {
		return err
	}
	return &panicError{v}
}

type panicError struct {
	v interface{}
}

func (e *panicError) Error() string {
	return "panic: " + toString(e.v)
}

func toString(v interface{}) string {
	if s, ok := v.(string); ok {
		return s
	}
	return "unknown panic"
}
