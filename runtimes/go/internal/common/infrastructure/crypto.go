package infrastructure

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/sha512"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/coreos/go-oidc/v3/oidc"
	"github.com/golang-jwt/jwt/v5"
	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"golang.org/x/crypto/argon2"
	"golang.org/x/crypto/pbkdf2"
)

const (
	argon2SaltSize    = 16
	argon2KeySize     = 32
	argon2MemoryKiB   = 19_456
	argon2Iterations  = 2
	argon2Parallelism = 1

	legacyPbkdf2KeySize    = 32
	legacyPbkdf2Iterations = 100_000
)

// Argon2idPasswordHasher implements cross-runtime Argon2id PHC hashing with legacy PBKDF2-HMAC-SHA512 fallback.
type Argon2idPasswordHasher struct{}

func NewArgon2idPasswordHasher() *Argon2idPasswordHasher {
	return &Argon2idPasswordHasher{}
}

func (h *Argon2idPasswordHasher) Hash(password string) (string, error) {
	salt := make([]byte, argon2SaltSize)
	if _, err := rand.Read(salt); err != nil {
		return "", err
	}
	return h.HashWithSalt(password, salt), nil
}

func (h *Argon2idPasswordHasher) HashWithSalt(password string, salt []byte) string {
	derived := argon2.IDKey([]byte(password), salt, argon2Iterations, argon2MemoryKiB, argon2Parallelism, argon2KeySize)
	return fmt.Sprintf(
		"$argon2id$v=%d$m=%d,t=%d,p=%d$%s$%s",
		argon2.Version,
		argon2MemoryKiB,
		argon2Iterations,
		argon2Parallelism,
		base64.RawStdEncoding.EncodeToString(salt),
		base64.RawStdEncoding.EncodeToString(derived),
	)
}

func (h *Argon2idPasswordHasher) Verify(password, encodedHash string) bool {
	if strings.HasPrefix(encodedHash, "$argon2id$") {
		return verifyArgon2idPHC(password, encodedHash)
	}
	return verifyLegacyPBKDF2(password, encodedHash)
}

func verifyArgon2idPHC(password, encodedHash string) bool {
	parts := strings.Split(encodedHash, "$")
	if len(parts) != 6 || parts[1] != "argon2id" || parts[2] != "v=19" {
		return false
	}

	var memoryKiB uint32
	var iterations uint32
	var parallelism uint8
	for _, token := range strings.Split(parts[3], ",") {
		kv := strings.SplitN(token, "=", 2)
		if len(kv) != 2 {
			return false
		}
		v, err := strconv.ParseUint(kv[1], 10, 32)
		if err != nil {
			return false
		}
		switch kv[0] {
		case "m":
			memoryKiB = uint32(v)
		case "t":
			iterations = uint32(v)
		case "p":
			if v > 16 {
				return false
			}
			parallelism = uint8(v)
		default:
			return false
		}
	}

	if memoryKiB < 8 || memoryKiB > 524_288 || iterations < 1 || iterations > 32 || parallelism < 1 {
		return false
	}

	salt, err1 := base64.RawStdEncoding.DecodeString(parts[4])
	expectedHash, err2 := base64.RawStdEncoding.DecodeString(parts[5])
	if err1 != nil || err2 != nil || len(salt) < 8 || len(expectedHash) < 16 {
		return false
	}

	candidate := argon2.IDKey([]byte(password), salt, iterations, memoryKiB, parallelism, uint32(len(expectedHash)))
	return subtle.ConstantTimeCompare(expectedHash, candidate) == 1
}

func verifyLegacyPBKDF2(password, encodedHash string) bool {
	parts := strings.Split(encodedHash, "-")
	if len(parts) != 2 {
		return false
	}
	expectedHash, err1 := hex.DecodeString(parts[0])
	salt, err2 := hex.DecodeString(parts[1])
	if err1 != nil || err2 != nil || len(expectedHash) != legacyPbkdf2KeySize || len(salt) == 0 {
		return false
	}
	candidate := pbkdf2.Key([]byte(password), salt, legacyPbkdf2Iterations, legacyPbkdf2KeySize, sha512.New)
	return subtle.ConstantTimeCompare(expectedHash, candidate) == 1
}

// JWTManager issues and validates HS512 JWTs for LocalJwt mode and verifies asymmetric JWKS JWTs in Oidc mode.
type JWTManager struct {
	authMode            string
	issuer              string
	audience            string
	secretKey           []byte
	expMinutes          int
	oidcAuthority       string
	oidcAudience        string
	oidcMetadataAddress string
	oidcRequireHttps    bool

	oidcMu       sync.Mutex
	oidcVerifier *oidc.IDTokenVerifier
}

func NewJWTManager(cfg Config) *JWTManager {
	return &JWTManager{
		authMode:            cfg.AuthMode,
		issuer:              cfg.JwtIssuer,
		audience:            cfg.JwtAudience,
		secretKey:           []byte(cfg.JwtSecretKey),
		expMinutes:          cfg.JwtExpirationInMinutes,
		oidcAuthority:       strings.TrimRight(strings.TrimSpace(cfg.OidcAuthority), "/"),
		oidcAudience:        strings.TrimSpace(cfg.OidcAudience),
		oidcMetadataAddress: strings.TrimSpace(cfg.OidcMetadataAddress),
		oidcRequireHttps:    cfg.OidcRequireHttpsMetadata,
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
			NotBefore: jwt.NewNumericDate(now),
			ExpiresAt: jwt.NewNumericDate(now.Add(time.Duration(m.expMinutes) * time.Minute)),
			ID:        uuid.New().String(),
		},
	}

	tok := jwt.NewWithClaims(jwt.SigningMethodHS512, claims)
	return tok.SignedString(m.secretKey)
}

func (m *JWTManager) VerifyToken(tokenString string) (application.TokenClaims, error) {
	tokenString = strings.TrimSpace(tokenString)
	if tokenString == "" {
		return application.TokenClaims{}, fmt.Errorf("missing bearer token")
	}

	if strings.EqualFold(m.authMode, "Oidc") {
		return m.verifyOIDCToken(tokenString)
	}

	claims := &orbitJWTClaims{}
	opts := []jwt.ParserOption{
		jwt.WithValidMethods([]string{jwt.SigningMethodHS512.Alg()}),
		jwt.WithExpirationRequired(),
		jwt.WithLeeway(30 * time.Second),
		jwt.WithIssuer(m.issuer),
		jwt.WithAudience(m.audience),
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
		IsOIDC:     false,
		FirstName:  firstName,
		LastName:   lastName,
	}, nil
}

func (m *JWTManager) getOIDCVerifier(ctx context.Context) (*oidc.IDTokenVerifier, error) {
	m.oidcMu.Lock()
	defer m.oidcMu.Unlock()

	if m.oidcVerifier != nil {
		return m.oidcVerifier, nil
	}
	if m.oidcAuthority == "" {
		return nil, fmt.Errorf("oidc authority is not configured")
	}

	discoveryBase := m.oidcAuthority
	if m.oidcMetadataAddress != "" {
		discoveryBase = strings.TrimRight(
			strings.TrimSuffix(m.oidcMetadataAddress, "/.well-known/openid-configuration"),
			"/",
		)
	}
	if m.oidcRequireHttps && (!strings.HasPrefix(strings.ToLower(m.oidcAuthority), "https://") || !strings.HasPrefix(strings.ToLower(discoveryBase), "https://")) {
		return nil, fmt.Errorf("oidc authority must use https when RequireHttpsMetadata is enabled")
	}

	discoveryCtx := ctx
	if discoveryBase != m.oidcAuthority {
		discoveryCtx = oidc.InsecureIssuerURLContext(ctx, m.oidcAuthority)
	}

	provider, err := oidc.NewProvider(discoveryCtx, discoveryBase)
	if err != nil {
		return nil, fmt.Errorf("oidc discovery failed: %w", err)
	}

	verifier := provider.Verifier(&oidc.Config{
		ClientID:          m.oidcAudience,
		SkipClientIDCheck: false,
		SupportedSigningAlgs: []string{
			oidc.RS256, oidc.RS384, oidc.RS512,
			oidc.PS256, oidc.PS384, oidc.PS512,
			oidc.ES256, oidc.ES384, oidc.ES512,
			"EdDSA",
		},
	})
	m.oidcVerifier = verifier
	return verifier, nil
}

func (m *JWTManager) verifyOIDCToken(tokenString string) (application.TokenClaims, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	verifier, err := m.getOIDCVerifier(ctx)
	if err != nil {
		return application.TokenClaims{}, err
	}

	idToken, err := verifier.Verify(ctx, tokenString)
	if err != nil {
		return application.TokenClaims{}, fmt.Errorf("invalid oidc bearer token: %w", err)
	}

	var raw struct {
		Subject           string `json:"sub"`
		OID               string `json:"oid"`
		Email             string `json:"email"`
		PreferredUsername string `json:"preferred_username"`
		UPN               string `json:"upn"`
		GivenName         string `json:"given_name"`
		FamilyName        string `json:"family_name"`
		Name              string `json:"name"`
	}
	if err := idToken.Claims(&raw); err != nil {
		return application.TokenClaims{}, fmt.Errorf("failed parsing oidc claims: %w", err)
	}

	sub := strings.TrimSpace(raw.Subject)
	if sub == "" {
		sub = strings.TrimSpace(raw.OID)
	}
	if sub == "" {
		return application.TokenClaims{}, fmt.Errorf("missing sub claim in oidc token")
	}

	identityDigest := fmt.Sprintf("%x", sha256.Sum256([]byte(idToken.Issuer+"\x00"+sub)))
	email := strings.ToLower(firstNonEmpty(raw.Email, raw.PreferredUsername, raw.UPN))
	if email == "" {
		email = identityDigest + "@external.idp.local"
	}

	firstName := strings.TrimSpace(raw.GivenName)
	lastName := strings.TrimSpace(raw.FamilyName)
	if firstName == "" {
		fullName := strings.TrimSpace(raw.Name)
		if fullName != "" {
			parts := strings.SplitN(fullName, " ", 2)
			firstName = parts[0]
			if lastName == "" && len(parts) > 1 {
				lastName = strings.TrimSpace(parts[1])
			}
		} else {
			firstName = strings.Split(email, "@")[0]
		}
	}
	if lastName == "" {
		lastName = "User"
	}

	return application.TokenClaims{
		Subject:    sub,
		IdentityID: "oidc:" + identityDigest,
		Email:      email,
		IsOIDC:     true,
		FirstName:  firstName,
		LastName:   lastName,
	}, nil
}
