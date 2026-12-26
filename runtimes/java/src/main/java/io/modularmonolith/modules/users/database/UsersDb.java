package io.modularmonolith.modules.users.database;

import io.modularmonolith.common.PagedList;
import io.modularmonolith.common.SqlFilters;
import io.modularmonolith.common.auth.IPermissionService;
import io.modularmonolith.common.outbox.ModuleOutboxSupport;
import io.modularmonolith.modules.users.domain.users.Role;
import io.modularmonolith.modules.users.domain.users.User;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** The users module's database: its transaction boundary, aggregate persistence and outbox writes. */
public final class UsersDb {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;
    private final ModuleOutboxSupport outbox;

    public UsersDb(JdbcTemplate jdbc, TransactionTemplate transactionTemplate, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.transactionTemplate = transactionTemplate;
        this.outbox = outbox;
    }

    /** The unique index on email. */
    public static final String EMAIL_INDEX = "ix_users_email";
    /** The unique index on identity_id. */
    public static final String IDENTITY_ID_INDEX = "ix_users_identity_id";

    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }

    // ---- User ----
    private static final String USER_COLUMNS =
            "SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name ";
    private static final String USER_WITH_ROLES = USER_COLUMNS
            + "FROM users.users u LEFT JOIN users.user_roles ur ON ur.user_id = u.id ";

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


    /**
     * Loads the user for a change and locks its row until the transaction ends. The lock is taken first and the
     * roles read by a second statement: a joined read that waited for the lock would return the roles of its own
     * older snapshot, and writing those back would undo a role change committed meanwhile.
     */
    public Optional<User> getById(UUID id) {
        if (jdbc.queryForList("SELECT id FROM users.users WHERE id = ? FOR UPDATE", UUID.class, id).isEmpty()) {
            return Optional.empty();
        }
        List<FlatUserRow> rows = queryFlat(USER_WITH_ROLES + "WHERE u.id = ?", id);
        return toDomainUser(rows);
    }
    public Optional<User> getByIdentityId(String identityId) {
        List<FlatUserRow> rows = queryFlat(USER_WITH_ROLES + "WHERE u.identity_id = ?", identityId);
        return toDomainUser(rows);
    }
    public Optional<User> getByEmail(String email) {
        List<FlatUserRow> rows = queryFlat(USER_WITH_ROLES + "WHERE u.email = ?", email);
        return toDomainUser(rows);
    }
    public record LoginProfile(String email, String firstName, String lastName, List<String> roles, List<String> permissions) {
    }

    /** One snapshot after password verification. The left joins retain active accounts with no grants. */
    public Optional<LoginProfile> findActiveLogin(UUID userId, String identityId) {
        return jdbc.query(
                """
                SELECT u.email, u.first_name, u.last_name, ur.role_name, rp.permission_code
                FROM users.users u
                LEFT JOIN users.user_roles ur ON ur.user_id = u.id
                LEFT JOIN users.role_permissions rp ON rp.role_name = ur.role_name
                WHERE u.id = ? AND u.identity_id = ? AND u.is_active
                """,
                rs -> {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    String email = rs.getString("email");
                    String firstName = rs.getString("first_name");
                    String lastName = rs.getString("last_name");
                    Set<String> roles = new TreeSet<>();
                    Set<String> permissions = new TreeSet<>();
                    do {
                        Role role = Role.fromName(rs.getString("role_name"));
                        if (role != null) {
                            roles.add(role.name());
                        }
                        String permission = rs.getString("permission_code");
                        if (permission != null) {
                            permissions.add(permission);
                        }
                    } while (rs.next());
                    return Optional.of(new LoginProfile(email, firstName, lastName, List.copyOf(roles), List.copyOf(permissions)));
                },
                userId, identityId);
    }
    public boolean existsByEmail(String email) {
        Boolean exists = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM users.users WHERE email = ?)",
                Boolean.class,
                email);
        return Boolean.TRUE.equals(exists);
    }
    /** Tells whether any active user has the Admin role. */
    public boolean adminExists() {
        Boolean exists = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM users.user_roles r JOIN users.users u ON u.id = r.user_id "
                        + "WHERE r.role_name = ? AND u.is_active)",
                Boolean.class,
                Role.ADMIN.name());
        return Boolean.TRUE.equals(exists);
    }
    /**
     * Locks every active administrator until the transaction ends and tells whether one besides {@code userId}
     * remains. Call it before {@link #getById}: every caller then takes the row locks in the same order, and two
     * administrators who remove each other are handled one after the other.
     */
    public boolean lockOtherAdministrators(UUID userId) {
        return jdbc.queryForList(
                "SELECT u.id FROM users.users u JOIN users.user_roles r ON r.user_id = u.id "
                        + "WHERE r.role_name = ? AND u.is_active ORDER BY u.id FOR UPDATE",
                UUID.class,
                Role.ADMIN.name()).stream().anyMatch(id -> !id.equals(userId));
    }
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
    /**
     * Writes a profile change: only the name columns, as the other runtimes do. The roles and the other columns
     * are untouched, so they are not rewritten.
     */
    public void updateProfile(User user) {
        jdbc.update(
                "UPDATE users.users SET first_name = ?, last_name = ? WHERE id = ?",
                user.firstName(),
                user.lastName(),
                user.id());
        outbox.persistDomainEvents(List.of(user));
    }
    /** Writes only {@code is_active}, so roles this application does not know survive a status change. */
    public void updateStatus(User user) {
        jdbc.update("UPDATE users.users SET is_active = ? WHERE id = ?", user.isActive(), user.id());
    }
    public Optional<UserResponse> findUserById(UUID userId) {
        List<FlatUserRow> rows = queryFlat(USER_WITH_ROLES + "WHERE u.id = ?", userId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(toResponse(rows));
    }

    private static UserResponse toResponse(List<FlatUserRow> rows) {
        FlatUserRow first = rows.getFirst();
        List<String> roles = rows.stream()
                .map(FlatUserRow::roleName)
                .filter(r -> r != null && !r.isBlank())
                .distinct()
                .sorted()
                .toList();
        return new UserResponse(
                first.id(), first.email(), first.firstName(), first.lastName(), first.active(), first.createdAtUtc(), roles);
    }
    private static SqlFilters userFilters(String search, String role, String status) {
        SqlFilters filters = new SqlFilters();
        if (search != null) {
            filters.and("(first_name || ' ' || last_name || ' ' || email) COLLATE pg_c_utf8 ILIKE ?", "%" + search + "%");
        }
        if (role != null) {
            filters.and("id IN (SELECT r.user_id FROM users.user_roles r WHERE r.role_name = ?)", role);
        }
        if (status != null) {
            filters.and("(CASE WHEN is_active THEN 'Active' ELSE 'Deactivated' END) = ?", status);
        }
        return filters;
    }

    public PagedList<UserResponse> findUsersPage(String search, String role, String status, PagedList.Paging paging) {
        SqlFilters filters = userFilters(search, role, status);
        String where = filters.where();
        List<Object> args = new ArrayList<>(List.of(filters.args()));
        args.addAll(List.of(filters.args(paging.pageSize(), paging.offset())));
        int[] totalCount = {0};
        Map<UUID, List<FlatUserRow>> grouped = new LinkedHashMap<>();
        // Page the users before joining their roles. The count survives an offset past the last user.
        jdbc.query(
                "SELECT t.total_count, u.*, ur.role_name "
                        + "FROM (SELECT COUNT(*)::int AS total_count FROM users.users" + where + ") t "
                        + "LEFT JOIN (SELECT * FROM users.users" + where
                        + " ORDER BY created_at_utc DESC, id DESC LIMIT ? OFFSET ?) u ON true "
                        + "LEFT JOIN users.user_roles ur ON ur.user_id = u.id ORDER BY u.created_at_utc DESC, u.id DESC",
                (ResultSet rs) -> {
                    totalCount[0] = rs.getInt("total_count");
                    if (rs.getObject("id") != null) {
                        FlatUserRow row = mapUser(rs);
                        grouped.computeIfAbsent(row.id(), k -> new ArrayList<>()).add(row);
                    }
                },
                args.toArray());
        return PagedList.of(grouped.values().stream().map(UsersDb::toResponse).toList(), paging, totalCount[0]);
    }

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
        return jdbc.query(sql, (rs, rowNum) -> mapUser(rs), args);
    }

    private static FlatUserRow mapUser(ResultSet rs) throws SQLException {
        return new FlatUserRow(
                rs.getObject("id", UUID.class),
                rs.getString("email"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getString("password_hash"),
                rs.getString("identity_id"),
                rs.getBoolean("is_active"),
                rs.getTimestamp("created_at_utc").toInstant(),
                rs.getString("role_name"));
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
