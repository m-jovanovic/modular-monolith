package infrastructure

import (
	"crypto/rand"
	"crypto/sha512"
	"crypto/subtle"
	"encoding/hex"
	"fmt"
	"strings"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"golang.org/x/crypto/pbkdf2"
)

const (
	pbkdf2SaltSize   = 16
	pbkdf2KeySize    = 32
	pbkdf2Iterations = 100_000
)

// PBKDF2PasswordHasher implements cross-runtime PBKDF2-HMAC-SHA512 hashing and constant-time verification.
type PBKDF2PasswordHasher struct{}

func NewPBKDF2PasswordHasher() *PBKDF2PasswordHasher {
	return &PBKDF2PasswordHasher{}
}

func (h *PBKDF2PasswordHasher) Hash(password string) (string, error) {
	salt := make([]byte, pbkdf2SaltSize)
	if _, err := rand.Read(salt); err != nil {
		return "", err
	}
	return h.HashWithSalt(password, salt), nil
}

func (h *PBKDF2PasswordHasher) HashWithSalt(password string, salt []byte) string {
	derived := pbkdf2.Key([]byte(password), salt, pbkdf2Iterations, pbkdf2KeySize, sha512.New)
	return fmt.Sprintf("%s-%s", strings.ToUpper(hex.EncodeToString(derived)), strings.ToUpper(hex.EncodeToString(salt)))
}

func (h *PBKDF2PasswordHasher) Verify(password, encodedHash string) bool {
	parts := strings.Split(encodedHash, "-")
	if len(parts) != 2 {
		return false
	}
	expectedHash, err1 := hex.DecodeString(parts[0])
	salt, err2 := hex.DecodeString(parts[1])
	if err1 != nil || err2 != nil || len(expectedHash) != pbkdf2KeySize || len(salt) == 0 {
		return false
	}
	candidate := pbkdf2.Key([]byte(password), salt, pbkdf2Iterations, pbkdf2KeySize, sha512.New)
	return subtle.ConstantTimeCompare(expectedHash, candidate) == 1
}

// JWTManager issues and validates HS256 JWTs for LocalJwt mode and extracts claims in Oidc mode.
type JWTManager struct {
	authMode      string
	issuer        string
	audience      string
	secretKey     []byte
	expMinutes    int
	oidcAuthority string
	oidcAudience  string
}

func NewJWTManager(cfg Config) *JWTManager {
	return &JWTManager{
		authMode:      cfg.AuthMode,
		issuer:        cfg.JwtIssuer,
		audience:      cfg.JwtAudience,
		secretKey:     []byte(cfg.JwtSecretKey),
		expMinutes:    cfg.JwtExpirationInMinutes,
		oidcAuthority: cfg.OidcAuthority,
		oidcAudience:  cfg.OidcAudience,
	}
}

type orbitJWTClaims struct {
	Email      string   `json:"email"`
	IdentityID string   `json:"identity_id,omitempty"`
	Roles      []string `json:"roles,omitempty"`
	GivenName  string   `json:"given_name,omitempty"`
	FamilyName string   `json:"family_name,omitempty"`
	jwt.RegisteredClaims
}

func (m *JWTManager) CreateToken(userID uuid.UUID, identityID, email string, roles []string) (string, error) {
	now := time.Now().UTC()
	claims := orbitJWTClaims{
		Email:      email,
		IdentityID: identityID,
		Roles:      roles,
		RegisteredClaims: jwt.RegisteredClaims{
			Subject:   userID.String(),
			Issuer:    m.issuer,
			Audience:  jwt.ClaimStrings{m.audience},
			IssuedAt:  jwt.NewNumericDate(now),
			ExpiresAt: jwt.NewNumericDate(now.Add(time.Duration(m.expMinutes) * time.Minute)),
			ID:        uuid.New().String(),
		},
	}

	tok := jwt.NewWithClaims(jwt.SigningMethodHS256, claims)
	return tok.SignedString(m.secretKey)
}

func (m *JWTManager) VerifyToken(tokenString string) (application.TokenClaims, error) {
	tokenString = strings.TrimSpace(tokenString)
	if tokenString == "" {
		return application.TokenClaims{}, fmt.Errorf("missing bearer token")
	}

	claims := &orbitJWTClaims{}
	opts := []jwt.ParserOption{
		jwt.WithValidMethods([]string{jwt.SigningMethodHS256.Alg()}),
		jwt.WithExpirationRequired(),
	}
	if !strings.EqualFold(m.authMode, "Oidc") {
		opts = append(opts, jwt.WithIssuer(m.issuer), jwt.WithAudience(m.audience))
	} else {
		if m.oidcAuthority != "" {
			opts = append(opts, jwt.WithIssuer(m.oidcAuthority))
		}
		if m.oidcAudience != "" {
			opts = append(opts, jwt.WithAudience(m.oidcAudience))
		}
	}

	parsed, err := jwt.ParseWithClaims(tokenString, claims, func(t *jwt.Token) (any, error) {
		return m.secretKey, nil
	}, opts...)
	if err != nil || !parsed.Valid {
		return application.TokenClaims{}, fmt.Errorf("invalid bearer token: %w", err)
	}

	sub := strings.TrimSpace(claims.Subject)
	if sub == "" {
		return application.TokenClaims{}, fmt.Errorf("missing sub claim")
	}

	identityID := strings.TrimSpace(claims.IdentityID)
	if identityID == "" {
		identityID = sub
	}

	firstName := strings.TrimSpace(claims.GivenName)
	lastName := strings.TrimSpace(claims.FamilyName)
	if firstName == "" && claims.Email != "" {
		firstName = strings.Split(claims.Email, "@")[0]
	}
	if lastName == "" {
		lastName = "User"
	}

	return application.TokenClaims{
		Subject:    sub,
		IdentityID: identityID,
		Email:      strings.TrimSpace(claims.Email),
		IsOIDC:     strings.EqualFold(m.authMode, "Oidc"),
		FirstName:  firstName,
		LastName:   lastName,
	}, nil
}
