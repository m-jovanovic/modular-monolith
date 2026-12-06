package io.modularmonolith.api;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.modularmonolith.common.AppEnvironmentConfig;
import io.modularmonolith.common.Clock;
import io.modularmonolith.common.auth.AppJwtCodec;
import io.modularmonolith.common.auth.Argon2idPasswordHasher;
import io.modularmonolith.common.auth.IPermissionService;
import io.modularmonolith.common.auth.InMemoryCache;
import io.modularmonolith.common.auth.RequestAuthenticator;
import io.modularmonolith.common.eventbus.EventBusDiagnostics;
import io.modularmonolith.common.eventbus.EventBusSubscriptions;
import io.modularmonolith.common.eventbus.IEventBus;
import io.modularmonolith.common.eventbus.InMemoryEventBus;
import io.modularmonolith.common.eventbus.RabbitMqEventBus;
import io.modularmonolith.common.eventbus.SubscriptionDispatcher;
import io.modularmonolith.common.outbox.OutboxActivityTracker;
import io.modularmonolith.common.outbox.OutboxSerializer;
import io.modularmonolith.common.telemetry.OtlpHttpTraceExporter;
import io.modularmonolith.common.telemetry.TraceContext;
import io.modularmonolith.common.web.AuthRateLimiter;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.DateTimeFeature;

@Configuration
public class CommonInfrastructureConfiguration {

    @Bean
    public AppEnvironmentConfig appEnvironmentConfig() {
        return AppEnvironmentConfig.fromSystemEnv();
    }

    @Bean(destroyMethod = "close")
    public HikariDataSource dataSource(AppEnvironmentConfig config) {
        AppEnvironmentConfig.DatabaseConnectionSpec db = config.database();
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(db.jdbcUrl());
        if (db.username() != null && !db.username().isBlank()) {
            hc.setUsername(db.username());
        }
        if (db.password() != null) {
            hc.setPassword(db.password());
        }
        hc.setDriverClassName("org.postgresql.Driver");
        hc.setMaximumPoolSize(32);
        hc.setMinimumIdle(4);
        hc.setPoolName("AppHikariPool");
        return new HikariDataSource(hc);
    }

    @Bean
    public PlatformTransactionManager transactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    @Bean
    public TransactionTemplate transactionTemplate(PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }

    @Bean
    public JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    @Bean
    public Clock clock() {
        return Clock.system();
    }

    @Bean
    public InMemoryCache cacheService() {
        return new InMemoryCache();
    }

    @Bean
    public Argon2idPasswordHasher passwordHasher() {
        return new Argon2idPasswordHasher();
    }

    @Bean
    public AppJwtCodec jwtCodec(AppEnvironmentConfig config) {
        return new AppJwtCodec(config);
    }

    @Bean
    public OutboxSerializer outboxSerializer() {
        return new OutboxSerializer();
    }

    @Bean
    public OutboxActivityTracker outboxActivityTracker() {
        return new OutboxActivityTracker();
    }

    @Bean
    public EventBusSubscriptions eventBusSubscriptions() {
        return new EventBusSubscriptions();
    }

    @Bean
    public SubscriptionDispatcher subscriptionDispatcher(AppEnvironmentConfig config) {
        return new SubscriptionDispatcher(config.eventBusOptions());
    }

    /** {@code EventBus__Transport}: {@code InMemory} (default) or {@code RabbitMq}. */
    @Bean(destroyMethod = "close")
    public IEventBus eventBus(
            AppEnvironmentConfig config,
            EventBusSubscriptions subscriptions,
            SubscriptionDispatcher dispatcher,
            OutboxSerializer serializer) {
        return "RabbitMq".equals(config.eventBusTransport())
                ? new RabbitMqEventBus(config.rabbitMqOptions(), subscriptions, dispatcher, serializer.objectMapper())
                : new InMemoryEventBus(subscriptions, dispatcher, config.eventBusOptions().channelCapacity());
    }

    @Bean
    public EventBusDiagnostics eventBusDiagnostics(
            IEventBus eventBus,
            EventBusSubscriptions subscriptions,
            SubscriptionDispatcher dispatcher) {
        return new EventBusDiagnostics(eventBus, subscriptions, dispatcher);
    }

    @Bean(destroyMethod = "close")
    public OtlpHttpTraceExporter otlpHttpTraceExporter(
            AppEnvironmentConfig config,
            OutboxSerializer serializer) {
        OtlpHttpTraceExporter exporter = new OtlpHttpTraceExporter(
                config.otelServiceName(),
                config.otlpHttpTracesUrl(),
                serializer.objectMapper());
        exporter.start();
        TraceContext.setGlobalExporter(exporter);
        return exporter;
    }

    @Bean
    public AuthRateLimiter authRateLimiter(AppEnvironmentConfig config) {
        return new AuthRateLimiter(config.authRateLimitPermits(), Duration.ofSeconds(config.authRateLimitWindowSeconds()));
    }

    @Bean
    public RequestAuthenticator requestAuthenticator(
            AppEnvironmentConfig config,
            AppJwtCodec jwtCodec,
            InMemoryCache cacheService,
            ObjectProvider<IPermissionService> permissionServiceProvider) {
        return new RequestAuthenticator(config, jwtCodec, cacheService, permissionServiceProvider::getObject);
    }

    @Bean
    public JsonMapperBuilderCustomizer appJacksonCustomizer() {
        return builder -> builder
                .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN);
    }
}
