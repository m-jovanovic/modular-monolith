use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct UpdateUserProfileCommand {
    pub user_id: Uuid,
    pub first_name: String,
    pub last_name: String,
}
