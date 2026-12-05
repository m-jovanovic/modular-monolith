package io.modularmonolith.modules.users;

import io.modularmonolith.common.application.ICacheService;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IEventBus;
import io.modularmonolith.common.infrastructure.Argon2idPasswordHasher;
import io.modularmonolith.common.infrastructure.ModuleOutboxSupport;
import io.modularmonolith.common.infrastructure.ModuleOutboxWorker;
import io.modularmonolith.common.infrastructure.ModuleSchemaMigration;
import io.modularmonolith.common.infrastructure.AppEnvironmentConfig;
import io.modularmonolith.common.infrastructure.AppJwtCodec;
import io.modularmonolith.common.infrastructure.OutboxActivityTracker;
import io.modularmonolith.common.infrastructure.OutboxSerializer;
import io.modularmonolith.common.infrastructure.OutboxWakeupSignal;
import io.modularmonolith.common.infrastructure.RegisteredModuleSchema;
import io.modularmonolith.modules.users.database.UserRepository;
import io.modularmonolith.modules.users.database.UsersDb;
import io.modularmonolith.modules.users.database.UsersSchemaMigration;
import io.modularmonolith.modules.users.domain.users.UserProfileUpdatedDomainEvent;
import io.modularmonolith.modules.users.domain.users.UserRegisteredDomainEvent;
import io.modularmonolith.modules.users.features.ChangeUserRole.ChangeUserRoleCommandHandler;
import io.modularmonolith.modules.users.features.GetUser.GetUserQueryHandler;
import io.modularmonolith.modules.users.features.GetUsers.GetUsersQueryHandler;
import io.modularmonolith.modules.users.features.LoginUser.LoginUserCommandHandler;
import io.modularmonolith.modules.users.features.RegisterUser.RegisterUserCommandHandler;
import io.modularmonolith.modules.users.features.UpdateUserProfile.UpdateUserProfileCommandHandler;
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
            AppEnvironmentConfig config,
            Argon2idPasswordHasher argon2Hasher,
            AppJwtCodec jwtCodec,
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
