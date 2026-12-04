package users

import (
	"context"
	"errors"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/infrastructure/outbox"
)

type Store struct {
	pool   *pgxpool.Pool
	signal *infrastructure.OutboxSignal
}

func NewStore(pool *pgxpool.Pool, signal *infrastructure.OutboxSignal) *Store {
	return &Store{pool: pool, signal: signal}
}

func (s *Store) ExistsByEmail(ctx context.Context, email string) (bool, error) {
	const sql = `SELECT EXISTS (SELECT 1 FROM users.users WHERE email = $1)`
	var exists bool
	err := s.pool.QueryRow(ctx, sql, email).Scan(&exists)
	return exists, err
}

func (s *Store) GetByID(ctx context.Context, id uuid.UUID) (*usersdomain.User, error) {
	const sql = `
		SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc
		FROM users.users
		WHERE id = $1`
	return s.loadUser(ctx, sql, id)
}

func (s *Store) GetByEmail(ctx context.Context, email string) (*usersdomain.User, error) {
	const sql = `
		SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc
		FROM users.users
		WHERE email = $1`
	return s.loadUser(ctx, sql, email)
}

func (s *Store) GetByIdentityID(ctx context.Context, identityID string) (*usersdomain.User, error) {
	const sql = `
		SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc
		FROM users.users
		WHERE identity_id = $1`
	return s.loadUser(ctx, sql, identityID)
}

func (s *Store) loadUser(ctx context.Context, query string, arg any) (*usersdomain.User, error) {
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

func (s *Store) InsertUser(ctx context.Context, user *usersdomain.User) error {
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
	if err := infrastructure.InsertOutboxEvents(ctx, tx, outbox.Queries.InsertMessageSQL, events); err != nil {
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

func (s *Store) SaveUser(ctx context.Context, user *usersdomain.User) error {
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
	if err := infrastructure.InsertOutboxEvents(ctx, tx, outbox.Queries.InsertMessageSQL, events); err != nil {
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
