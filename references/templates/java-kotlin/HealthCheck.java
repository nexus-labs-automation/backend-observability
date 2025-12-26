package com.observability.health;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import javax.sql.DataSource;

/**
 * Health Check utilities for Java backend applications.
 *
 * Supports Spring Boot integration and standalone usage with proper liveness,
 * readiness, and startup probe patterns.
 *
 * <pre>{@code
 * HealthRegistry health = new HealthRegistry("1.0.0");
 *
 * // Liveness: Only process health
 * health.registerLiveness("process", HealthCheckers.process());
 *
 * // Readiness: All dependencies
 * health.registerReadiness("database", HealthCheckers.database(dataSource));
 * health.registerReadiness("redis", HealthCheckers.redis(jedisPool));
 *
 * // Get Spring Boot controller
 * HealthController controller = health.createController();
 * }</pre>
 */

// -----------------------------------------------------------------------------
// Types
// -----------------------------------------------------------------------------

enum HealthStatus {
    HEALTHY("healthy"),
    UNHEALTHY("unhealthy"),
    DEGRADED("degraded");

    private final String value;

    HealthStatus(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }
}

class ComponentHealth {
    private String name;
    private HealthStatus status;
    private String message;
    private Long latencyMs;
    private Map<String, Object> details;

    public ComponentHealth(HealthStatus status) {
        this.status = status;
        this.details = new HashMap<>();
    }

    public ComponentHealth(HealthStatus status, String message) {
        this.status = status;
        this.message = message;
        this.details = new HashMap<>();
    }

    // Getters and setters
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public HealthStatus getStatus() { return status; }
    public void setStatus(HealthStatus status) { this.status = status; }
    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }
    public Long getLatencyMs() { return latencyMs; }
    public void setLatencyMs(Long latencyMs) { this.latencyMs = latencyMs; }
    public Map<String, Object> getDetails() { return details; }
    public void setDetails(Map<String, Object> details) { this.details = details; }

    public ComponentHealth withDetail(String key, Object value) {
        this.details.put(key, value);
        return this;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> result = new HashMap<>();
        result.put("name", name);
        result.put("status", status.getValue());
        if (message != null) result.put("message", message);
        if (latencyMs != null) result.put("latency_ms", latencyMs);
        if (!details.isEmpty()) result.put("details", details);
        return result;
    }
}

class HealthResponse {
    private HealthStatus status;
    private String version;
    private List<ComponentHealth> components;
    private String timestamp;

    public HealthResponse(HealthStatus status, String version) {
        this.status = status;
        this.version = version;
        this.components = new ArrayList<>();
        this.timestamp = Instant.now().toString();
    }

    // Getters and setters
    public HealthStatus getStatus() { return status; }
    public void setStatus(HealthStatus status) { this.status = status; }
    public String getVersion() { return version; }
    public List<ComponentHealth> getComponents() { return components; }
    public String getTimestamp() { return timestamp; }

    public Map<String, Object> toMap() {
        Map<String, Object> result = new HashMap<>();
        result.put("status", status.getValue());
        result.put("version", version);
        result.put("components", components.stream().map(ComponentHealth::toMap).toList());
        result.put("timestamp", timestamp);
        return result;
    }
}

@FunctionalInterface
interface HealthChecker {
    ComponentHealth check();
}

// -----------------------------------------------------------------------------
// Health Registry
// -----------------------------------------------------------------------------

/**
 * Manages health checks for different probes.
 *
 * <ul>
 *   <li>Liveness: Process is alive (DO NOT check external dependencies)</li>
 *   <li>Readiness: Service can handle requests (check dependencies)</li>
 *   <li>Startup: Initial setup complete (migrations, warmup)</li>
 * </ul>
 */
public class HealthRegistry {

    private final String version;
    private final Duration timeout;
    private final Map<String, HealthChecker> livenessChecks = new ConcurrentHashMap<>();
    private final Map<String, HealthChecker> readinessChecks = new ConcurrentHashMap<>();
    private final Map<String, HealthChecker> startupChecks = new ConcurrentHashMap<>();

    public HealthRegistry(String version) {
        this(version, Duration.ofSeconds(5));
    }

    public HealthRegistry(String version, Duration timeout) {
        this.version = version;
        this.timeout = timeout;
    }

    /**
     * Register a liveness check.
     *
     * <p>WARNING: Liveness checks should ONLY verify the process is alive.
     * DO NOT check external dependencies - it causes unnecessary pod restarts.</p>
     */
    public void registerLiveness(String name, HealthChecker checker) {
        livenessChecks.put(name, checker);
    }

    /**
     * Register a readiness check.
     *
     * <p>Include database, cache, and critical dependency checks here.
     * Failure removes the pod from the service load balancer.</p>
     */
    public void registerReadiness(String name, HealthChecker checker) {
        readinessChecks.put(name, checker);
    }

    /**
     * Register a startup check.
     *
     * <p>Check that initialization is complete (migrations, cache warmup).
     * Prevents liveness/readiness from running until startup passes.</p>
     */
    public void registerStartup(String name, HealthChecker checker) {
        startupChecks.put(name, checker);
    }

    private ComponentHealth runCheck(String name, HealthChecker checker) {
        long start = System.currentTimeMillis();
        try {
            CompletableFuture<ComponentHealth> future = CompletableFuture.supplyAsync(checker::check);
            ComponentHealth result = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            result.setName(name);
            result.setLatencyMs(System.currentTimeMillis() - start);
            return result;
        } catch (Exception e) {
            ComponentHealth health = new ComponentHealth(HealthStatus.UNHEALTHY, e.getMessage());
            health.setName(name);
            health.setLatencyMs(System.currentTimeMillis() - start);
            return health;
        }
    }

    private HealthResponse runChecks(Map<String, HealthChecker> checks) {
        HealthResponse response = new HealthResponse(HealthStatus.HEALTHY, version);

        if (checks.isEmpty()) {
            return response;
        }

        List<CompletableFuture<ComponentHealth>> futures = checks.entrySet().stream()
            .map(entry -> CompletableFuture.supplyAsync(() -> runCheck(entry.getKey(), entry.getValue())))
            .toList();

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();

        for (CompletableFuture<ComponentHealth> future : futures) {
            try {
                ComponentHealth health = future.get();
                response.getComponents().add(health);

                if (health.getStatus() == HealthStatus.UNHEALTHY) {
                    response.setStatus(HealthStatus.UNHEALTHY);
                } else if (health.getStatus() == HealthStatus.DEGRADED
                        && response.getStatus() == HealthStatus.HEALTHY) {
                    response.setStatus(HealthStatus.DEGRADED);
                }
            } catch (Exception ignored) {
            }
        }

        return response;
    }

    public HealthResponse checkLiveness() {
        return runChecks(livenessChecks);
    }

    public HealthResponse checkReadiness() {
        return runChecks(readinessChecks);
    }

    public HealthResponse checkStartup() {
        return runChecks(startupChecks);
    }
}

// -----------------------------------------------------------------------------
// Common Health Checkers
// -----------------------------------------------------------------------------

class HealthCheckers {

    /**
     * Create a basic liveness check.
     *
     * <p>This should ALWAYS return healthy unless the process is deadlocked.
     * DO NOT add external dependency checks to liveness.</p>
     */
    public static HealthChecker process() {
        return () -> new ComponentHealth(HealthStatus.HEALTHY);
    }

    /**
     * Create a health checker for a JDBC DataSource.
     */
    public static HealthChecker database(DataSource dataSource) {
        return () -> {
            try (Connection conn = dataSource.getConnection()) {
                conn.createStatement().execute("SELECT 1");
                return new ComponentHealth(HealthStatus.HEALTHY);
            } catch (Exception e) {
                return new ComponentHealth(HealthStatus.UNHEALTHY, e.getMessage());
            }
        };
    }

    /**
     * Create a health checker for Jedis pool.
     */
    public static HealthChecker redis(Object jedisPool) {
        return () -> {
            try {
                // Using reflection to avoid hard dependency
                var getResource = jedisPool.getClass().getMethod("getResource");
                try (var jedis = (AutoCloseable) getResource.invoke(jedisPool)) {
                    var ping = jedis.getClass().getMethod("ping");
                    String result = (String) ping.invoke(jedis);
                    if ("PONG".equals(result)) {
                        return new ComponentHealth(HealthStatus.HEALTHY);
                    }
                    return new ComponentHealth(HealthStatus.UNHEALTHY, "Unexpected ping response: " + result);
                }
            } catch (Exception e) {
                return new ComponentHealth(HealthStatus.UNHEALTHY, e.getMessage());
            }
        };
    }

    /**
     * Create a health checker for an HTTP endpoint.
     */
    public static HealthChecker http(String url) {
        return http(url, Duration.ofSeconds(5));
    }

    public static HealthChecker http(String url, Duration timeout) {
        HttpClient client = HttpClient.newBuilder()
            .connectTimeout(timeout)
            .build();

        return () -> {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(timeout)
                    .GET()
                    .build();

                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    return new ComponentHealth(HealthStatus.HEALTHY)
                        .withDetail("status_code", response.statusCode());
                }

                return new ComponentHealth(HealthStatus.UNHEALTHY, "Unhealthy status: " + response.statusCode())
                    .withDetail("status_code", response.statusCode());
            } catch (Exception e) {
                return new ComponentHealth(HealthStatus.UNHEALTHY, e.getMessage());
            }
        };
    }

    /**
     * Create a health checker from a boolean supplier.
     */
    public static HealthChecker fromSupplier(Supplier<Boolean> supplier, String unhealthyMessage) {
        return () -> {
            if (supplier.get()) {
                return new ComponentHealth(HealthStatus.HEALTHY);
            }
            return new ComponentHealth(HealthStatus.UNHEALTHY, unhealthyMessage);
        };
    }

    /**
     * Create a memory usage health checker.
     */
    public static HealthChecker memory(double thresholdRatio) {
        return () -> {
            Runtime runtime = Runtime.getRuntime();
            long maxMemory = runtime.maxMemory();
            long usedMemory = runtime.totalMemory() - runtime.freeMemory();
            double ratio = (double) usedMemory / maxMemory;

            ComponentHealth health;
            if (ratio >= thresholdRatio) {
                health = new ComponentHealth(HealthStatus.UNHEALTHY,
                    String.format("Memory usage %.1f%% exceeds threshold", ratio * 100));
            } else {
                health = new ComponentHealth(HealthStatus.HEALTHY);
            }

            return health
                .withDetail("used_mb", usedMemory / 1024 / 1024)
                .withDetail("max_mb", maxMemory / 1024 / 1024)
                .withDetail("ratio", String.format("%.3f", ratio));
        };
    }
}

// -----------------------------------------------------------------------------
// Spring Boot Integration (Optional)
// -----------------------------------------------------------------------------

/*
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {

    private final HealthRegistry health;

    public HealthController(HealthRegistry health) {
        this.health = health;
    }

    @GetMapping("/healthz")
    public ResponseEntity<Map<String, Object>> liveness() {
        HealthResponse response = health.checkLiveness();
        int status = response.getStatus() == HealthStatus.UNHEALTHY ? 503 : 200;
        return ResponseEntity.status(status).body(response.toMap());
    }

    @GetMapping("/readyz")
    public ResponseEntity<Map<String, Object>> readiness() {
        HealthResponse response = health.checkReadiness();
        int status = response.getStatus() == HealthStatus.UNHEALTHY ? 503 : 200;
        return ResponseEntity.status(status).body(response.toMap());
    }

    @GetMapping("/startupz")
    public ResponseEntity<Map<String, Object>> startup() {
        HealthResponse response = health.checkStartup();
        int status = response.getStatus() == HealthStatus.UNHEALTHY ? 503 : 200;
        return ResponseEntity.status(status).body(response.toMap());
    }
}
*/

// -----------------------------------------------------------------------------
// Usage Example
// -----------------------------------------------------------------------------

/*
@Configuration
public class HealthConfig {

    @Bean
    public HealthRegistry healthRegistry(DataSource dataSource) {
        HealthRegistry health = new HealthRegistry("1.0.0");

        // Liveness: Only process health - DO NOT check external deps
        health.registerLiveness("process", HealthCheckers.process());

        // Readiness: All dependencies required for traffic
        health.registerReadiness("database", HealthCheckers.database(dataSource));
        health.registerReadiness("redis", HealthCheckers.redis(jedisPool));
        health.registerReadiness("memory", HealthCheckers.memory(0.9));

        // Startup: One-time initialization
        health.registerStartup("migrations", HealthCheckers.fromSupplier(
            () -> migrationsComplete,
            "Migrations pending"
        ));

        return health;
    }

    @Bean
    public HealthController healthController(HealthRegistry health) {
        return new HealthController(health);
    }
}

// Endpoints created:
// GET /healthz  - Kubernetes liveness probe
// GET /readyz   - Kubernetes readiness probe
// GET /startupz - Kubernetes startup probe
*/
