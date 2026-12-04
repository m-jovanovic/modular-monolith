package io.orbit.modules.users.infrastructure;

import io.orbit.common.application.ICacheService;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IEventBus;
import io.orbit.common.infrastructure.Argon2idPasswordHasher;
import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.common.infrastructure.ModuleOutboxWorker;
import io.orbit.common.infrastructure.ModuleSchemaMigration;
import io.orbit.common.infrastructure.OrbitEnvironmentConfig;
import io.orbit.common.infrastructure.OrbitJwtCodec;
import io.orbit.common.infrastructure.OutboxActivityTracker;
import io.orbit.common.infrastructure.OutboxSerializer;
import io.orbit.common.infrastructure.OutboxWakeupSignal;
import io.orbit.common.infrastructure.RegisteredModuleSchema;
import io.orbit.modules.users.application.UsersApplicationFacade;
import io.orbit.modules.users.domain.users.UserProfileUpdatedDomainEvent;
import io.orbit.modules.users.domain.users.UserRegisteredDomainEvent;
import io.orbit.modules.users.infrastructure.authentication.UsersJwtProviderAdapter;
import io.orbit.modules.users.infrastructure.authentication.UsersPasswordHasherAdapter;
import io.orbit.modules.users.infrastructure.database.UsersSchemaMigration;
import io.orbit.modules.users.infrastructure.database.UsersUnitOfWork;
import io.orbit.modules.users.infrastructure.users.UserJdbcRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
public class UsersModuleConfiguration {

    @Bean
    public RegisteredModuleSchema usersModuleSchema() {
        return new RegisteredModuleSchema("Users", "users", "UsersDbContext");
    }

    @Bean
    public ModuleSchemaMigration usersSchemaMigration(JdbcTemplate jdbcTemplate) {
        return new UsersSchemaMigration(jdbcTemplate);
    }

    @Bean
    public OutboxWakeupSignal usersOutboxSignal() {
        return new OutboxWakeupSignal();
    }

    @Bean
    public UsersApplicationFacade usersApplicationFacade(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxSerializer outboxSerializer,
            OutboxWakeupSignal usersOutboxSignal,
            OrbitEnvironmentConfig config,
            Argon2idPasswordHasher argon2Hasher,
            OrbitJwtCodec jwtCodec,
            ICacheService cacheService,
            IDateTimeProvider dateTimeProvider,
            IEventBus eventBus) {
        outboxSerializer.registerDomainEvent(UserRegisteredDomainEvent.class);
        outboxSerializer.registerDomainEvent(UserProfileUpdatedDomainEvent.class);

        ModuleOutboxSupport outboxSupport = new ModuleOutboxSupport(
                jdbcTemplate, outboxSerializer, usersOutboxSignal, UsersSchemaMigration.MESSAGING_SQL);
        UserJdbcRepository store = new UserJdbcRepository(jdbcTemplate, outboxSupport, config);

        return new UsersApplicationFacade(
                store,
                store,
                new UsersPasswordHasherAdapter(argon2Hasher),
                new UsersJwtProviderAdapter(jwtCodec),
                cacheService,
                dateTimeProvider,
                new UsersUnitOfWork(transactionTemplate),
                eventBus);
    }

    @Bean(destroyMethod = "close")
    public ModuleOutboxWorker usersOutboxWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxWakeupSignal usersOutboxSignal,
            OutboxSerializer outboxSerializer,
            OutboxActivityTracker activityTracker,
            UsersApplicationFacade usersFacade) {
        return new ModuleOutboxWorker(
                "UsersDbContext",
                jdbcTemplate,
                transactionTemplate,
                usersOutboxSignal,
                outboxSerializer,
                activityTracker,
                UsersSchemaMigration.MESSAGING_SQL,
                usersFacade.domainEventHandlers());
    }
}
