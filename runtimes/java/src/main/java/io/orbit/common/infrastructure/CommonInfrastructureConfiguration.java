package io.orbit.common.infrastructure;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.orbit.common.application.ICacheService;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IPermissionService;
import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.application.TraceContext;
import io.orbit.common.eventbus.ChannelEventBus;
import io.orbit.common.eventbus.TopicSubscriptionRegistry;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
public class CommonInfrastructureConfiguration {

    @Bean
    public OrbitEnvironmentConfig orbitEnvironmentConfig() {
        return OrbitEnvironmentConfig.fromSystemEnv();
    }

    @Bean(destroyMethod = "close")
    public HikariDataSource dataSource(OrbitEnvironmentConfig config) {
        OrbitEnvironmentConfig.DatabaseConnectionSpec db = config.database();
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
        hc.setPoolName("OrbitHikariPool");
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
    public IDateTimeProvider dateTimeProvider() {
        return new SystemDateTimeProvider();
    }

    @Bean
    public ICacheService cacheService() {
        return new InMemoryCacheService();
    }

    @Bean
    public Pbkdf2PasswordHasher pbkdf2PasswordHasher() {
        return new Pbkdf2PasswordHasher();
    }

    @Bean
    public Hs256JwtCodec hs256JwtCodec(OrbitEnvironmentConfig config) {
        return new Hs256JwtCodec(config);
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
    public TopicSubscriptionRegistry topicSubscriptionRegistry() {
        return new TopicSubscriptionRegistry();
    }

    @Bean(destroyMethod = "close")
    public ChannelEventBus channelEventBus(
            TopicSubscriptionRegistry registry,
            OrbitEnvironmentConfig config) {
        return new ChannelEventBus(registry, config.eventBusOptions());
    }

    @Bean(destroyMethod = "close")
    public OtlpHttpTraceExporter otlpHttpTraceExporter(
            OrbitEnvironmentConfig config,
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
    public IRequestAuthenticator requestAuthenticator(
            OrbitEnvironmentConfig config,
            Hs256JwtCodec jwtCodec,
            ICacheService cacheService,
            ObjectProvider<IPermissionService> permissionServiceProvider) {
        return new JwtRequestAuthenticator(config, jwtCodec, cacheService, permissionServiceProvider::getObject);
    }

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer orbitJacksonCustomizer() {
        return builder -> builder
                .featuresToDisable(
                        SerializationFeature.WRITE_DATES_AS_TIMESTAMPS,
                        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .featuresToEnable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
    }
}
