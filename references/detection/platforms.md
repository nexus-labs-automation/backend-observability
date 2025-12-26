# Platform Detection Patterns

Detect backend platform by file indicators.

## Go
- `go.mod`, `go.sum`
- `*.go` files
- `main.go`, `cmd/*/main.go`

## Python
- `pyproject.toml`, `requirements.txt`, `setup.py`
- `*.py` files
- `app.py`, `main.py`, `wsgi.py`, `asgi.py`

## Node.js/TypeScript
- `package.json` (check for node/typescript)
- `tsconfig.json`
- `*.ts`, `*.js` files
- `index.ts`, `server.ts`, `app.ts`

## Java/Kotlin
- `pom.xml`, `build.gradle`, `build.gradle.kts`
- `*.java`, `*.kt` files
- `Application.java`, `*Application.kt`

## Rust
- `Cargo.toml`, `Cargo.lock`
- `*.rs` files
- `main.rs`, `lib.rs`

## .NET
- `*.csproj`, `*.sln`
- `*.cs` files
- `Program.cs`, `Startup.cs`

## Monorepo Detection

If multiple platforms detected:
1. Check for `services/`, `apps/`, `packages/` directories
2. Each subdirectory may be a separate service
3. Prompt user to specify target: `/instrument --path=./services/api`
