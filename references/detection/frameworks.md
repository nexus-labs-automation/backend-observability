# Framework Detection Patterns

## HTTP Frameworks

### Go
| Framework | Import Pattern |
|-----------|----------------|
| net/http | `"net/http"` (stdlib) |
| chi | `"github.com/go-chi/chi"` |
| gin | `"github.com/gin-gonic/gin"` |
| echo | `"github.com/labstack/echo"` |
| fiber | `"github.com/gofiber/fiber"` |

### Python
| Framework | Import Pattern |
|-----------|----------------|
| Flask | `from flask import Flask` |
| FastAPI | `from fastapi import FastAPI` |
| Django | `import django`, `INSTALLED_APPS` |
| Starlette | `from starlette` |

### Node.js
| Framework | Import Pattern |
|-----------|----------------|
| Express | `require('express')`, `import express` |
| Fastify | `import fastify` |
| Hono | `import { Hono }` |
| NestJS | `@nestjs/core` |
| Koa | `import Koa` |

### Java/Kotlin
| Framework | Pattern |
|-----------|---------|
| Spring Boot | `@SpringBootApplication` |
| Micronaut | `@MicronautApplication` |
| Quarkus | `@ApplicationScoped` |
| Ktor | `import io.ktor` |

### Rust
| Framework | Import Pattern |
|-----------|----------------|
| Axum | `use axum` |
| Actix | `use actix_web` |
| Rocket | `use rocket` |
| Warp | `use warp` |

### .NET
| Framework | Pattern |
|-----------|---------|
| ASP.NET Core | `Microsoft.AspNetCore` |
| Minimal APIs | `app.MapGet`, `app.MapPost` |

## Database/ORM

### Go
- database/sql: `"database/sql"`
- GORM: `"gorm.io/gorm"`
- sqlx: `"github.com/jmoiron/sqlx"`
- ent: `"entgo.io/ent"`

### Python
- SQLAlchemy: `from sqlalchemy`
- Django ORM: `from django.db`
- Tortoise: `from tortoise`

### Node.js
- Prisma: `@prisma/client`
- TypeORM: `import { Entity }`
- Drizzle: `drizzle-orm`
- Sequelize: `import { Sequelize }`

### Java/Kotlin
- JPA/Hibernate: `@Entity`, `javax.persistence`
- jOOQ: `import org.jooq`
- Exposed: `import org.jetbrains.exposed`

### Rust
- sqlx: `use sqlx`
- diesel: `use diesel`
- sea-orm: `use sea_orm`

### .NET
- EF Core: `Microsoft.EntityFrameworkCore`
- Dapper: `using Dapper`

## Message Queues

| System | Detection Patterns |
|--------|-------------------|
| Kafka | `kafka-go`, `confluent-kafka`, `kafkajs`, `spring-kafka` |
| RabbitMQ | `amqp`, `pika`, `amqplib` |
| Redis Streams | `go-redis`, `redis-py`, `ioredis` |
| AWS SQS | `aws-sdk`, `@aws-sdk/client-sqs` |
| NATS | `nats.go`, `nats-py`, `nats.js` |

## Background Jobs

| Platform | Libraries |
|----------|-----------|
| Go | asynq, machinery, gocraft/work |
| Python | Celery, RQ, Dramatiq, Huey |
| Node.js | BullMQ, Agenda, Bee-Queue |
| Java/Kotlin | Quartz, Spring Batch, Jobrunr |
| Rust | tokio::spawn, async-std |
| .NET | Hangfire, Quartz.NET |
