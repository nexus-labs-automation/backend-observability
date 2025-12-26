package com.example.observability;

import io.micrometer.core.instrument.*;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Scope;
import io.opentelemetry.semconv.trace.attributes.SemanticAttributes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Database observability utilities for Java applications.
 *
 * Usage:
 *
 * <pre>
 * // Wrap DataSource
 * DataSource tracedDs = new TracedDataSource(originalDs, meterRegistry, "my-service", "users-db");
 *
 * // Or use TracedJdbcTemplate with Spring
 * JdbcTemplate jdbc = new JdbcTemplate(tracedDs);
 * </pre>
 */
public class Database {

    private static final Logger log = LoggerFactory.getLogger(Database.class);
    private static final Pattern OPERATION_PATTERN = Pattern.compile(
            "^\\s*(SELECT|INSERT|UPDATE|DELETE|CREATE|DROP|ALTER|TRUNCATE)",
            Pattern.CASE_INSENSITIVE
    );

    // -----------------------------------------------------------------------------
    // Traced DataSource
    // -----------------------------------------------------------------------------

    public static class TracedDataSource implements DataSource {

        private final DataSource delegate;
        private final MeterRegistry registry;
        private final Tracer tracer;
        private final String databaseName;
        private final String databaseSystem;
        private final Duration slowQueryThreshold;

        // Metrics
        private final Timer queryTimer;
        private final Counter queryCounter;
        private final Counter slowQueryCounter;
        private final Gauge poolActiveConnections;
        private final Gauge poolIdleConnections;

        public TracedDataSource(DataSource delegate, MeterRegistry registry,
                                 String serviceName, String databaseName) {
            this(delegate, registry, serviceName, databaseName, "postgresql", Duration.ofMillis(100));
        }

        public TracedDataSource(DataSource delegate, MeterRegistry registry,
                                 String serviceName, String databaseName,
                                 String databaseSystem, Duration slowQueryThreshold) {
            this.delegate = delegate;
            this.registry = registry;
            this.tracer = GlobalOpenTelemetry.getTracer(serviceName);
            this.databaseName = databaseName;
            this.databaseSystem = databaseSystem;
            this.slowQueryThreshold = slowQueryThreshold;

            // Initialize metrics
            this.queryTimer = Timer.builder("db.query.duration")
                    .description("Database query duration")
                    .tag("database", databaseName)
                    .publishPercentiles(0.5, 0.95, 0.99)
                    .register(registry);

            this.queryCounter = Counter.builder("db.queries.total")
                    .description("Total database queries")
                    .tag("database", databaseName)
                    .register(registry);

            this.slowQueryCounter = Counter.builder("db.slow.queries.total")
                    .description("Total slow database queries")
                    .tag("database", databaseName)
                    .register(registry);

            // Pool metrics (if HikariCP)
            this.poolActiveConnections = Gauge.builder("db.pool.active", delegate,
                    ds -> getHikariMetric(ds, "ActiveConnections"))
                    .tag("database", databaseName)
                    .register(registry);

            this.poolIdleConnections = Gauge.builder("db.pool.idle", delegate,
                    ds -> getHikariMetric(ds, "IdleConnections"))
                    .tag("database", databaseName)
                    .register(registry);
        }

        @Override
        public Connection getConnection() throws SQLException {
            return new TracedConnection(delegate.getConnection(), this);
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return new TracedConnection(delegate.getConnection(username, password), this);
        }

        // Delegate other DataSource methods...
        @Override
        public java.io.PrintWriter getLogWriter() throws SQLException { return delegate.getLogWriter(); }
        @Override
        public void setLogWriter(java.io.PrintWriter out) throws SQLException { delegate.setLogWriter(out); }
        @Override
        public void setLoginTimeout(int seconds) throws SQLException { delegate.setLoginTimeout(seconds); }
        @Override
        public int getLoginTimeout() throws SQLException { return delegate.getLoginTimeout(); }
        @Override
        public java.util.logging.Logger getParentLogger() { return java.util.logging.Logger.getLogger(getClass().getName()); }
        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException { return delegate.unwrap(iface); }
        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException { return delegate.isWrapperFor(iface); }

        private double getHikariMetric(DataSource ds, String metric) {
            try {
                if (ds.getClass().getName().contains("Hikari")) {
                    Object hikariPool = ds.getClass().getMethod("getHikariPoolMXBean").invoke(ds);
                    if (hikariPool != null) {
                        return ((Number) hikariPool.getClass()
                                .getMethod("get" + metric)
                                .invoke(hikariPool)).doubleValue();
                    }
                }
            } catch (Exception ignored) {}
            return 0;
        }

        // Used by TracedConnection
        Span startSpan(String operation, String sql) {
            String spanName = "db." + operation.toLowerCase();
            return tracer.spanBuilder(spanName)
                    .setSpanKind(SpanKind.CLIENT)
                    .setAttribute(SemanticAttributes.DB_SYSTEM, databaseSystem)
                    .setAttribute(SemanticAttributes.DB_NAME, databaseName)
                    .setAttribute(SemanticAttributes.DB_OPERATION, operation)
                    .startSpan();
        }

        void recordMetrics(String operation, Duration duration, boolean success) {
            String status = success ? "success" : "error";

            Timer.builder("db.query.duration")
                    .tag("database", databaseName)
                    .tag("operation", operation)
                    .tag("status", status)
                    .register(registry)
                    .record(duration);

            Counter.builder("db.queries.total")
                    .tag("database", databaseName)
                    .tag("operation", operation)
                    .tag("status", status)
                    .register(registry)
                    .increment();

            if (duration.compareTo(slowQueryThreshold) > 0) {
                slowQueryCounter.increment();
            }
        }

        Duration getSlowQueryThreshold() {
            return slowQueryThreshold;
        }

        String getDatabaseName() {
            return databaseName;
        }
    }

    // -----------------------------------------------------------------------------
    // Traced Connection
    // -----------------------------------------------------------------------------

    public static class TracedConnection implements Connection {

        private final Connection delegate;
        private final TracedDataSource dataSource;

        TracedConnection(Connection delegate, TracedDataSource dataSource) {
            this.delegate = delegate;
            this.dataSource = dataSource;
        }

        @Override
        public PreparedStatement prepareStatement(String sql) throws SQLException {
            return new TracedPreparedStatement(delegate.prepareStatement(sql), sql, dataSource);
        }

        @Override
        public Statement createStatement() throws SQLException {
            return new TracedStatement(delegate.createStatement(), dataSource);
        }

        // Transaction support
        @Override
        public void setAutoCommit(boolean autoCommit) throws SQLException {
            delegate.setAutoCommit(autoCommit);
        }

        @Override
        public boolean getAutoCommit() throws SQLException {
            return delegate.getAutoCommit();
        }

        @Override
        public void commit() throws SQLException {
            Span span = dataSource.startSpan("COMMIT", "COMMIT");
            try (Scope scope = span.makeCurrent()) {
                Instant start = Instant.now();
                delegate.commit();
                dataSource.recordMetrics("COMMIT", Duration.between(start, Instant.now()), true);
            } catch (SQLException e) {
                span.recordException(e);
                span.setStatus(StatusCode.ERROR, e.getMessage());
                throw e;
            } finally {
                span.end();
            }
        }

        @Override
        public void rollback() throws SQLException {
            Span span = dataSource.startSpan("ROLLBACK", "ROLLBACK");
            try (Scope scope = span.makeCurrent()) {
                Instant start = Instant.now();
                delegate.rollback();
                dataSource.recordMetrics("ROLLBACK", Duration.between(start, Instant.now()), true);
            } catch (SQLException e) {
                span.recordException(e);
                span.setStatus(StatusCode.ERROR, e.getMessage());
                throw e;
            } finally {
                span.end();
            }
        }

        @Override
        public void close() throws SQLException {
            delegate.close();
        }

        // Delegate remaining Connection methods...
        @Override
        public boolean isClosed() throws SQLException { return delegate.isClosed(); }
        @Override
        public DatabaseMetaData getMetaData() throws SQLException { return delegate.getMetaData(); }
        @Override
        public void setReadOnly(boolean readOnly) throws SQLException { delegate.setReadOnly(readOnly); }
        @Override
        public boolean isReadOnly() throws SQLException { return delegate.isReadOnly(); }
        @Override
        public void setCatalog(String catalog) throws SQLException { delegate.setCatalog(catalog); }
        @Override
        public String getCatalog() throws SQLException { return delegate.getCatalog(); }
        @Override
        public void setTransactionIsolation(int level) throws SQLException { delegate.setTransactionIsolation(level); }
        @Override
        public int getTransactionIsolation() throws SQLException { return delegate.getTransactionIsolation(); }
        @Override
        public SQLWarning getWarnings() throws SQLException { return delegate.getWarnings(); }
        @Override
        public void clearWarnings() throws SQLException { delegate.clearWarnings(); }
        @Override
        public Statement createStatement(int resultSetType, int resultSetConcurrency) throws SQLException {
            return new TracedStatement(delegate.createStatement(resultSetType, resultSetConcurrency), dataSource);
        }
        @Override
        public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency) throws SQLException {
            return new TracedPreparedStatement(delegate.prepareStatement(sql, resultSetType, resultSetConcurrency), sql, dataSource);
        }
        @Override
        public CallableStatement prepareCall(String sql) throws SQLException { return delegate.prepareCall(sql); }
        @Override
        public CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency) throws SQLException {
            return delegate.prepareCall(sql, resultSetType, resultSetConcurrency);
        }
        @Override
        public java.util.Map<String, Class<?>> getTypeMap() throws SQLException { return delegate.getTypeMap(); }
        @Override
        public void setTypeMap(java.util.Map<String, Class<?>> map) throws SQLException { delegate.setTypeMap(map); }
        @Override
        public void setHoldability(int holdability) throws SQLException { delegate.setHoldability(holdability); }
        @Override
        public int getHoldability() throws SQLException { return delegate.getHoldability(); }
        @Override
        public Savepoint setSavepoint() throws SQLException { return delegate.setSavepoint(); }
        @Override
        public Savepoint setSavepoint(String name) throws SQLException { return delegate.setSavepoint(name); }
        @Override
        public void rollback(Savepoint savepoint) throws SQLException { delegate.rollback(savepoint); }
        @Override
        public void releaseSavepoint(Savepoint savepoint) throws SQLException { delegate.releaseSavepoint(savepoint); }
        @Override
        public Statement createStatement(int resultSetType, int resultSetConcurrency, int resultSetHoldability) throws SQLException {
            return new TracedStatement(delegate.createStatement(resultSetType, resultSetConcurrency, resultSetHoldability), dataSource);
        }
        @Override
        public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency, int resultSetHoldability) throws SQLException {
            return new TracedPreparedStatement(delegate.prepareStatement(sql, resultSetType, resultSetConcurrency, resultSetHoldability), sql, dataSource);
        }
        @Override
        public CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency, int resultSetHoldability) throws SQLException {
            return delegate.prepareCall(sql, resultSetType, resultSetConcurrency, resultSetHoldability);
        }
        @Override
        public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException {
            return new TracedPreparedStatement(delegate.prepareStatement(sql, autoGeneratedKeys), sql, dataSource);
        }
        @Override
        public PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException {
            return new TracedPreparedStatement(delegate.prepareStatement(sql, columnIndexes), sql, dataSource);
        }
        @Override
        public PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException {
            return new TracedPreparedStatement(delegate.prepareStatement(sql, columnNames), sql, dataSource);
        }
        @Override
        public Clob createClob() throws SQLException { return delegate.createClob(); }
        @Override
        public Blob createBlob() throws SQLException { return delegate.createBlob(); }
        @Override
        public NClob createNClob() throws SQLException { return delegate.createNClob(); }
        @Override
        public SQLXML createSQLXML() throws SQLException { return delegate.createSQLXML(); }
        @Override
        public boolean isValid(int timeout) throws SQLException { return delegate.isValid(timeout); }
        @Override
        public void setClientInfo(String name, String value) throws SQLClientInfoException { delegate.setClientInfo(name, value); }
        @Override
        public void setClientInfo(java.util.Properties properties) throws SQLClientInfoException { delegate.setClientInfo(properties); }
        @Override
        public String getClientInfo(String name) throws SQLException { return delegate.getClientInfo(name); }
        @Override
        public java.util.Properties getClientInfo() throws SQLException { return delegate.getClientInfo(); }
        @Override
        public Array createArrayOf(String typeName, Object[] elements) throws SQLException { return delegate.createArrayOf(typeName, elements); }
        @Override
        public Struct createStruct(String typeName, Object[] attributes) throws SQLException { return delegate.createStruct(typeName, attributes); }
        @Override
        public void setSchema(String schema) throws SQLException { delegate.setSchema(schema); }
        @Override
        public String getSchema() throws SQLException { return delegate.getSchema(); }
        @Override
        public void abort(Executor executor) throws SQLException { delegate.abort(executor); }
        @Override
        public void setNetworkTimeout(Executor executor, int milliseconds) throws SQLException { delegate.setNetworkTimeout(executor, milliseconds); }
        @Override
        public int getNetworkTimeout() throws SQLException { return delegate.getNetworkTimeout(); }
        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException { return delegate.unwrap(iface); }
        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException { return delegate.isWrapperFor(iface); }
    }

    // -----------------------------------------------------------------------------
    // Traced Statement
    // -----------------------------------------------------------------------------

    public static class TracedStatement implements Statement {

        protected final Statement delegate;
        protected final TracedDataSource dataSource;

        TracedStatement(Statement delegate, TracedDataSource dataSource) {
            this.delegate = delegate;
            this.dataSource = dataSource;
        }

        @Override
        public ResultSet executeQuery(String sql) throws SQLException {
            return executeWithTracing(sql, () -> delegate.executeQuery(sql));
        }

        @Override
        public int executeUpdate(String sql) throws SQLException {
            return executeWithTracing(sql, () -> delegate.executeUpdate(sql));
        }

        @Override
        public boolean execute(String sql) throws SQLException {
            return executeWithTracing(sql, () -> delegate.execute(sql));
        }

        protected <T> T executeWithTracing(String sql, SqlSupplier<T> operation) throws SQLException {
            String op = detectOperation(sql);
            Span span = dataSource.startSpan(op, sql);
            Instant start = Instant.now();

            try (Scope scope = span.makeCurrent()) {
                T result = operation.get();
                Duration duration = Duration.between(start, Instant.now());

                dataSource.recordMetrics(op, duration, true);
                span.setAttribute("db.duration_ms", duration.toMillis());

                if (duration.compareTo(dataSource.getSlowQueryThreshold()) > 0) {
                    span.setAttribute("db.slow_query", true);
                    span.addEvent("slow_query");
                    log.warn("Slow query detected - database: {}, operation: {}, duration: {}ms",
                            dataSource.getDatabaseName(), op, duration.toMillis());
                }

                return result;
            } catch (SQLException e) {
                dataSource.recordMetrics(op, Duration.between(start, Instant.now()), false);
                span.recordException(e);
                span.setStatus(StatusCode.ERROR, e.getMessage());
                throw e;
            } finally {
                span.end();
            }
        }

        // Delegate remaining Statement methods...
        @Override
        public void close() throws SQLException { delegate.close(); }
        @Override
        public int getMaxFieldSize() throws SQLException { return delegate.getMaxFieldSize(); }
        @Override
        public void setMaxFieldSize(int max) throws SQLException { delegate.setMaxFieldSize(max); }
        @Override
        public int getMaxRows() throws SQLException { return delegate.getMaxRows(); }
        @Override
        public void setMaxRows(int max) throws SQLException { delegate.setMaxRows(max); }
        @Override
        public void setEscapeProcessing(boolean enable) throws SQLException { delegate.setEscapeProcessing(enable); }
        @Override
        public int getQueryTimeout() throws SQLException { return delegate.getQueryTimeout(); }
        @Override
        public void setQueryTimeout(int seconds) throws SQLException { delegate.setQueryTimeout(seconds); }
        @Override
        public void cancel() throws SQLException { delegate.cancel(); }
        @Override
        public SQLWarning getWarnings() throws SQLException { return delegate.getWarnings(); }
        @Override
        public void clearWarnings() throws SQLException { delegate.clearWarnings(); }
        @Override
        public void setCursorName(String name) throws SQLException { delegate.setCursorName(name); }
        @Override
        public ResultSet getResultSet() throws SQLException { return delegate.getResultSet(); }
        @Override
        public int getUpdateCount() throws SQLException { return delegate.getUpdateCount(); }
        @Override
        public boolean getMoreResults() throws SQLException { return delegate.getMoreResults(); }
        @Override
        public void setFetchDirection(int direction) throws SQLException { delegate.setFetchDirection(direction); }
        @Override
        public int getFetchDirection() throws SQLException { return delegate.getFetchDirection(); }
        @Override
        public void setFetchSize(int rows) throws SQLException { delegate.setFetchSize(rows); }
        @Override
        public int getFetchSize() throws SQLException { return delegate.getFetchSize(); }
        @Override
        public int getResultSetConcurrency() throws SQLException { return delegate.getResultSetConcurrency(); }
        @Override
        public int getResultSetType() throws SQLException { return delegate.getResultSetType(); }
        @Override
        public void addBatch(String sql) throws SQLException { delegate.addBatch(sql); }
        @Override
        public void clearBatch() throws SQLException { delegate.clearBatch(); }
        @Override
        public int[] executeBatch() throws SQLException { return delegate.executeBatch(); }
        @Override
        public Connection getConnection() throws SQLException { return delegate.getConnection(); }
        @Override
        public boolean getMoreResults(int current) throws SQLException { return delegate.getMoreResults(current); }
        @Override
        public ResultSet getGeneratedKeys() throws SQLException { return delegate.getGeneratedKeys(); }
        @Override
        public int executeUpdate(String sql, int autoGeneratedKeys) throws SQLException { return executeWithTracing(sql, () -> delegate.executeUpdate(sql, autoGeneratedKeys)); }
        @Override
        public int executeUpdate(String sql, int[] columnIndexes) throws SQLException { return executeWithTracing(sql, () -> delegate.executeUpdate(sql, columnIndexes)); }
        @Override
        public int executeUpdate(String sql, String[] columnNames) throws SQLException { return executeWithTracing(sql, () -> delegate.executeUpdate(sql, columnNames)); }
        @Override
        public boolean execute(String sql, int autoGeneratedKeys) throws SQLException { return executeWithTracing(sql, () -> delegate.execute(sql, autoGeneratedKeys)); }
        @Override
        public boolean execute(String sql, int[] columnIndexes) throws SQLException { return executeWithTracing(sql, () -> delegate.execute(sql, columnIndexes)); }
        @Override
        public boolean execute(String sql, String[] columnNames) throws SQLException { return executeWithTracing(sql, () -> delegate.execute(sql, columnNames)); }
        @Override
        public int getResultSetHoldability() throws SQLException { return delegate.getResultSetHoldability(); }
        @Override
        public boolean isClosed() throws SQLException { return delegate.isClosed(); }
        @Override
        public void setPoolable(boolean poolable) throws SQLException { delegate.setPoolable(poolable); }
        @Override
        public boolean isPoolable() throws SQLException { return delegate.isPoolable(); }
        @Override
        public void closeOnCompletion() throws SQLException { delegate.closeOnCompletion(); }
        @Override
        public boolean isCloseOnCompletion() throws SQLException { return delegate.isCloseOnCompletion(); }
        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException { return delegate.unwrap(iface); }
        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException { return delegate.isWrapperFor(iface); }
    }

    // -----------------------------------------------------------------------------
    // Traced PreparedStatement
    // -----------------------------------------------------------------------------

    public static class TracedPreparedStatement extends TracedStatement implements PreparedStatement {

        private final PreparedStatement preparedDelegate;
        private final String sql;

        TracedPreparedStatement(PreparedStatement delegate, String sql, TracedDataSource dataSource) {
            super(delegate, dataSource);
            this.preparedDelegate = delegate;
            this.sql = sql;
        }

        @Override
        public ResultSet executeQuery() throws SQLException {
            return executeWithTracing(sql, preparedDelegate::executeQuery);
        }

        @Override
        public int executeUpdate() throws SQLException {
            return executeWithTracing(sql, preparedDelegate::executeUpdate);
        }

        @Override
        public boolean execute() throws SQLException {
            return executeWithTracing(sql, preparedDelegate::execute);
        }

        // Delegate PreparedStatement parameter setting methods...
        @Override
        public void setNull(int parameterIndex, int sqlType) throws SQLException { preparedDelegate.setNull(parameterIndex, sqlType); }
        @Override
        public void setBoolean(int parameterIndex, boolean x) throws SQLException { preparedDelegate.setBoolean(parameterIndex, x); }
        @Override
        public void setByte(int parameterIndex, byte x) throws SQLException { preparedDelegate.setByte(parameterIndex, x); }
        @Override
        public void setShort(int parameterIndex, short x) throws SQLException { preparedDelegate.setShort(parameterIndex, x); }
        @Override
        public void setInt(int parameterIndex, int x) throws SQLException { preparedDelegate.setInt(parameterIndex, x); }
        @Override
        public void setLong(int parameterIndex, long x) throws SQLException { preparedDelegate.setLong(parameterIndex, x); }
        @Override
        public void setFloat(int parameterIndex, float x) throws SQLException { preparedDelegate.setFloat(parameterIndex, x); }
        @Override
        public void setDouble(int parameterIndex, double x) throws SQLException { preparedDelegate.setDouble(parameterIndex, x); }
        @Override
        public void setBigDecimal(int parameterIndex, java.math.BigDecimal x) throws SQLException { preparedDelegate.setBigDecimal(parameterIndex, x); }
        @Override
        public void setString(int parameterIndex, String x) throws SQLException { preparedDelegate.setString(parameterIndex, x); }
        @Override
        public void setBytes(int parameterIndex, byte[] x) throws SQLException { preparedDelegate.setBytes(parameterIndex, x); }
        @Override
        public void setDate(int parameterIndex, Date x) throws SQLException { preparedDelegate.setDate(parameterIndex, x); }
        @Override
        public void setTime(int parameterIndex, Time x) throws SQLException { preparedDelegate.setTime(parameterIndex, x); }
        @Override
        public void setTimestamp(int parameterIndex, Timestamp x) throws SQLException { preparedDelegate.setTimestamp(parameterIndex, x); }
        @Override
        public void setAsciiStream(int parameterIndex, java.io.InputStream x, int length) throws SQLException { preparedDelegate.setAsciiStream(parameterIndex, x, length); }
        @Override
        @Deprecated
        public void setUnicodeStream(int parameterIndex, java.io.InputStream x, int length) throws SQLException { preparedDelegate.setUnicodeStream(parameterIndex, x, length); }
        @Override
        public void setBinaryStream(int parameterIndex, java.io.InputStream x, int length) throws SQLException { preparedDelegate.setBinaryStream(parameterIndex, x, length); }
        @Override
        public void clearParameters() throws SQLException { preparedDelegate.clearParameters(); }
        @Override
        public void setObject(int parameterIndex, Object x, int targetSqlType) throws SQLException { preparedDelegate.setObject(parameterIndex, x, targetSqlType); }
        @Override
        public void setObject(int parameterIndex, Object x) throws SQLException { preparedDelegate.setObject(parameterIndex, x); }
        @Override
        public void addBatch() throws SQLException { preparedDelegate.addBatch(); }
        @Override
        public void setCharacterStream(int parameterIndex, java.io.Reader reader, int length) throws SQLException { preparedDelegate.setCharacterStream(parameterIndex, reader, length); }
        @Override
        public void setRef(int parameterIndex, Ref x) throws SQLException { preparedDelegate.setRef(parameterIndex, x); }
        @Override
        public void setBlob(int parameterIndex, Blob x) throws SQLException { preparedDelegate.setBlob(parameterIndex, x); }
        @Override
        public void setClob(int parameterIndex, Clob x) throws SQLException { preparedDelegate.setClob(parameterIndex, x); }
        @Override
        public void setArray(int parameterIndex, Array x) throws SQLException { preparedDelegate.setArray(parameterIndex, x); }
        @Override
        public ResultSetMetaData getMetaData() throws SQLException { return preparedDelegate.getMetaData(); }
        @Override
        public void setDate(int parameterIndex, Date x, java.util.Calendar cal) throws SQLException { preparedDelegate.setDate(parameterIndex, x, cal); }
        @Override
        public void setTime(int parameterIndex, Time x, java.util.Calendar cal) throws SQLException { preparedDelegate.setTime(parameterIndex, x, cal); }
        @Override
        public void setTimestamp(int parameterIndex, Timestamp x, java.util.Calendar cal) throws SQLException { preparedDelegate.setTimestamp(parameterIndex, x, cal); }
        @Override
        public void setNull(int parameterIndex, int sqlType, String typeName) throws SQLException { preparedDelegate.setNull(parameterIndex, sqlType, typeName); }
        @Override
        public void setURL(int parameterIndex, java.net.URL x) throws SQLException { preparedDelegate.setURL(parameterIndex, x); }
        @Override
        public ParameterMetaData getParameterMetaData() throws SQLException { return preparedDelegate.getParameterMetaData(); }
        @Override
        public void setRowId(int parameterIndex, RowId x) throws SQLException { preparedDelegate.setRowId(parameterIndex, x); }
        @Override
        public void setNString(int parameterIndex, String value) throws SQLException { preparedDelegate.setNString(parameterIndex, value); }
        @Override
        public void setNCharacterStream(int parameterIndex, java.io.Reader value, long length) throws SQLException { preparedDelegate.setNCharacterStream(parameterIndex, value, length); }
        @Override
        public void setNClob(int parameterIndex, NClob value) throws SQLException { preparedDelegate.setNClob(parameterIndex, value); }
        @Override
        public void setClob(int parameterIndex, java.io.Reader reader, long length) throws SQLException { preparedDelegate.setClob(parameterIndex, reader, length); }
        @Override
        public void setBlob(int parameterIndex, java.io.InputStream inputStream, long length) throws SQLException { preparedDelegate.setBlob(parameterIndex, inputStream, length); }
        @Override
        public void setNClob(int parameterIndex, java.io.Reader reader, long length) throws SQLException { preparedDelegate.setNClob(parameterIndex, reader, length); }
        @Override
        public void setSQLXML(int parameterIndex, SQLXML xmlObject) throws SQLException { preparedDelegate.setSQLXML(parameterIndex, xmlObject); }
        @Override
        public void setObject(int parameterIndex, Object x, int targetSqlType, int scaleOrLength) throws SQLException { preparedDelegate.setObject(parameterIndex, x, targetSqlType, scaleOrLength); }
        @Override
        public void setAsciiStream(int parameterIndex, java.io.InputStream x, long length) throws SQLException { preparedDelegate.setAsciiStream(parameterIndex, x, length); }
        @Override
        public void setBinaryStream(int parameterIndex, java.io.InputStream x, long length) throws SQLException { preparedDelegate.setBinaryStream(parameterIndex, x, length); }
        @Override
        public void setCharacterStream(int parameterIndex, java.io.Reader reader, long length) throws SQLException { preparedDelegate.setCharacterStream(parameterIndex, reader, length); }
        @Override
        public void setAsciiStream(int parameterIndex, java.io.InputStream x) throws SQLException { preparedDelegate.setAsciiStream(parameterIndex, x); }
        @Override
        public void setBinaryStream(int parameterIndex, java.io.InputStream x) throws SQLException { preparedDelegate.setBinaryStream(parameterIndex, x); }
        @Override
        public void setCharacterStream(int parameterIndex, java.io.Reader reader) throws SQLException { preparedDelegate.setCharacterStream(parameterIndex, reader); }
        @Override
        public void setNCharacterStream(int parameterIndex, java.io.Reader value) throws SQLException { preparedDelegate.setNCharacterStream(parameterIndex, value); }
        @Override
        public void setClob(int parameterIndex, java.io.Reader reader) throws SQLException { preparedDelegate.setClob(parameterIndex, reader); }
        @Override
        public void setBlob(int parameterIndex, java.io.InputStream inputStream) throws SQLException { preparedDelegate.setBlob(parameterIndex, inputStream); }
        @Override
        public void setNClob(int parameterIndex, java.io.Reader reader) throws SQLException { preparedDelegate.setNClob(parameterIndex, reader); }
    }

    // -----------------------------------------------------------------------------
    // Helper Classes and Methods
    // -----------------------------------------------------------------------------

    @FunctionalInterface
    interface SqlSupplier<T> {
        T get() throws SQLException;
    }

    private static String detectOperation(String sql) {
        Matcher matcher = OPERATION_PATTERN.matcher(sql);
        if (matcher.find()) {
            return matcher.group(1).toUpperCase();
        }
        return "UNKNOWN";
    }
}
