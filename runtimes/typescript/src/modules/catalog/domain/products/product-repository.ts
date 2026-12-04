import type { CategoryRepository } from "../categories/category-repository.js";
import type { Product } from "./product.js";

export interface ProductRepository {
  getById(id: string): Promise<Product | null>;
  existsBySku(sku: string): Promise<boolean>;
  insert(product: Product): Promise<void>;
  update(product: Product): Promise<void>;
}

export interface CatalogUnitOfWork {
  runInTransaction<T>(
    work: (repos: { categories: CategoryRepository; products: ProductRepository }) => Promise<T>,
  ): Promise<T>;
}
