package com.example.observability;

import io.micrometer.core.instrument.*;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.semconv.trace.attributes.SemanticAttributes;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Observability middleware components for Java/Spring applications.
 *
 * Usage with Spring Boot:
 *
 * <pre>
 * @Configuration
 * public class WebConfig {
 *     @Bean
 *     public FilterRegistrationBean<RequestIdFilter> requestIdFilter() {
 *         FilterRegistrationBean<RequestIdFilter> registration = new FilterRegistrationBean<>();
 *         registration.setFilter(new RequestIdFilter());
 *         registration.setOrder(1);
 *         return registration;
 *     }
 *
 *     @Bean
 *     public FilterRegistrationBean<TracingFilter> tracingFilter() {
 *         FilterRegistrationBean<TracingFilter> registration = new FilterRegistrationBean<>();
 *         registration.setFilter(new TracingFilter("my-service"));
 *         registration.setOrder(2);
 *         return registration;
 *     }
 * }
 * </pre>
 */
public class Middleware {

    private static final Logger log = LoggerFactory.getLogger(Middleware.class);

    // -----------------------------------------------------------------------------
    // Constants
    // -----------------------------------------------------------------------------

    public static final String REQUEST_ID_HEADER = "X-Request-ID";
    public static final String TRACE_ID_HEADER = "X-Trace-ID";
    public static final String REQUEST_ID_ATTRIBUTE = "requestId";
    public static final String START_TIME_ATTRIBUTE = "startTime";

    // -----------------------------------------------------------------------------
    // Request ID Filter
    // -----------------------------------------------------------------------------

    public static class RequestIdFilter implements Filter {

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {

            HttpServletRequest httpRequest = (HttpServletRequest) request;
            HttpServletResponse httpResponse = (HttpServletResponse) response;

            // Extract or generate request ID
            String requestId = httpRequest.getHeader(REQUEST_ID_HEADER);
            if (requestId == null || requestId.isEmpty()) {
                requestId = UUID.randomUUID().toString();
            }

            // Store in request and MDC
            httpRequest.setAttribute(REQUEST_ID_ATTRIBUTE, requestId);
            httpRequest.setAttribute(START_TIME_ATTRIBUTE, Instant.now());
            MDC.put("requestId", requestId);

            // Add to response
            httpResponse.setHeader(REQUEST_ID_HEADER, requestId);

            try {
                chain.doFilter(request, response);
            } finally {
                MDC.remove("requestId");
            }
        }
    }

    // -----------------------------------------------------------------------------
    // Tracing Filter
    // -----------------------------------------------------------------------------

    public static class TracingFilter implements Filter {

        private final Tracer tracer;
        private final Set<String> skipPaths;

        public TracingFilter(String serviceName) {
            this(serviceName, Set.of("/health", "/ready", "/metrics", "/actuator/health"));
        }

        public TracingFilter(String serviceName, Set<String> skipPaths) {
            this.tracer = GlobalOpenTelemetry.getTracer(serviceName);
            this.skipPaths = skipPaths;
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {

            HttpServletRequest httpRequest = (HttpServletRequest) request;
            HttpServletResponse httpResponse = (HttpServletResponse) response;

            // Skip configured paths
            if (skipPaths.contains(httpRequest.getRequestURI())) {
                chain.doFilter(request, response);
                return;
            }

            // Extract trace context
            Context extractedContext = GlobalOpenTelemetry.getPropagators()
                    .getTextMapPropagator()
                    .extract(Context.current(), httpRequest, new HttpServletRequestGetter());

            // Start span
            String spanName = httpRequest.getMethod() + " " + getRoutePattern(httpRequest);
            Span span = tracer.spanBuilder(spanName)
                    .setParent(extractedContext)
                    .setSpanKind(SpanKind.SERVER)
                    .setAttribute(SemanticAttributes.HTTP_METHOD, httpRequest.getMethod())
                    .setAttribute(SemanticAttributes.HTTP_URL, httpRequest.getRequestURL().toString())
                    .setAttribute(SemanticAttributes.HTTP_SCHEME, httpRequest.getScheme())
                    .setAttribute(SemanticAttributes.NET_HOST_NAME, httpRequest.getServerName())
                    .setAttribute(SemanticAttributes.HTTP_ROUTE, getRoutePattern(httpRequest))
                    .startSpan();

            // Add request ID to span
            String requestId = (String) httpRequest.getAttribute(REQUEST_ID_ATTRIBUTE);
            if (requestId != null) {
                span.setAttribute("request.id", requestId);
            }

            // Add trace ID to response and MDC
            String traceId = span.getSpanContext().getTraceId();
            httpResponse.setHeader(TRACE_ID_HEADER, traceId);
            MDC.put("traceId", traceId);
            MDC.put("spanId", span.getSpanContext().getSpanId());

            try (var scope = span.makeCurrent()) {
                chain.doFilter(request, response);

                // Record response status
                span.setAttribute(SemanticAttributes.HTTP_STATUS_CODE, httpResponse.getStatus());

                if (httpResponse.getStatus() >= 400) {
                    span.setStatus(StatusCode.ERROR);
                }
            } catch (Exception e) {
                span.recordException(e);
                span.setStatus(StatusCode.ERROR, e.getMessage());
                throw e;
            } finally {
                span.end();
                MDC.remove("traceId");
                MDC.remove("spanId");
            }
        }

        private String getRoutePattern(HttpServletRequest request) {
            // Try to get the pattern from Spring's HandlerMapping
            Object pattern = request.getAttribute(
                    "org.springframework.web.servlet.HandlerMapping.bestMatchingPattern");
            if (pattern != null) {
                return pattern.toString();
            }
            return request.getRequestURI();
        }
    }

    // -----------------------------------------------------------------------------
    // Metrics Filter
    // -----------------------------------------------------------------------------

    public static class MetricsFilter implements Filter {

        private final MeterRegistry registry;
        private final Set<String> skipPaths;
        private final Timer requestTimer;
        private final Counter requestCounter;
        private final DistributionSummary responseSize;

        public MetricsFilter(MeterRegistry registry) {
            this(registry, Set.of("/health", "/ready", "/metrics", "/actuator/health"));
        }

        public MetricsFilter(MeterRegistry registry, Set<String> skipPaths) {
            this.registry = registry;
            this.skipPaths = skipPaths;

            this.requestTimer = Timer.builder("http.request.duration")
                    .description("HTTP request duration")
                    .publishPercentiles(0.5, 0.95, 0.99)
                    .register(registry);

            this.requestCounter = Counter.builder("http.requests.total")
                    .description("Total HTTP requests")
                    .register(registry);

            this.responseSize = DistributionSummary.builder("http.response.size")
                    .description("HTTP response size")
                    .baseUnit("bytes")
                    .register(registry);
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {

            HttpServletRequest httpRequest = (HttpServletRequest) request;
            HttpServletResponse httpResponse = (HttpServletResponse) response;

            // Skip configured paths
            if (skipPaths.contains(httpRequest.getRequestURI())) {
                chain.doFilter(request, response);
                return;
            }

            Instant start = Instant.now();

            try {
                chain.doFilter(request, response);
            } finally {
                Duration duration = Duration.between(start, Instant.now());
                String route = getRoutePattern(httpRequest);
                String statusCode = getStatusCodeGroup(httpResponse.getStatus());

                // Record metrics with tags
                Timer.builder("http.request.duration")
                        .tag("method", httpRequest.getMethod())
                        .tag("route", route)
                        .tag("status_code", statusCode)
                        .register(registry)
                        .record(duration);

                Counter.builder("http.requests.total")
                        .tag("method", httpRequest.getMethod())
                        .tag("route", route)
                        .tag("status_code", statusCode)
                        .register(registry)
                        .increment();
            }
        }

        private String getRoutePattern(HttpServletRequest request) {
            Object pattern = request.getAttribute(
                    "org.springframework.web.servlet.HandlerMapping.bestMatchingPattern");
            if (pattern != null) {
                return pattern.toString();
            }
            return request.getRequestURI();
        }

        private String getStatusCodeGroup(int status) {
            if (status >= 200 && status < 300) return "2xx";
            if (status >= 300 && status < 400) return "3xx";
            if (status >= 400 && status < 500) return "4xx";
            if (status >= 500) return "5xx";
            return "unknown";
        }
    }

    // -----------------------------------------------------------------------------
    // Logging Filter
    // -----------------------------------------------------------------------------

    public static class LoggingFilter implements Filter {

        private final Set<String> skipPaths;
        private final long slowRequestThreshold;

        public LoggingFilter() {
            this(Set.of("/health", "/ready"), 1000);
        }

        public LoggingFilter(Set<String> skipPaths, long slowRequestThresholdMs) {
            this.skipPaths = skipPaths;
            this.slowRequestThreshold = slowRequestThresholdMs;
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {

            HttpServletRequest httpRequest = (HttpServletRequest) request;
            HttpServletResponse httpResponse = (HttpServletResponse) response;

            // Skip configured paths
            if (skipPaths.contains(httpRequest.getRequestURI())) {
                chain.doFilter(request, response);
                return;
            }

            Instant start = (Instant) httpRequest.getAttribute(START_TIME_ATTRIBUTE);
            if (start == null) {
                start = Instant.now();
            }

            try {
                chain.doFilter(request, response);
            } finally {
                long duration = Duration.between(start, Instant.now()).toMillis();
                int status = httpResponse.getStatus();

                // Log based on status and duration
                if (status >= 500) {
                    log.error("HTTP {} {} - {} ({}ms)",
                            httpRequest.getMethod(),
                            httpRequest.getRequestURI(),
                            status,
                            duration);
                } else if (status >= 400) {
                    log.warn("HTTP {} {} - {} ({}ms)",
                            httpRequest.getMethod(),
                            httpRequest.getRequestURI(),
                            status,
                            duration);
                } else if (duration > slowRequestThreshold) {
                    log.warn("HTTP {} {} - {} ({}ms) [SLOW]",
                            httpRequest.getMethod(),
                            httpRequest.getRequestURI(),
                            status,
                            duration);
                } else {
                    log.info("HTTP {} {} - {} ({}ms)",
                            httpRequest.getMethod(),
                            httpRequest.getRequestURI(),
                            status,
                            duration);
                }
            }
        }
    }

    // -----------------------------------------------------------------------------
    // Exception Handler
    // -----------------------------------------------------------------------------

    public static class ExceptionHandlerFilter implements Filter {

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {

            HttpServletRequest httpRequest = (HttpServletRequest) request;
            HttpServletResponse httpResponse = (HttpServletResponse) response;

            try {
                chain.doFilter(request, response);
            } catch (Exception e) {
                // Record exception in current span
                Span span = Span.current();
                span.recordException(e);
                span.setStatus(StatusCode.ERROR, e.getMessage());

                String requestId = (String) httpRequest.getAttribute(REQUEST_ID_ATTRIBUTE);
                String traceId = span.getSpanContext().getTraceId();

                log.error("Unhandled exception - requestId: {}, traceId: {}",
                        requestId, traceId, e);

                // Return error response
                httpResponse.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
                httpResponse.setContentType("application/json");
                httpResponse.getWriter().write(String.format(
                        "{\"error\":\"Internal Server Error\",\"trace_id\":\"%s\",\"request_id\":\"%s\"}",
                        traceId, requestId
                ));
            }
        }
    }

    // -----------------------------------------------------------------------------
    // Spring Interceptor (Alternative to Filter)
    // -----------------------------------------------------------------------------

    public static class TracingInterceptor implements org.springframework.web.servlet.HandlerInterceptor {

        private final Tracer tracer;
        private final ThreadLocal<Span> spanHolder = new ThreadLocal<>();

        public TracingInterceptor(String serviceName) {
            this.tracer = GlobalOpenTelemetry.getTracer(serviceName);
        }

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            // Extract and start span
            Context extractedContext = GlobalOpenTelemetry.getPropagators()
                    .getTextMapPropagator()
                    .extract(Context.current(), request, new HttpServletRequestGetter());

            String spanName = request.getMethod() + " " + getRoutePattern(request);
            Span span = tracer.spanBuilder(spanName)
                    .setParent(extractedContext)
                    .setSpanKind(SpanKind.SERVER)
                    .startSpan();

            spanHolder.set(span);
            span.makeCurrent();

            return true;
        }

        @Override
        public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                     Object handler, Exception ex) {
            Span span = spanHolder.get();
            if (span != null) {
                span.setAttribute(SemanticAttributes.HTTP_STATUS_CODE, response.getStatus());

                if (ex != null) {
                    span.recordException(ex);
                    span.setStatus(StatusCode.ERROR, ex.getMessage());
                } else if (response.getStatus() >= 400) {
                    span.setStatus(StatusCode.ERROR);
                }

                span.end();
                spanHolder.remove();
            }
        }

        private String getRoutePattern(HttpServletRequest request) {
            Object pattern = request.getAttribute(
                    "org.springframework.web.servlet.HandlerMapping.bestMatchingPattern");
            if (pattern != null) {
                return pattern.toString();
            }
            return request.getRequestURI();
        }
    }

    // -----------------------------------------------------------------------------
    // Helper Classes
    // -----------------------------------------------------------------------------

    private static class HttpServletRequestGetter implements TextMapGetter<HttpServletRequest> {
        @Override
        public Iterable<String> keys(HttpServletRequest request) {
            return Collections.list(request.getHeaderNames());
        }

        @Override
        public String get(HttpServletRequest request, String key) {
            return request.getHeader(key);
        }
    }
}
