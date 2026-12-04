use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct ChangeUserRoleCommand {
    pub user_id: Uuid,
    pub role_name: String,
}
