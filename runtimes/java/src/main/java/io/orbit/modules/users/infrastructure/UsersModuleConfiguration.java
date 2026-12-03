package io.orbit.modules.users.infrastructure;

import io.orbit.common.application.ICacheService;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IEventBus;
import io.orbit.common.infrastructure.Hs256JwtCodec;
import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.common.infrastructure.ModuleOutboxWorker;
import io.orbit.common.infrastructure.ModuleSchemaMigration;
import io.orbit.common.infrastructure.OrbitEnvironmentConfig;
import io.orbit.common.infrastructure.OutboxActivityTracker;
import io.orbit.common.infrastructure.OutboxSerializer;
import io.orbit.common.infrastructure.OutboxWakeupSignal;
import io.orbit.common.infrastructure.Pbkdf2PasswordHasher;
import io.orbit.common.infrastructure.RegisteredModuleSchema;
import io.orbit.modules.users.application.UsersApplicationFacade;
import io.orbit.modules.users.domain.IUsersDomainPorts.IJwtProvider;
import io.orbit.modules.users.domain.IUsersDomainPorts.IPasswordHasher;
import io.orbit.modules.users.domain.IUsersDomainPorts.IUsersUnitOfWork;
import io.orbit.modules.users.domain.UserProfileUpdatedDomainEvent;
import io.orbit.modules.users.domain.UserRegisteredDomainEvent;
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
            Pbkdf2PasswordHasher pbkdf2Hasher,
            Hs256JwtCodec jwtCodec,
            ICacheService cacheService,
            IDateTimeProvider dateTimeProvider,
            IEventBus eventBus) {
        outboxSerializer.registerDomainEvent(UserRegisteredDomainEvent.class);
        outboxSerializer.registerDomainEvent(UserProfileUpdatedDomainEvent.class);

        ModuleOutboxSupport outboxSupport = new ModuleOutboxSupport(
                jdbcTemplate, outboxSerializer, usersOutboxSignal, UsersSchemaMigration.MESSAGING_SQL);
        UsersJdbcStore store = new UsersJdbcStore(jdbcTemplate, outboxSupport, config);

        IPasswordHasher hasherPort = new IPasswordHasher() {
            @Override
            public String hash(String password) {
                return pbkdf2Hasher.hash(password);
            }

            @Override
            public boolean verify(String password, String passwordHash) {
                return pbkdf2Hasher.verify(password, passwordHash);
            }
        };

        IJwtProvider jwtPort = jwtCodec::createToken;
        IUsersUnitOfWork uow = new IUsersUnitOfWork() {
            @Override
            public <T> T inTransaction(java.util.function.Supplier<T> action) {
                return transactionTemplate.execute(status -> action.get());
            }
        };

        return new UsersApplicationFacade(
                store, store, hasherPort, jwtPort, cacheService, dateTimeProvider, uow, eventBus);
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
