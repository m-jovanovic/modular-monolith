package main

import (
	"bytes"
	"context"
	"log/slog"
	"net/http"
	"strings"
	"testing"
	"time"
)

// A new installation without demo data gets its first administrator from the configuration.
func TestFirstAdministrator(t *testing.T) {
	dbURL := testDatabase(t, "first_admin")
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	pool, err := connectPoolWithRetry(ctx, dbURL, 10*time.Second)
	if err != nil {
		t.Fatalf("connectPoolWithRetry failed: %v", err)
	}
	defer pool.Close()
	// It reads what the process logs, so it does not run in parallel with the other tests.
	previousLogger := slog.Default()
	defer slog.SetDefault(previousLogger)

	const email, password = "owner@example.com", "Owner!Passw0rd"
	var active *App
	start := func(email, password string) http.Handler {
		t.Helper()
		cfg := baseTestConfig(dbURL)
		cfg.SeedDemoData = false
		cfg.FirstAdminEmail, cfg.FirstAdminPassword = email, password
		app, err := newApp(ctx, pool, cfg)
		if err != nil {
			t.Fatalf("newApp failed: %v", err)
		}
		active = app
		return app.Handler
	}
	// newApp installs its own logger. Repeat only refused attempts to inspect the reason.
	refusalLog := func(email, password string) string {
		t.Helper()
		start(email, password)
		var logs bytes.Buffer
		slog.SetDefault(slog.New(slog.NewTextHandler(&logs, nil)))
		if err := active.Users.EnsureFirstAdmin(ctx, email, password); err != nil {
			t.Fatal(err)
		}
		return logs.String()
	}
	admins := func() (n int) {
		t.Helper()
		if err := pool.QueryRow(ctx, "SELECT count(*) FROM users.user_roles WHERE role_name = 'Admin'").Scan(&n); err != nil {
			t.Fatal(err)
		}
		return n
	}
	register := func(handler http.Handler, email, password string) {
		t.Helper()
		if rec := doJSON(t, handler, http.MethodPost, "/api/users/register", "", map[string]string{
			"email": email, "password": password, "firstName": "Ada", "lastName": "Lovelace",
		}); rec.Code != http.StatusCreated {
			t.Fatalf("register %s: %d %s", email, rec.Code, rec.Body)
		}
	}

	// Nothing configured: nobody is an administrator.
	handler := start("", "")
	register(handler, "squatter@example.com", "Squatter!Passw0rd")
	register(handler, "ada@example.com", "Ada!Passw0rd")
	if admins() != 0 {
		t.Fatal("registration must never create an administrator")
	}

	// Somebody else registered the configured email, or the password is too weak: no administrator, the host still starts.
	if logs := refusalLog("squatter@example.com", password); admins() != 0 || !strings.Contains(logs, "registered with a different password") {
		t.Fatalf("an account with another password must not be promoted: %s", logs)
	}
	if logs := refusalLog(email, "short"); admins() != 0 || !strings.Contains(logs, "first administrator was not created") {
		t.Fatalf("a weak password must be refused: %s", logs)
	}

	// Another transaction can deactivate the account between password verification and promotion.
	register(handler, "disabled@example.com", password)
	var logs bytes.Buffer
	slog.SetDefault(slog.New(slog.NewTextHandler(&logs, nil)))
	whileHolding(t, ctx, pool, "%FROM users.users%FOR UPDATE",
		[]string{"UPDATE users.users SET is_active = false WHERE email = 'disabled@example.com'"},
		func() int {
			if err := active.Users.EnsureFirstAdmin(ctx, "disabled@example.com", password); err != nil {
				t.Errorf("refusing a disabled account must leave startup available: %v", err)
			}
			return 0
		})
	if admins() != 0 || strings.Contains(logs.String(), "Password can now be removed") || !strings.Contains(logs.String(), "first administrator was not created") {
		t.Fatalf("a skipped promotion must not report success: %s", logs.String())
	}

	// The operator's own account is promoted when the configured password is its password.
	handler = start(" ADA@example.com ", "Ada!Passw0rd")
	if got := loginAs(t, handler, "ada@example.com", "Ada!Passw0rd"); len(got.Roles) != 1 || got.Roles[0] != "Admin" {
		t.Fatalf("expected ada to be the administrator, got %v", got.Roles)
	}

	// With an administrator in place the setting does nothing.
	if start(email, password); admins() != 1 {
		t.Fatalf("expected one administrator, got %d", admins())
	}

	// On a database without one, the account is created and can use an administrator's endpoint.
	if _, err := pool.Exec(ctx, "DELETE FROM users.user_roles WHERE role_name = 'Admin'"); err != nil {
		t.Fatal(err)
	}
	handler = start(email, password)
	owner := loginAs(t, handler, email, password)
	if rec := doJSON(t, handler, http.MethodGet, "/api/users", owner.AccessToken, nil); rec.Code != http.StatusOK || admins() != 1 {
		t.Fatalf("the first administrator must be able to list users: %d, %d administrators", rec.Code, admins())
	}
}
