# Java/Kotlin Observability Guide

Comprehensive guide for instrumenting Java/Kotlin backend services with OpenTelemetry and Micrometer.

## Quick Start

### Dependencies (Gradle)

```kotlin
// build.gradle.kts
dependencies {
    // OpenTelemetry
    implementation(platform("io.opentelemetry:opentelemetry-bom:1.32.0"))
    implementation("io.opentelemetry:opentelemetry-api")
    implementation("io.opentelemetry:opentelemetry-sdk")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")
    implementation("io.opentelemetry:opentelemetry-sdk-extension-autoconfigure")

    // Auto-instrumentation agent (add to JVM args)
    // -javaagent:opentelemetry-javaagent.jar

    // Micrometer for metrics
    implementation("io.micrometer:micrometer-core:1.12.0")
    implementation("io.micrometer:micrometer-registry-prometheus:1.12.0")

    // Logging
    implementation("ch.qos.logback:logback-classic:1.4.11")
    implementation("net.logstash.logback:logstash-logback-encoder:7.4")
}
```

### Basic Setup

```java
// TracingConfig.java
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.semconv.resource.attributes.ResourceAttributes;

public class TracingConfig {

    public static OpenTelemetry initTracing() {
        Resource resource = Resource.getDefault()
            .merge(Resource.create(Attributes.of(
                ResourceAttributes.SERVICE_NAME, "my-service",
                ResourceAttributes.SERVICE_VERSION, "1.0.0",
                ResourceAttributes.DEPLOYMENT_ENVIRONMENT,
                    System.getenv().getOrDefault("ENV", "development")
            )));

        OtlpGrpcSpanExporter exporter = OtlpGrpcSpanExporter.builder()
            .setEndpoint(System.getenv().getOrDefault(
                "OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4317"))
            .build();

        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
            .setResource(resource)
            .addSpanProcessor(BatchSpanProcessor.builder(exporter).build())
            .setSampler(Sampler.parentBased(Sampler.traceIdRatioBased(0.1))) // 10%
            .build();

        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(tracerProvider)
            .setPropagators(ContextPropagators.create(
                W3CTraceContextPropagator.getInstance()))
            .buildAndRegisterGlobal();

        Runtime.getRuntime().addShutdownHook(new Thread(tracerProvider::close));

        return sdk;
    }

    public static Tracer getTracer() {
        return GlobalOpenTelemetry.getTracer("my-service");
    }
}
```

---

## Spring Boot Instrumentation

### Auto-configuration

```yaml
# application.yml
management:
  endpoints:
    web:
      exposure:
        include: health,metrics,prometheus
  metrics:
    tags:
      application: ${spring.application.name}
    distribution:
      percentiles-histogram:
        http.server.requests: true

spring:
  application:
    name: my-service
```

### Metrics Configuration

```java
// MetricsConfig.java
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class MetricsConfig {

    @Bean
    public Timer httpRequestTimer(MeterRegistry registry) {
        return Timer.builder("http.server.requests")
            .description("HTTP request duration")
            .publishPercentiles(0.5, 0.95, 0.99)
            .publishPercentileHistogram()
            .register(registry);
    }
}
```

### Custom Metrics

```java
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

@Component
public class OrderMetrics {
    private final Counter ordersCreated;
    private final Counter ordersFailed;
    private final Timer orderProcessingTime;

    public OrderMetrics(MeterRegistry registry) {
        this.ordersCreated = Counter.builder("orders.created.total")
            .description("Total orders created")
            .tag("service", "order-service")
            .register(registry);

        this.ordersFailed = Counter.builder("orders.failed.total")
            .description("Total failed orders")
            .tag("service", "order-service")
            .register(registry);

        this.orderProcessingTime = Timer.builder("orders.processing.duration")
            .description("Order processing duration")
            .publishPercentiles(0.5, 0.95, 0.99)
            .register(registry);
    }

    public void recordOrderCreated() {
        ordersCreated.increment();
    }

    public void recordOrderFailed() {
        ordersFailed.increment();
    }

    public Timer.Sample startProcessing() {
        return Timer.start();
    }

    public void recordProcessingTime(Timer.Sample sample) {
        sample.stop(orderProcessingTime);
    }
}
```

---

## Database Instrumentation

### JPA/Hibernate

```java
// HibernateMetrics.java
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jpa.HibernateMetrics;
import org.hibernate.SessionFactory;
import org.springframework.context.annotation.Configuration;

@Configuration
public class DatabaseMetricsConfig {

    public DatabaseMetricsConfig(
            SessionFactory sessionFactory,
            MeterRegistry registry) {
        new HibernateMetrics(sessionFactory, "hibernate", Tags.empty())
            .bindTo(registry);
    }
}
```

### Connection Pool Metrics (HikariCP)

```yaml
# application.yml
spring:
  datasource:
    hikari:
      pool-name: HikariPool-main
      metrics-tracker-factory: io.micrometer.core.instrument.binder.db.HikariMetricsTrackerFactory
```

### Custom Query Tracing

```java
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

@Aspect
@Component
public class RepositoryTracingAspect {

    private final Tracer tracer;

    public RepositoryTracingAspect(Tracer tracer) {
        this.tracer = tracer;
    }

    @Around("execution(* com.example..repository.*Repository.*(..))")
    public Object traceRepositoryMethod(ProceedingJoinPoint joinPoint) throws Throwable {
        String methodName = joinPoint.getSignature().getName();
        String className = joinPoint.getTarget().getClass().getSimpleName();

        Span span = tracer.spanBuilder("db." + className + "." + methodName)
            .setAttribute("db.system", "postgresql")
            .setAttribute("db.operation", methodName)
            .startSpan();

        try (Scope scope = span.makeCurrent()) {
            return joinPoint.proceed();
        } catch (Exception e) {
            span.recordException(e);
            throw e;
        } finally {
            span.end();
        }
    }
}
```

---

## Structured Logging

### Logback Configuration

```xml
<!-- logback-spring.xml -->
<configuration>
    <appender name="JSON" class="ch.qos.logback.core.ConsoleAppender">
        <encoder class="net.logstash.logback.encoder.LogstashEncoder">
            <providers>
                <timestamp/>
                <logLevel/>
                <loggerName/>
                <message/>
                <mdc/>
                <stackTrace/>
                <provider class="net.logstash.logback.composite.loggingevent.LoggingEventPatternJsonProvider">
                    <pattern>
                        {
                            "trace_id": "%X{trace_id}",
                            "span_id": "%X{span_id}"
                        }
                    </pattern>
                </provider>
            </providers>
        </encoder>
    </appender>

    <root level="INFO">
        <appender-ref ref="JSON"/>
    </root>
</configuration>
```

### MDC with Trace Context

```java
import io.opentelemetry.api.trace.Span;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

public class TraceContextFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        Span span = Span.current();
        if (span.getSpanContext().isValid()) {
            MDC.put("trace_id", span.getSpanContext().getTraceId());
            MDC.put("span_id", span.getSpanContext().getSpanId());
        }

        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.clear();
        }
    }
}
```

### Usage

```java
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
public class OrderService {
    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    public Order createOrder(CreateOrderRequest request) {
        // Parameterized logging - NOT string concatenation
        log.info("Creating order for user: {}, items: {}",
            request.getUserId(), request.getItems().size());

        // Include context as structured fields
        MDC.put("user_id", request.getUserId());
        MDC.put("order_total", String.valueOf(request.getTotal()));

        try {
            // Process order
            return order;
        } finally {
            MDC.remove("user_id");
            MDC.remove("order_total");
        }
    }
}
```

---

## Error Handling

```java
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component
public class ErrorHandler {
    private static final Logger log = LoggerFactory.getLogger(ErrorHandler.class);
    private final Counter errorsTotal;

    public ErrorHandler(MeterRegistry registry) {
        this.errorsTotal = Counter.builder("errors.total")
            .description("Total errors")
            .register(registry);
    }

    public void captureError(Exception error, String job, String step) {
        Span span = Span.current();

        String errorType = error.getClass().getSimpleName();

        span.recordException(error, Attributes.of(
            AttributeKey.stringKey("error.type"), errorType,
            AttributeKey.stringKey("job.name"), job,
            AttributeKey.stringKey("job.step"), step
        ));
        span.setStatus(StatusCode.ERROR, error.getMessage());

        log.error("Operation failed - job: {}, step: {}, error: {}",
            job, step, error.getMessage(), error);

        errorsTotal.increment(Tags.of(
            "error_type", errorType,
            "job", job,
            "step", step
        ));
    }
}
```

---

## Health Checks

```java
import org.springframework.boot.actuate.health.*;
import org.springframework.stereotype.Component;

@Component
public class DatabaseHealthIndicator implements HealthIndicator {

    private final DataSource dataSource;

    public DatabaseHealthIndicator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public Health health() {
        try (Connection conn = dataSource.getConnection()) {
            if (conn.isValid(2)) {
                return Health.up()
                    .withDetail("database", "PostgreSQL")
                    .build();
            }
        } catch (SQLException e) {
            return Health.down()
                .withDetail("error", e.getMessage())
                .build();
        }
        return Health.down().build();
    }
}

@Component
public class RedisHealthIndicator implements HealthIndicator {

    private final RedisTemplate<String, String> redisTemplate;

    @Override
    public Health health() {
        try {
            String result = redisTemplate.getConnectionFactory()
                .getConnection()
                .ping();
            if ("PONG".equals(result)) {
                return Health.up().build();
            }
        } catch (Exception e) {
            return Health.down()
                .withDetail("error", e.getMessage())
                .build();
        }
        return Health.down().build();
    }
}
```

### Custom Health Groups

```yaml
# application.yml
management:
  endpoint:
    health:
      show-details: always
      probes:
        enabled: true
      group:
        liveness:
          include: livenessState
        readiness:
          include: readinessState, db, redis
```

---

## Kotlin Extensions

```kotlin
// TracingExtensions.kt
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context

inline fun <T> Tracer.withSpan(
    name: String,
    attributes: Map<String, String> = emptyMap(),
    block: (Span) -> T
): T {
    val span = spanBuilder(name).apply {
        attributes.forEach { (key, value) ->
            setAttribute(key, value)
        }
    }.startSpan()

    return try {
        span.makeCurrent().use {
            block(span)
        }
    } catch (e: Exception) {
        span.recordException(e)
        span.setStatus(StatusCode.ERROR, e.message)
        throw e
    } finally {
        span.end()
    }
}

// Usage
tracer.withSpan("process.order", mapOf("order_id" to orderId)) { span ->
    // Process order
}
```

### Coroutine Support

```kotlin
// CoroutineTracingExtensions.kt
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.withContext

suspend inline fun <T> withTracingContext(
    otelContext: Context = Context.current(),
    crossinline block: suspend () -> T
): T = withContext(otelContext.asContextElement()) {
    block()
}

// Usage
suspend fun processOrder(orderId: String) {
    val span = tracer.spanBuilder("process.order").startSpan()
    try {
        withTracingContext(Context.current().with(span)) {
            // Async operations preserve trace context
            val order = orderRepository.findById(orderId)
            val payment = paymentService.process(order)
        }
    } finally {
        span.end()
    }
}
```

---

## Anti-Patterns to Avoid

### 1. String Concatenation in Logs
```java
// BAD: String concatenation
log.info("Processing order " + orderId + " for user " + userId);

// GOOD: Parameterized logging
log.info("Processing order {} for user {}", orderId, userId);
```

### 2. High Cardinality Tags
```java
// BAD: User ID as tag
Counter.builder("http.requests")
    .tag("user_id", userId)  // Explodes cardinality!
    .register(registry);

// GOOD: Use span attributes for high cardinality
span.setAttribute("user.id", userId);
```

### 3. Blocking in Instrumentation
```java
// BAD: Blocking metrics export
registry.publish();  // In request path

// GOOD: Async export with scrape endpoint
// Prometheus scrapes /actuator/prometheus
```

### 4. Thread Pool Exhaustion
```java
// BAD: Creating threads in instrumentation
new Thread(() -> sendMetrics()).start();

// GOOD: Use shared executor
executorService.submit(() -> sendMetrics());
```

---

## Full Example

See `templates/java/Middleware.java` for a complete implementation.

## Related

- `../vendors/datadog/java.md` - Datadog-specific setup
- `../vendors/grafana/java.md` - Prometheus/Grafana setup
- `../../patterns/circuit-breaker.md` - Resilience patterns
