package infrastructure

import (
	"context"
	"encoding/json"
	"errors"
	"sort"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
	userspres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/presentation"
)

const SchemaName = "users"

var usersOutboxQueries = infrastructure.OutboxSQL{
	InsertMessageSQL: `
		INSERT INTO users.outbox_messages (id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error)
		VALUES ($1, $2, $3, $4, $5, NULL, NULL)`,
	FetchPendingSQL: `
		SELECT id, type, content, trace_parent
		FROM users.outbox_messages
		WHERE processed_on_utc IS NULL
		ORDER BY occurred_on_utc ASC
		LIMIT $1
		FOR UPDATE SKIP LOCKED`,
	FetchConsumersSQL: `
		SELECT name
		FROM users.outbox_message_consumers
		WHERE outbox_message_id = $1`,
	InsertConsumerSQL: `
		INSERT INTO users.outbox_message_consumers (outbox_message_id, name)
		VALUES ($1, $2)
		ON CONFLICT DO NOTHING`,
	MarkProcessedSQL: `
		UPDATE users.outbox_messages
		SET processed_on_utc = $1, error = $2
		WHERE id = $3`,
	CountUnprocessedSQL: `
		SELECT COUNT(*)
		FROM users.outbox_messages
		WHERE processed_on_utc IS NULL`,
}

const usersMigrationDDL = `
CREATE SCHEMA IF NOT EXISTS users;

CREATE TABLE IF NOT EXISTS users.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS users.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON users.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS users.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS users.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS users.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS users.permissions (
    code varchar(100) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS users.roles (
    name varchar(50) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS users.role_permissions (
    role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE,
    permission_code varchar(100) NOT NULL REFERENCES users.permissions(code) ON DELETE CASCADE,
    PRIMARY KEY (role_name, permission_code)
);
CREATE INDEX IF NOT EXISTS ix_role_permissions_permission_code ON users.role_permissions (permission_code);

CREATE TABLE IF NOT EXISTS users.users (
    id uuid PRIMARY KEY,
    email varchar(256) NOT NULL,
    first_name varchar(100) NOT NULL,
    last_name varchar(100) NOT NULL,
    password_hash varchar(512) NULL,
    identity_id varchar(128) NOT NULL,
    is_active boolean NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_users_email ON users.users (email);
CREATE UNIQUE INDEX IF NOT EXISTS ix_users_identity_id ON users.users (identity_id);

CREATE TABLE IF NOT EXISTS users.user_roles (
    user_id uuid NOT NULL REFERENCES users.users(id) ON DELETE CASCADE,
    role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE,
    PRIMARY KEY (user_id, role_name)
);
CREATE INDEX IF NOT EXISTS ix_user_roles_role_name ON users.user_roles (role_name);

INSERT INTO users.permissions (code) VALUES
    ('users:read'),
    ('users:modify'),
    ('catalog:read'),
    ('catalog:modify'),
    ('inventory:read'),
    ('inventory:modify'),
    ('orders:read'),
    ('orders:create'),
    ('orders:manage'),
    ('shipments:read'),
    ('shipments:manage'),
    ('system:read')
ON CONFLICT DO NOTHING;

INSERT INTO users.roles (name) VALUES
    ('Admin'),
    ('CatalogManager'),
    ('WarehouseOperator'),
    ('Customer')
ON CONFLICT DO NOTHING;

INSERT INTO users.role_permissions (role_name, permission_code) VALUES
    ('Admin', 'users:read'),
    ('Admin', 'users:modify'),
    ('Admin', 'catalog:read'),
    ('Admin', 'catalog:modify'),
    ('Admin', 'inventory:read'),
    ('Admin', 'inventory:modify'),
    ('Admin', 'orders:read'),
    ('Admin', 'orders:create'),
    ('Admin', 'orders:manage'),
    ('Admin', 'shipments:read'),
    ('Admin', 'shipments:manage'),
    ('Admin', 'system:read'),
    ('CatalogManager', 'users:read'),
    ('CatalogManager', 'catalog:read'),
    ('CatalogManager', 'catalog:modify'),
    ('CatalogManager', 'inventory:read'),
    ('CatalogManager', 'orders:read'),
    ('CatalogManager', 'system:read'),
    ('WarehouseOperator', 'users:read'),
    ('WarehouseOperator', 'catalog:read'),
    ('WarehouseOperator', 'inventory:read'),
    ('WarehouseOperator', 'inventory:modify'),
    ('WarehouseOperator', 'orders:read'),
    ('WarehouseOperator', 'shipments:read'),
    ('WarehouseOperator', 'shipments:manage'),
    ('WarehouseOperator', 'system:read'),
    ('Customer', 'users:read'),
    ('Customer', 'catalog:read'),
    ('Customer', 'inventory:read'),
    ('Customer', 'orders:read'),
    ('Customer', 'orders:create'),
    ('Customer', 'shipments:read')
ON CONFLICT DO NOTHING;

INSERT INTO users.schema_migrations (version)
VALUES ('20261202105234_InitialCreate')
ON CONFLICT DO NOTHING;
`

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	_, err := pool.Exec(ctx, usersMigrationDDL)
	return err
}

type postgresStore struct {
	pool   *pgxpool.Pool
	signal *infrastructure.OutboxSignal
}

func (s *postgresStore) ExistsByEmail(ctx context.Context, email string) (bool, error) {
	const sql = `SELECT EXISTS (SELECT 1 FROM users.users WHERE email = $1)`
	var exists bool
	err := s.pool.QueryRow(ctx, sql, email).Scan(&exists)
	return exists, err
}

func (s *postgresStore) GetByID(ctx context.Context, id uuid.UUID) (*usersdomain.User, error) {
	const sql = `
		SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc
		FROM users.users
		WHERE id = $1`
	return s.loadUser(ctx, sql, id)
}

func (s *postgresStore) GetByEmail(ctx context.Context, email string) (*usersdomain.User, error) {
	const sql = `
		SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc
		FROM users.users
		WHERE email = $1`
	return s.loadUser(ctx, sql, email)
}

func (s *postgresStore) GetByIdentityID(ctx context.Context, identityID string) (*usersdomain.User, error) {
	const sql = `
		SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc
		FROM users.users
		WHERE identity_id = $1`
	return s.loadUser(ctx, sql, identityID)
}

func (s *postgresStore) loadUser(ctx context.Context, query string, arg any) (*usersdomain.User, error) {
	var u usersdomain.User
	err := s.pool.QueryRow(ctx, query, arg).Scan(
		&u.ID,
		&u.Email,
		&u.FirstName,
		&u.LastName,
		&u.PasswordHash,
		&u.IdentityID,
		&u.IsActive,
		&u.CreatedAtUTC,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}

	const rolesSQL = `SELECT role_name FROM users.user_roles WHERE user_id = $1 ORDER BY role_name ASC`
	rows, err := s.pool.Query(ctx, rolesSQL, u.ID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	for rows.Next() {
		var rName string
		if err := rows.Scan(&rName); err != nil {
			return nil, err
		}
		if r, ok := usersdomain.RoleFromName(rName); ok {
			u.Roles = append(u.Roles, r)
		}
	}
	return &u, rows.Err()
}

func (s *postgresStore) InsertUser(ctx context.Context, user *usersdomain.User) error {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	const insertUserSQL = `
		INSERT INTO users.users (id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc)
		VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`
	if _, err := tx.Exec(
		ctx,
		insertUserSQL,
		user.ID,
		user.Email,
		user.FirstName,
		user.LastName,
		user.PasswordHash,
		user.IdentityID,
		user.IsActive,
		user.CreatedAtUTC,
	); err != nil {
		return err
	}

	const insertRoleSQL = `INSERT INTO users.user_roles (user_id, role_name) VALUES ($1, $2) ON CONFLICT DO NOTHING`
	for _, r := range user.Roles {
		if _, err := tx.Exec(ctx, insertRoleSQL, user.ID, string(r)); err != nil {
			return err
		}
	}

	events := user.DomainEvents()
	if err := infrastructure.InsertOutboxEvents(ctx, tx, usersOutboxQueries.InsertMessageSQL, events); err != nil {
		return err
	}

	if err := tx.Commit(ctx); err != nil {
		return err
	}
	user.ClearDomainEvents()
	if len(events) > 0 {
		s.signal.Notify()
	}
	return nil
}

func (s *postgresStore) SaveUser(ctx context.Context, user *usersdomain.User) error {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	const updateSQL = `
		UPDATE users.users
		SET email = $2, first_name = $3, last_name = $4, password_hash = $5, identity_id = $6, is_active = $7
		WHERE id = $1`
	if _, err := tx.Exec(
		ctx,
		updateSQL,
		user.ID,
		user.Email,
		user.FirstName,
		user.LastName,
		user.PasswordHash,
		user.IdentityID,
		user.IsActive,
	); err != nil {
		return err
	}

	const deleteRolesSQL = `DELETE FROM users.user_roles WHERE user_id = $1`
	if _, err := tx.Exec(ctx, deleteRolesSQL, user.ID); err != nil {
		return err
	}

	const insertRoleSQL = `INSERT INTO users.user_roles (user_id, role_name) VALUES ($1, $2)`
	for _, r := range user.Roles {
		if _, err := tx.Exec(ctx, insertRoleSQL, user.ID, string(r)); err != nil {
			return err
		}
	}

	events := user.DomainEvents()
	if err := infrastructure.InsertOutboxEvents(ctx, tx, usersOutboxQueries.InsertMessageSQL, events); err != nil {
		return err
	}

	if err := tx.Commit(ctx); err != nil {
		return err
	}
	user.ClearDomainEvents()
	if len(events) > 0 {
		s.signal.Notify()
	}
	return nil
}

func (s *postgresStore) QueryUserByID(ctx context.Context, id uuid.UUID) (*usersapp.UserResponse, error) {
	const sql = `
		SELECT u.id, u.email, u.first_name, u.last_name, u.is_active, u.created_at_utc, ur.role_name
		FROM users.users u
		LEFT JOIN users.user_roles ur ON ur.user_id = u.id
		WHERE u.id = $1`

	rows, err := s.pool.Query(ctx, sql, id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var found bool
	var resp usersapp.UserResponse
	roleSet := make(map[string]struct{})
	for rows.Next() {
		var uid uuid.UUID
		var email, firstName, lastName string
		var isActive bool
		var createdAt time.Time
		var roleName *string
		if err := rows.Scan(&uid, &email, &firstName, &lastName, &isActive, &createdAt, &roleName); err != nil {
			return nil, err
		}
		if !found {
			found = true
			resp = usersapp.UserResponse{
				ID:           uid.String(),
				Email:        email,
				FirstName:    firstName,
				LastName:     lastName,
				IsActive:     isActive,
				CreatedAtUTC: domain.FormatUTC(createdAt),
			}
		}
		if roleName != nil && *roleName != "" {
			roleSet[*roleName] = struct{}{}
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if !found {
		return nil, nil
	}
	roles := make([]string, 0, len(roleSet))
	for r := range roleSet {
		roles = append(roles, r)
	}
	sort.Strings(roles)
	resp.Roles = roles
	return &resp, nil
}

func (s *postgresStore) QueryAllUsers(ctx context.Context) ([]usersapp.UserResponse, error) {
	const sql = `
		SELECT u.id, u.email, u.first_name, u.last_name, u.is_active, u.created_at_utc, ur.role_name
		FROM users.users u
		LEFT JOIN users.user_roles ur ON ur.user_id = u.id
		ORDER BY u.created_at_utc DESC`

	rows, err := s.pool.Query(ctx, sql)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	type agg struct {
		resp  usersapp.UserResponse
		roles map[string]struct{}
	}
	order := make([]uuid.UUID, 0)
	byID := make(map[uuid.UUID]*agg)

	for rows.Next() {
		var uid uuid.UUID
		var email, firstName, lastName string
		var isActive bool
		var createdAt time.Time
		var roleName *string
		if err := rows.Scan(&uid, &email, &firstName, &lastName, &isActive, &createdAt, &roleName); err != nil {
			return nil, err
		}
		entry, exists := byID[uid]
		if !exists {
			entry = &agg{
				resp: usersapp.UserResponse{
					ID:           uid.String(),
					Email:        email,
					FirstName:    firstName,
					LastName:     lastName,
					IsActive:     isActive,
					CreatedAtUTC: domain.FormatUTC(createdAt),
				},
				roles: make(map[string]struct{}),
			}
			byID[uid] = entry
			order = append(order, uid)
		}
		if roleName != nil && *roleName != "" {
			entry.roles[*roleName] = struct{}{}
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}

	result := make([]usersapp.UserResponse, 0, len(order))
	for _, uid := range order {
		entry := byID[uid]
		roles := make([]string, 0, len(entry.roles))
		for r := range entry.roles {
			roles = append(roles, r)
		}
		sort.Strings(roles)
		entry.resp.Roles = roles
		result = append(result, entry.resp)
	}
	return result, nil
}

func (s *postgresStore) QueryUserPermissions(ctx context.Context, identityID string) (application.UserPermissions, bool, error) {
	const sql = `
		SELECT DISTINCT u.id, rp.permission_code
		FROM users.users u
		JOIN users.user_roles ur ON ur.user_id = u.id
		JOIN users.role_permissions rp ON rp.role_name = ur.role_name
		WHERE u.identity_id = $1 AND u.is_active = TRUE`

	rows, err := s.pool.Query(ctx, sql, identityID)
	if err != nil {
		return application.UserPermissions{}, false, err
	}
	defer rows.Close()

	var found bool
	var uid uuid.UUID
	perms := make(map[string]struct{})
	for rows.Next() {
		var p string
		if err := rows.Scan(&uid, &p); err != nil {
			return application.UserPermissions{}, false, err
		}
		found = true
		perms[p] = struct{}{}
	}
	if err := rows.Err(); err != nil {
		return application.UserPermissions{}, false, err
	}
	if !found {
		return application.UserPermissions{}, false, nil
	}
	return application.UserPermissions{UserID: uid, Permissions: perms}, true, nil
}

// PermissionServiceAdapter exposes Users module permission lookups + OIDC JIT provisioning via common/application.PermissionService.
type PermissionServiceAdapter struct {
	svc *usersapp.Service
}

func (a *PermissionServiceAdapter) GetUserPermissions(ctx context.Context, identityID string) (domain.Result[application.UserPermissions], error) {
	return a.svc.GetUserPermissions(ctx, identityID)
}

func (a *PermissionServiceAdapter) GetOrProvisionExternalUser(ctx context.Context, ext application.ExternalIdentity) (domain.Result[application.UserPermissions], error) {
	provRes, err := a.svc.ProvisionExternalUser(ctx, usersapp.ProvisionExternalUserCommand{
		IdentityID: ext.IdentityID,
		Email:      ext.Email,
		FirstName:  ext.FirstName,
		LastName:   ext.LastName,
	})
	if err != nil {
		return domain.Result[application.UserPermissions]{}, err
	}
	if provRes.IsFailure() {
		return domain.Failure[application.UserPermissions](provRes.Error()), nil
	}
	return a.svc.GetUserPermissions(ctx, ext.IdentityID)
}

// Module bundles the wired Users bounded context components.
type Module struct {
	Service           *usersapp.Service
	PermissionService application.PermissionService
	Endpoints         *userspres.Endpoints
	Outbox            *infrastructure.OutboxProcessor
}

func NewModule(
	pool *pgxpool.Pool,
	cfg infrastructure.Config,
	hasher usersdomain.PasswordHasher,
	jwtMgr *infrastructure.JWTManager,
	clock application.Clock,
	cache application.Cache,
	eventBus application.EventBus,
	tracer application.SpanRecorder,
) (*Module, *presentation.Guard) {
	signal := infrastructure.NewOutboxSignal()
	store := &postgresStore{pool: pool, signal: signal}
	svc := usersapp.NewService(store, hasher, jwtMgr, clock, cache, eventBus)
	permSvc := &PermissionServiceAdapter{svc: svc}
	guard := presentation.NewGuard(jwtMgr, permSvc, cache, cfg.OidcAutoProvisionUsers)
	endpoints := userspres.NewEndpoints(svc, guard, cfg.AuthMode)

	dispatchers := map[string][]infrastructure.DomainEventDispatcher{
		usersdomain.EventTypeUserRegistered: {
			{
				HandlerName: "UserRegisteredDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt usersdomain.UserRegisteredDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleUserRegisteredDomainEvent(ctx, evt)
				},
			},
		},
		usersdomain.EventTypeUserProfileUpdated: {
			{
				HandlerName: "UserProfileUpdatedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt usersdomain.UserProfileUpdatedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleUserProfileUpdatedDomainEvent(ctx, evt)
				},
			},
		},
	}

	outbox := infrastructure.NewOutboxProcessor("Users", pool, usersOutboxQueries, signal, dispatchers, tracer)
	return &Module{
		Service:           svc,
		PermissionService: permSvc,
		Endpoints:         endpoints,
		Outbox:            outbox,
	}, guard
}
