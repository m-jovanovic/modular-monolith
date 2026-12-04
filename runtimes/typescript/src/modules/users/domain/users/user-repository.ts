import type { User } from "./user.js";

export interface UserRepository {
  getById(id: string): Promise<User | null>;
  getByIdentityId(identityId: string): Promise<User | null>;
  getByEmail(email: string): Promise<User | null>;
  existsByEmail(email: string): Promise<boolean>;
  insert(user: User): Promise<void>;
  update(user: User): Promise<void>;
}

export interface UsersUnitOfWork {
  runInTransaction<T>(work: (repo: UserRepository) => Promise<T>): Promise<T>;
}
