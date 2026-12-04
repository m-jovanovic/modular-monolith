package loginuser

type AuthTokenResponse struct {
	AccessToken string   `json:"accessToken"`
	UserID      string   `json:"userId"`
	Email       string   `json:"email"`
	FirstName   string   `json:"firstName"`
	LastName    string   `json:"lastName"`
	Roles       []string `json:"roles"`
	Permissions []string `json:"permissions"`
}
