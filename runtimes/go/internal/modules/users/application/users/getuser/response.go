package getuser

type UserResponse struct {
	ID           string   `json:"id"`
	Email        string   `json:"email"`
	FirstName    string   `json:"firstName"`
	LastName     string   `json:"lastName"`
	IsActive     bool     `json:"isActive"`
	CreatedAtUTC string   `json:"createdAtUtc"`
	Roles        []string `json:"roles"`
}
