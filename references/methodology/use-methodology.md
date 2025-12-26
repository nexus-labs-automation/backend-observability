# USE Methodology

The USE method focuses on **resource utilization** - ideal for databases, caches, queues, and infrastructure.

## The Three Signals

### Utilization
**What:** Percentage of resource capacity being used

**Why:** Predict when resources will be exhausted

**Metrics by Resource:**

```promql
# CPU utilization
100 - (avg(rate(node_cpu_seconds_total{mode="idle"}[5m])) * 100)

# Memory utilization
(node_memory_MemTotal_bytes - node_memory_MemAvailable_bytes)
/ node_memory_MemTotal_bytes * 100

# Disk utilization
(node_filesystem_size_bytes - node_filesystem_avail_bytes)
/ node_filesystem_size_bytes * 100

# Database connection pool
pg_stat_activity_count / pg_settings_max_connections * 100

# Thread pool utilization
thread_pool_active / thread_pool_max * 100
```

**Key Questions:**
- How much capacity is in use?
- When will we hit limits?
- Is utilization evenly distributed?

---

### Saturation
**What:** Work queued or waiting because resource is busy

**Why:** Indicates resource is overloaded even if utilization looks OK

**Metrics by Resource:**

```promql
# CPU saturation (load average vs cores)
node_load1 / count(node_cpu_seconds_total{mode="idle"})

# Memory saturation (swap usage)
node_memory_SwapCached_bytes / node_memory_SwapTotal_bytes

# Disk I/O saturation (queue depth)
rate(node_disk_io_time_weighted_seconds_total[5m])

# Database connection queue
pg_stat_activity_waiting_count

# Thread pool queue depth
thread_pool_queue_size

# Network saturation
rate(node_network_transmit_drop_total[5m])
```

**Key Questions:**
- Is work being queued?
- Are requests waiting for resources?
- Is there backpressure building?

---

### Errors
**What:** Error events from the resource

**Why:** Direct indicator of resource health

**Metrics by Resource:**

```promql
# Disk errors
rate(node_disk_io_errors_total[5m])

# Network errors
rate(node_network_receive_errs_total[5m]) + rate(node_network_transmit_errs_total[5m])

# Database errors
rate(pg_stat_database_conflicts[5m])

# OOM kills
rate(node_vmstat_oom_kill[5m])

# Connection errors
rate(connection_errors_total[5m])
```

**Key Questions:**
- Are there hardware or software errors?
- Are errors increasing over time?
- Are errors correlated with saturation?

---

## Resource Checklist

### Database (PostgreSQL/MySQL)
| Signal | Metric | Warning | Critical |
|--------|--------|---------|----------|
| Utilization | Connection pool % | >70% | >90% |
| Utilization | Disk space % | >80% | >95% |
| Saturation | Waiting queries | >10 | >50 |
| Saturation | Replication lag | >1s | >10s |
| Errors | Query errors/s | >1 | >10 |

### Cache (Redis/Memcached)
| Signal | Metric | Warning | Critical |
|--------|--------|---------|----------|
| Utilization | Memory % | >80% | >95% |
| Utilization | Connection % | >70% | >90% |
| Saturation | Evictions/s | increasing | high |
| Errors | Connection errors | >0 | >10/s |

### Queue (Kafka/RabbitMQ)
| Signal | Metric | Warning | Critical |
|--------|--------|---------|----------|
| Utilization | Disk % | >70% | >90% |
| Utilization | Memory % | >80% | >95% |
| Saturation | Consumer lag | >1000 | >10000 |
| Saturation | Queue depth | increasing | >10000 |
| Errors | Failed messages | >0 | >100/s |

### Compute (CPU/Memory)
| Signal | Metric | Warning | Critical |
|--------|--------|---------|----------|
| Utilization | CPU % | >80% | >95% |
| Utilization | Memory % | >85% | >95% |
| Saturation | Load average | >cores | >cores*2 |
| Saturation | Swap usage | >10% | >50% |
| Errors | OOM kills | >0 | any |

---

## Dashboard Layout

```
┌─────────────────────────────────────────────────────────────┐
│                  RESOURCE: PostgreSQL Primary                │
├─────────────────────┬─────────────────────┬─────────────────┤
│   UTILIZATION       │   SATURATION        │   ERRORS        │
│   ═══════════       │   ══════════        │   ══════        │
│   Connections: 68%  │   Waiting: 3        │   Errors: 0     │
│   Disk: 45%         │   Repl Lag: 0.2s    │   Conflicts: 0  │
│   Memory: 72%       │   Lock waits: 1     │                 │
├─────────────────────┴─────────────────────┴─────────────────┤
│   CONNECTION POOL UTILIZATION                               │
│   ┌───────────────────────────────────────────────────────┐ │
│   │ ████████████████████████████░░░░░░░░░░░░ 68/100       │ │
│   └───────────────────────────────────────────────────────┘ │
├─────────────────────────────────────────────────────────────┤
│   SATURATION OVER TIME                                      │
│   ┌───────────────────────────────────────────────────────┐ │
│   │ Waiting ──  Lock Waits ──                             │ │
│   │    ╭──╮                                               │ │
│   │ ───╯  ╰─────────────────────────────                  │ │
│   └───────────────────────────────────────────────────────┘ │
├─────────────────────────────────────────────────────────────┤
│   TOP QUERIES BY TIME                                       │
│   SELECT * FROM orders WHERE... │ 234ms │ 1.2k calls       │
│   UPDATE users SET...           │ 156ms │ 800 calls        │
│   INSERT INTO events...         │ 45ms  │ 5k calls         │
└─────────────────────────────────────────────────────────────┘
```

---

## Alerting Rules

```yaml
groups:
- name: use_alerts
  rules:
  # High utilization
  - alert: HighConnectionPoolUtilization
    expr: pg_stat_activity_count / pg_settings_max_connections > 0.8
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "Database connection pool at {{ $value | humanizePercentage }}"

  # Saturation warning
  - alert: DatabaseSaturation
    expr: pg_stat_activity_waiting_count > 10
    for: 2m
    labels:
      severity: warning
    annotations:
      summary: "{{ $value }} queries waiting on database"

  # Replication lag
  - alert: ReplicationLag
    expr: pg_replication_lag_seconds > 10
    for: 1m
    labels:
      severity: critical
    annotations:
      summary: "Database replication lag at {{ $value }}s"

  # Queue saturation
  - alert: KafkaConsumerLag
    expr: kafka_consumer_group_lag > 10000
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "Kafka consumer lag at {{ $value }} messages"
```

---

## USE + RED Combined

For most services, combine both methods:

```
┌─────────────────────────────────────────────────────────────┐
│                    API Service Dashboard                     │
├─────────────────────────────────────────────────────────────┤
│   RED (Request Health)                                       │
│   Rate: 1.2k/s  │  Errors: 0.1%  │  Duration p95: 120ms     │
├─────────────────────────────────────────────────────────────┤
│   USE (Resource Health)                                      │
│   ┌─────────────┬─────────────┬─────────────┬─────────────┐ │
│   │   CPU       │   Memory    │   DB Pool   │   Redis     │ │
│   │   U: 45%    │   U: 68%    │   U: 72%    │   U: 55%    │ │
│   │   S: 0.8    │   S: 0%     │   S: 3 wait │   S: 0      │ │
│   │   E: 0      │   E: 0      │   E: 0      │   E: 0      │ │
│   └─────────────┴─────────────┴─────────────┴─────────────┘ │
└─────────────────────────────────────────────────────────────┘
```

---

## When to Use USE

**Best for:**
- Databases and connection pools
- Caches (Redis, Memcached)
- Message queues (Kafka, RabbitMQ, SQS)
- Infrastructure (CPU, memory, disk, network)
- Thread pools and worker pools

**Not ideal for:**
- Request-driven services (use RED)
- User-facing latency concerns

---

## Related

- `red-methodology.md` - For request-driven services
- `four-golden-signals.md` - Combined approach
- `../patterns/circuit-breaker.md` - Protecting against saturated dependencies
