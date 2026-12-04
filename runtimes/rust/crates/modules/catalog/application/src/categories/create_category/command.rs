#[derive(Debug, Clone)]
pub struct CreateCategoryCommand {
    pub slug: String,
    pub name: String,
    pub description: String,
}
