use orbit_common_infrastructure::{hash_password, verify_password};
use orbit_users_application::PasswordHasher;

pub(crate) struct Argon2idPasswordHasher;

impl PasswordHasher for Argon2idPasswordHasher {
    fn hash(&self, password: &str) -> String {
        hash_password(password)
    }

    fn verify(&self, password: &str, encoded_hash: &str) -> bool {
        verify_password(password, encoded_hash)
    }
}
