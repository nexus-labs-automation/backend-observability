package observability

import (
	"context"
	"encoding/json"
	"net/http"
	"sync"
	"time"
)

// -----------------------------------------------------------------------------
// Health Check Types
// -----------------------------------------------------------------------------

// HealthStatus represents the health state of a component
type HealthStatus string

const (
	HealthStatusHealthy   HealthStatus = "healthy"
	HealthStatusUnhealthy HealthStatus = "unhealthy"
	HealthStatusDegraded  HealthStatus = "degraded"
)

// ComponentHealth represents health status of a single component
type ComponentHealth struct {
	Name      string                 `json:"name"`
	Status    HealthStatus           `json:"status"`
	Message   string                 `json:"message,omitempty"`
	LatencyMs int64                  `json:"latency_ms,omitempty"`
	Details   map[string]interface{} `json:"details,omitempty"`
}

// HealthResponse represents the overall health check response
type HealthResponse struct {
	Status     HealthStatus      `json:"status"`
	Version    string            `json:"version,omitempty"`
	Components []ComponentHealth `json:"components,omitempty"`
	Timestamp  string            `json:"timestamp"`
}

// HealthChecker is a function that checks a component's health
type HealthChecker func(ctx context.Context) ComponentHealth

// -----------------------------------------------------------------------------
// Health Check Registry
// -----------------------------------------------------------------------------

// HealthRegistry manages health checks for different components
type HealthRegistry struct {
	mu              sync.RWMutex
	livenessChecks  map[string]HealthChecker
	readinessChecks map[string]HealthChecker
	startupChecks   map[string]HealthChecker
	version         string
	timeout         time.Duration
}

// NewHealthRegistry creates a new health check registry
func NewHealthRegistry(version string) *HealthRegistry {
	return &HealthRegistry{
		livenessChecks:  make(map[string]HealthChecker),
		readinessChecks: make(map[string]HealthChecker),
		startupChecks:   make(map[string]HealthChecker),
		version:         version,
		timeout:         5 * time.Second,
	}
}

// RegisterLiveness registers a liveness check
// Liveness checks should only verify the process is alive and not deadlocked
// DO NOT check external dependencies in liveness - it causes unnecessary restarts
func (r *HealthRegistry) RegisterLiveness(name string, checker HealthChecker) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.livenessChecks[name] = checker
}

// RegisterReadiness registers a readiness check
// Readiness checks verify the service can handle requests
// Include database, cache, and other critical dependency checks here
func (r *HealthRegistry) RegisterReadiness(name string, checker HealthChecker) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.readinessChecks[name] = checker
}

// RegisterStartup registers a startup check
// Startup checks verify initial setup is complete (migrations, warmup, etc.)
func (r *HealthRegistry) RegisterStartup(name string, checker HealthChecker) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.startupChecks[name] = checker
}

// SetTimeout sets the timeout for health checks
func (r *HealthRegistry) SetTimeout(timeout time.Duration) {
	r.timeout = timeout
}

// runChecks executes health checks with timeout
func (r *HealthRegistry) runChecks(ctx context.Context, checks map[string]HealthChecker) HealthResponse {
	r.mu.RLock()
	defer r.mu.RUnlock()

	ctx, cancel := context.WithTimeout(ctx, r.timeout)
	defer cancel()

	var wg sync.WaitGroup
	results := make(chan ComponentHealth, len(checks))

	for name, checker := range checks {
		wg.Add(1)
		go func(name string, checker HealthChecker) {
			defer wg.Done()
			start := time.Now()

			// Run check with context
			result := checker(ctx)
			result.Name = name
			result.LatencyMs = time.Since(start).Milliseconds()

			results <- result
		}(name, checker)
	}

	// Close results channel when all checks complete
	go func() {
		wg.Wait()
		close(results)
	}()

	// Collect results
	components := make([]ComponentHealth, 0, len(checks))
	overallStatus := HealthStatusHealthy

	for result := range results {
		components = append(components, result)
		if result.Status == HealthStatusUnhealthy {
			overallStatus = HealthStatusUnhealthy
		} else if result.Status == HealthStatusDegraded && overallStatus == HealthStatusHealthy {
			overallStatus = HealthStatusDegraded
		}
	}

	return HealthResponse{
		Status:     overallStatus,
		Version:    r.version,
		Components: components,
		Timestamp:  time.Now().UTC().Format(time.RFC3339),
	}
}

// CheckLiveness runs all liveness checks
func (r *HealthRegistry) CheckLiveness(ctx context.Context) HealthResponse {
	return r.runChecks(ctx, r.livenessChecks)
}

// CheckReadiness runs all readiness checks
func (r *HealthRegistry) CheckReadiness(ctx context.Context) HealthResponse {
	return r.runChecks(ctx, r.readinessChecks)
}

// CheckStartup runs all startup checks
func (r *HealthRegistry) CheckStartup(ctx context.Context) HealthResponse {
	return r.runChecks(ctx, r.startupChecks)
}

// -----------------------------------------------------------------------------
// HTTP Handlers
// -----------------------------------------------------------------------------

// LivenessHandler returns an HTTP handler for liveness checks
// Kubernetes: /healthz - Failure causes pod restart
func (r *HealthRegistry) LivenessHandler() http.HandlerFunc {
	return func(w http.ResponseWriter, req *http.Request) {
		response := r.CheckLiveness(req.Context())
		writeHealthResponse(w, response)
	}
}

// ReadinessHandler returns an HTTP handler for readiness checks
// Kubernetes: /readyz - Failure removes pod from service
func (r *HealthRegistry) ReadinessHandler() http.HandlerFunc {
	return func(w http.ResponseWriter, req *http.Request) {
		response := r.CheckReadiness(req.Context())
		writeHealthResponse(w, response)
	}
}

// StartupHandler returns an HTTP handler for startup checks
// Kubernetes: /startupz - Failure prevents liveness/readiness from running
func (r *HealthRegistry) StartupHandler() http.HandlerFunc {
	return func(w http.ResponseWriter, req *http.Request) {
		response := r.CheckStartup(req.Context())
		writeHealthResponse(w, response)
	}
}

func writeHealthResponse(w http.ResponseWriter, response HealthResponse) {
	w.Header().Set("Content-Type", "application/json")

	status := http.StatusOK
	if response.Status == HealthStatusUnhealthy {
		status = http.StatusServiceUnavailable
	}

	w.WriteHeader(status)
	json.NewEncoder(w).Encode(response)
}

// -----------------------------------------------------------------------------
// Common Health Checkers
// -----------------------------------------------------------------------------

// DatabasePinger interface for database health checks
type DatabasePinger interface {
	PingContext(ctx context.Context) error
}

// DatabaseHealthChecker creates a health checker for a database
func DatabaseHealthChecker(name string, db DatabasePinger) HealthChecker {
	return func(ctx context.Context) ComponentHealth {
		if err := db.PingContext(ctx); err != nil {
			return ComponentHealth{
				Status:  HealthStatusUnhealthy,
				Message: err.Error(),
			}
		}
		return ComponentHealth{
			Status: HealthStatusHealthy,
		}
	}
}

// RedisPinger interface for Redis health checks
type RedisPinger interface {
	Ping(ctx context.Context) error
}

// RedisHealthChecker creates a health checker for Redis
func RedisHealthChecker(name string, redis RedisPinger) HealthChecker {
	return func(ctx context.Context) ComponentHealth {
		if err := redis.Ping(ctx); err != nil {
			return ComponentHealth{
				Status:  HealthStatusUnhealthy,
				Message: err.Error(),
			}
		}
		return ComponentHealth{
			Status: HealthStatusHealthy,
		}
	}
}

// HTTPHealthChecker creates a health checker for an HTTP dependency
func HTTPHealthChecker(name, url string, client *http.Client) HealthChecker {
	if client == nil {
		client = &http.Client{Timeout: 5 * time.Second}
	}

	return func(ctx context.Context) ComponentHealth {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
		if err != nil {
			return ComponentHealth{
				Status:  HealthStatusUnhealthy,
				Message: err.Error(),
			}
		}

		resp, err := client.Do(req)
		if err != nil {
			return ComponentHealth{
				Status:  HealthStatusUnhealthy,
				Message: err.Error(),
			}
		}
		defer resp.Body.Close()

		if resp.StatusCode >= 200 && resp.StatusCode < 300 {
			return ComponentHealth{
				Status: HealthStatusHealthy,
				Details: map[string]interface{}{
					"status_code": resp.StatusCode,
				},
			}
		}

		return ComponentHealth{
			Status:  HealthStatusUnhealthy,
			Message: "unhealthy status code",
			Details: map[string]interface{}{
				"status_code": resp.StatusCode,
			},
		}
	}
}

// ProcessHealthChecker creates a basic liveness check
// This should ALWAYS return healthy unless the process is deadlocked
func ProcessHealthChecker() HealthChecker {
	return func(ctx context.Context) ComponentHealth {
		return ComponentHealth{
			Status: HealthStatusHealthy,
		}
	}
}

// -----------------------------------------------------------------------------
// Usage Example
// -----------------------------------------------------------------------------

/*
func main() {
	// Create health registry
	health := NewHealthRegistry("1.0.0")

	// Liveness: Only check process health - DO NOT check external deps
	health.RegisterLiveness("process", ProcessHealthChecker())

	// Readiness: Check all dependencies required to serve traffic
	health.RegisterReadiness("database", DatabaseHealthChecker("postgres", db))
	health.RegisterReadiness("redis", RedisHealthChecker("cache", redisClient))
	health.RegisterReadiness("payment-api", HTTPHealthChecker("stripe", "https://api.stripe.com/health", nil))

	// Startup: Check one-time initialization is complete
	health.RegisterStartup("migrations", func(ctx context.Context) ComponentHealth {
		if migrationsComplete {
			return ComponentHealth{Status: HealthStatusHealthy}
		}
		return ComponentHealth{Status: HealthStatusUnhealthy, Message: "migrations pending"}
	})

	// Register handlers
	http.HandleFunc("/healthz", health.LivenessHandler())     // Kubernetes liveness
	http.HandleFunc("/readyz", health.ReadinessHandler())     // Kubernetes readiness
	http.HandleFunc("/startupz", health.StartupHandler())     // Kubernetes startup

	http.ListenAndServe(":8080", nil)
}
*/
