import type { Category } from "./category.js";

export interface CategoryRepository {
  getById(id: string): Promise<Category | null>;
  existsBySlug(slug: string): Promise<boolean>;
  insert(category: Category): Promise<void>;
}
