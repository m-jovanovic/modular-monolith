package io.orbit.modules.users;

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
import io.orbit.modules.users.database.UserRepository;
import io.orbit.modules.users.database.UsersDb;
import io.orbit.modules.users.database.UsersSchemaMigration;
import io.orbit.modules.users.domain.users.UserProfileUpdatedDomainEvent;
import io.orbit.modules.users.domain.users.UserRegisteredDomainEvent;
import io.orbit.modules.users.features.ChangeUserRole.ChangeUserRoleCommandHandler;
import io.orbit.modules.users.features.GetUser.GetUserQueryHandler;
import io.orbit.modules.users.features.GetUsers.GetUsersQueryHandler;
import io.orbit.modules.users.features.LoginUser.LoginUserCommandHandler;
import io.orbit.modules.users.features.RegisterUser.RegisterUserCommandHandler;
import io.orbit.modules.users.features.UpdateUserProfile.UpdateUserProfileCommandHandler;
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
    public UsersModule usersApplicationFacade(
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
        UserRepository store = new UserRepository(jdbcTemplate, outboxSupport, config);

        return new UsersModule(
                store,
                store,
                argon2Hasher,
                jwtCodec,
                cacheService,
                dateTimeProvider,
                new UsersDb(transactionTemplate),
                eventBus);
    }

    @Bean(destroyMethod = "close")
    public ModuleOutboxWorker usersOutboxWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxWakeupSignal usersOutboxSignal,
            OutboxSerializer outboxSerializer,
            OutboxActivityTracker activityTracker,
            UsersModule usersFacade) {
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

    @Bean
    public ChangeUserRoleCommandHandler usersChangeRoleHandler(UsersModule module) {
        return module.changeRoleHandler();
    }

    @Bean
    public GetUserQueryHandler usersGetUserHandler(UsersModule module) {
        return module.getUserHandler();
    }

    @Bean
    public GetUsersQueryHandler usersGetUsersHandler(UsersModule module) {
        return module.getUsersHandler();
    }

    @Bean
    public LoginUserCommandHandler usersLoginHandler(UsersModule module) {
        return module.loginHandler();
    }

    @Bean
    public UserRepository usersReadQueries(UsersModule module) {
        return module.readQueries();
    }

    @Bean
    public RegisterUserCommandHandler usersRegisterHandler(UsersModule module) {
        return module.registerHandler();
    }

    @Bean
    public UpdateUserProfileCommandHandler usersUpdateProfileHandler(UsersModule module) {
        return module.updateProfileHandler();
    }
}
