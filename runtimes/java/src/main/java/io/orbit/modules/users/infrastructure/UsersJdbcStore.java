package io.orbit.modules.users.infrastructure;

import io.orbit.common.application.IPermissionService;
import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.common.infrastructure.OrbitEnvironmentConfig;
import io.orbit.modules.users.application.UsersContracts.IUsersReadQueries;
import io.orbit.modules.users.application.UsersContracts.UserResponse;
import io.orbit.modules.users.domain.IUsersDomainPorts.IUserRepository;
import io.orbit.modules.users.domain.Role;
import io.orbit.modules.users.domain.User;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

final class UsersJdbcStore implements IUserRepository, IUsersReadQueries {
    private record FlatUserRow(
            UUID id,
            String email,
            String firstName,
            String lastName,
            String passwordHash,
            String identityId,
            boolean active,
            Instant createdAtUtc,
            String roleName) {
    }

    private final JdbcTemplate jdbc;
    private final ModuleOutboxSupport outbox;
    private final OrbitEnvironmentConfig config;

    UsersJdbcStore(JdbcTemplate jdbc, ModuleOutboxSupport outbox, OrbitEnvironmentConfig config) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.config = config;
    }

    @Override
    public boolean isOidcAuthMode() {
        return config.isOidcMode();
    }

    @Override
    public Optional<User> getById(UUID id) {
        List<FlatUserRow> rows = queryFlat(
                "SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name "
                        + "FROM users.users u LEFT JOIN users.user_roles ur ON ur.user_id = u.id WHERE u.id = ?",
                id);
        return toDomainUser(rows);
    }

    @Override
    public Optional<User> getByIdentityId(String identityId) {
        List<FlatUserRow> rows = queryFlat(
                "SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name "
                        + "FROM users.users u LEFT JOIN users.user_roles ur ON ur.user_id = u.id WHERE u.identity_id = ?",
                identityId);
        return toDomainUser(rows);
    }

    @Override
    public Optional<User> getByEmail(String email) {
        List<FlatUserRow> rows = queryFlat(
                "SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name "
                        + "FROM users.users u LEFT JOIN users.user_roles ur ON ur.user_id = u.id WHERE u.email = ?",
                email);
        return toDomainUser(rows);
    }

    @Override
    public boolean existsByEmail(String email) {
        Boolean exists = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM users.users WHERE email = ?)",
                Boolean.class,
                email);
        return Boolean.TRUE.equals(exists);
    }

    @Override
    public void insert(User user) {
        jdbc.update(
                "INSERT INTO users.users (id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                user.id(),
                user.email(),
                user.firstName(),
                user.lastName(),
                user.passwordHash(),
                user.identityId(),
                user.isActive(),
                Timestamp.from(user.createdAtUtc()));
        for (Role role : user.roles()) {
            jdbc.update(
                    "INSERT INTO users.user_roles (user_id, role_name) VALUES (?, ?) ON CONFLICT DO NOTHING",
                    user.id(),
                    role.name());
        }
        outbox.persistDomainEvents(List.of(user));
    }

    @Override
    public void update(User user) {
        jdbc.update(
                "UPDATE users.users SET email = ?, first_name = ?, last_name = ?, password_hash = ?, identity_id = ?, is_active = ? WHERE id = ?",
                user.email(),
                user.firstName(),
                user.lastName(),
                user.passwordHash(),
                user.identityId(),
                user.isActive(),
                user.id());
        jdbc.update("DELETE FROM users.user_roles WHERE user_id = ?", user.id());
        for (Role role : user.roles()) {
            jdbc.update(
                    "INSERT INTO users.user_roles (user_id, role_name) VALUES (?, ?) ON CONFLICT DO NOTHING",
                    user.id(),
                    role.name());
        }
        outbox.persistDomainEvents(List.of(user));
    }

    @Override
    public Optional<UserResponse> findUserById(UUID userId) {
        List<FlatUserRow> rows = queryFlat(
                "SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name "
                        + "FROM users.users u LEFT JOIN users.user_roles ur ON ur.user_id = u.id WHERE u.id = ?",
                userId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        FlatUserRow first = rows.get(0);
        List<String> roles = rows.stream()
                .map(FlatUserRow::roleName)
                .filter(r -> r != null && !r.isBlank())
                .distinct()
                .sorted()
                .toList();
        return Optional.of(new UserResponse(
                first.id(), first.email(), first.firstName(), first.lastName(), first.active(), first.createdAtUtc(), roles));
    }

    @Override
    public List<UserResponse> findAllUsers() {
        List<FlatUserRow> rows = queryFlat(
                "SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name "
                        + "FROM users.users u LEFT JOIN users.user_roles ur ON ur.user_id = u.id ORDER BY u.created_at_utc DESC");
        Map<UUID, List<FlatUserRow>> grouped = new LinkedHashMap<>();
        for (FlatUserRow r : rows) {
            grouped.computeIfAbsent(r.id(), k -> new ArrayList<>()).add(r);
        }
        List<UserResponse> result = new ArrayList<>(grouped.size());
        for (List<FlatUserRow> group : grouped.values()) {
            FlatUserRow head = group.get(0);
            List<String> roles = group.stream()
                    .map(FlatUserRow::roleName)
                    .filter(rn -> rn != null && !rn.isBlank())
                    .distinct()
                    .sorted()
                    .toList();
            result.add(new UserResponse(
                    head.id(), head.email(), head.firstName(), head.lastName(), head.active(), head.createdAtUtc(), roles));
        }
        return result;
    }

    @Override
    public Optional<IPermissionService.PermissionsResponse> findActivePermissions(String identityId) {
        record PermRow(UUID userId, String code) {
        }
        List<PermRow> rows = jdbc.query(
                "SELECT DISTINCT u.id AS user_id, rp.permission_code "
                        + "FROM users.users u "
                        + "JOIN users.user_roles ur ON ur.user_id = u.id "
                        + "JOIN users.role_permissions rp ON rp.role_name = ur.role_name "
                        + "WHERE u.identity_id = ? AND u.is_active = TRUE",
                (rs, rowNum) -> new PermRow(rs.getObject("user_id", UUID.class), rs.getString("permission_code")),
                identityId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Set<String> perms = new LinkedHashSet<>();
        for (PermRow r : rows) {
            perms.add(r.code());
        }
        return Optional.of(new IPermissionService.PermissionsResponse(rows.get(0).userId(), Set.copyOf(perms)));
    }

    private List<FlatUserRow> queryFlat(String sql, Object... args) {
        return jdbc.query(
                sql,
                (rs, rowNum) -> new FlatUserRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("email"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("password_hash"),
                        rs.getString("identity_id"),
                        rs.getBoolean("is_active"),
                        rs.getTimestamp("created_at_utc").toInstant(),
                        rs.getString("role_name")),
                args);
    }

    private static Optional<User> toDomainUser(List<FlatUserRow> rows) {
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        FlatUserRow first = rows.get(0);
        List<Role> roles = rows.stream()
                .map(FlatUserRow::roleName)
                .filter(rn -> rn != null && !rn.isBlank())
                .distinct()
                .map(Role::fromName)
                .filter(r -> r != null)
                .toList();
        return Optional.of(User.rehydrate(
                first.id(),
                first.email(),
                first.firstName(),
                first.lastName(),
                first.passwordHash(),
                first.identityId(),
                first.active(),
                first.createdAtUtc(),
                roles));
    }
}
