#[derive(Debug, Clone)]
pub struct ProvisionExternalUserCommand {
    pub identity_id: String,
    pub email: String,
    pub first_name: String,
    pub last_name: String,
}
