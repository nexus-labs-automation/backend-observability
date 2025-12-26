# Backend Observability References

Organized by topic. **Load only what's needed.**

## Methodology (`methodology/`)
| File | Size | Purpose |
|------|------|---------|
| `instrumentation-checklist.md` | 8KB | What to instrument first |
| `sli-slo-framework.md` | 12KB | SLI/SLO design patterns |
| `use-methodology.md` | 10KB | RED/USE methodologies |

## Platforms (`platforms/`)
Language-specific instrumentation guides.

| Platform | Size | Focus |
|----------|------|-------|
| `go/README.md` | 10KB | Go + OTel |
| `python/README.md` | 14KB | Python + FastAPI/Django |
| `nodejs/README.md` | 15KB | Node.js + Express/Fastify |
| `java/README.md` | 16KB | Java/Kotlin + Spring |
| `rust/README.md` | 14KB | Rust + Tokio |
| `dotnet/README.md` | 17KB | .NET + ASP.NET Core |

## Vendors (`vendors/`)
SDK-specific configuration.

| Vendor | Size |
|--------|------|
| `datadog/README.md` | 10KB |
| `grafana/README.md` | 12KB |
| `aws-cloudwatch/README.md` | 11KB |
| `prometheus/README.md` | 9KB |
| `honeycomb/README.md` | 8KB |
| `newrelic/README.md` | 9KB |

## Patterns (`patterns/`)
Resilience and performance patterns.

| Pattern | Size | Purpose |
|---------|------|---------|
| `circuit-breaker.md` | 12KB | Fault isolation |
| `retry-backoff.md` | 11KB | Retry strategies |
| `timeout.md` | 10KB | Timeout patterns |
| `bulkhead.md` | 13KB | Resource isolation |
| `rate-limiting.md` | 20KB ⚠️ | Rate limiting (large) |

## Detection (`detection/`)
Codebase analysis helpers.

| File | Size | Purpose |
|------|------|---------|
| `framework-detection.md` | 3KB | Detect framework |
| `telemetry-detection.md` | 4KB | Find existing SDKs |

## Anti-Patterns
| File | Size |
|------|------|
| `anti-patterns.md` | 10KB |
| `anti-patterns/*.md` | 2-4KB each |
