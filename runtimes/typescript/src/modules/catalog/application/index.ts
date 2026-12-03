import {
  type Clock,
  type CommandHandler,
  type DbQueryExecutor,
  type DomainEventHandler,
  type IEventBus,
  type PagedList,
  type QueryHandler,
  createPagedList,
  isValidUuid,
  withValidation,
} from "../../../common/application/index.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import {
  CatalogErrors,
  type CatalogUnitOfWork,
  Category,
  Product,
  type ProductDiscontinuedDomainEvent,
  type ProductPriceUpdatedDomainEvent,
  type ProductPublishedDomainEvent,
} from "../domain/index.js";
import {
  createProductDiscontinuedIntegrationEvent,
  createProductPriceUpdatedIntegrationEvent,
  createProductPublishedIntegrationEvent,
} from "../integration-events/index.js";

const SLUG_OR_SKU_REGEX = /^[a-zA-Z0-9-]+$/;

export interface CategoryResponse {
  readonly id: string;
  readonly slug: string;
  readonly name: string;
  readonly description: string;
  readonly productCount: number;
  readonly createdAtUtc: string;
}

export interface ProductResponse {
  readonly id: string;
  readonly categoryId: string;
  readonly categoryName: string;
  readonly sku: string;
  readonly name: string;
  readonly description: string;
  readonly unitPrice: number;
  readonly currency: string;
  readonly weightGrams: number;
  readonly initialStockQuantity: number;
  readonly reorderThreshold: number;
  readonly status: string;
  readonly createdAtUtc: string;
  readonly updatedAtUtc: string;
}

export interface CreateCategoryCommand {
  readonly slug: string;
  readonly name: string;
  readonly description: string;
}

function validateCreateCategory(cmd: CreateCategoryCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (
    typeof cmd.slug !== "string" ||
    cmd.slug.trim().length === 0 ||
    cmd.slug.length > 80 ||
    !SLUG_OR_SKU_REGEX.test(cmd.slug)
  ) {
    errors.push(
      Errors.validationItem(
        "Slug.Invalid",
        "Category slug is required, max 80 chars, and may only contain alphanumeric characters and hyphens.",
      ),
    );
  }
  if (typeof cmd.name !== "string" || cmd.name.trim().length === 0 || cmd.name.length > 120) {
    errors.push(
      Errors.validationItem("Name.Invalid", "Category name is required and must be <= 120 characters."),
    );
  }
  if (typeof cmd.description !== "string" || cmd.description.length > 500) {
    errors.push(
      Errors.validationItem("Description.Invalid", "Category description must be <= 500 characters."),
    );
  }
  return errors;
}

export function createCreateCategoryCommandHandler(deps: {
  unitOfWork: CatalogUnitOfWork;
  clock: Clock;
}): CommandHandler<CreateCategoryCommand, string> {
  return withValidation(validateCreateCategory, {
    async handle(command: CreateCategoryCommand): Promise<Result<string>> {
      const slug = command.slug.trim().toLowerCase();
      return deps.unitOfWork.runInTransaction(async ({ categories }) => {
        if (await categories.existsBySlug(slug)) {
          return Result.fail<string>(CatalogErrors.categorySlugAlreadyExists);
        }

        const catResult = Category.create({
          slug,
          name: command.name,
          description: command.description,
          createdAtUtc: deps.clock.utcNow(),
        });
        if (catResult.isFailure) {
          return Result.fail<string>(catResult.error);
        }

        await categories.insert(catResult.value);
        return Result.ok(catResult.value.id);
      });
    },
  });
}

export interface CreateProductCommand {
  readonly categoryId: string;
  readonly sku: string;
  readonly name: string;
  readonly description: string;
  readonly unitPrice: number;
  readonly currency: string;
  readonly weightGrams: number;
  readonly initialStockQuantity: number;
  readonly reorderThreshold: number;
  readonly publishImmediately: boolean;
}

function validateCreateProduct(cmd: CreateProductCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidUuid(cmd.categoryId)) {
    errors.push(Errors.validationItem("CategoryId.Invalid", "A valid categoryId UUID is required."));
  }
  if (
    typeof cmd.sku !== "string" ||
    cmd.sku.trim().length === 0 ||
    cmd.sku.length > 40 ||
    !SLUG_OR_SKU_REGEX.test(cmd.sku)
  ) {
    errors.push(
      Errors.validationItem(
        "Sku.Invalid",
        "SKU is required, max 40 chars, and may only contain alphanumeric characters and hyphens.",
      ),
    );
  }
  if (typeof cmd.name !== "string" || cmd.name.trim().length === 0 || cmd.name.length > 200) {
    errors.push(
      Errors.validationItem("Name.Invalid", "Product name is required and must be <= 200 characters."),
    );
  }
  if (typeof cmd.description !== "string" || cmd.description.length > 2000) {
    errors.push(
      Errors.validationItem("Description.Invalid", "Product description must be <= 2000 characters."),
    );
  }
  if (typeof cmd.unitPrice !== "number" || !Number.isFinite(cmd.unitPrice) || cmd.unitPrice <= 0) {
    errors.push(Errors.validationItem("UnitPrice.Invalid", "Unit price must be greater than 0."));
  }
  if (typeof cmd.currency !== "string" || cmd.currency.trim().length !== 3) {
    errors.push(Errors.validationItem("Currency.Invalid", "Currency must be a 3-letter ISO code."));
  }
  if (typeof cmd.weightGrams !== "number" || !Number.isInteger(cmd.weightGrams) || cmd.weightGrams <= 0) {
    errors.push(Errors.validationItem("WeightGrams.Invalid", "WeightGrams must be a positive integer."));
  }
  if (
    typeof cmd.initialStockQuantity !== "number" ||
    !Number.isInteger(cmd.initialStockQuantity) ||
    cmd.initialStockQuantity < 0
  ) {
    errors.push(
      Errors.validationItem("InitialStockQuantity.Invalid", "InitialStockQuantity must be >= 0."),
    );
  }
  if (
    typeof cmd.reorderThreshold !== "number" ||
    !Number.isInteger(cmd.reorderThreshold) ||
    cmd.reorderThreshold < 0
  ) {
    errors.push(Errors.validationItem("ReorderThreshold.Invalid", "ReorderThreshold must be >= 0."));
  }
  return errors;
}

export function createCreateProductCommandHandler(deps: {
  unitOfWork: CatalogUnitOfWork;
  clock: Clock;
}): CommandHandler<CreateProductCommand, string> {
  return withValidation(validateCreateProduct, {
    async handle(command: CreateProductCommand): Promise<Result<string>> {
      const normalizedSku = command.sku.trim().toUpperCase();
      return deps.unitOfWork.runInTransaction(async ({ categories, products }) => {
        const category = await categories.getById(command.categoryId);
        if (!category) {
          return Result.fail<string>(CatalogErrors.categoryNotFound(command.categoryId));
        }

        if (await products.existsBySku(normalizedSku)) {
          return Result.fail<string>(CatalogErrors.duplicateSku(normalizedSku));
        }

        const now = deps.clock.utcNow();
        const draftResult = Product.createDraft({
          categoryId: command.categoryId,
          sku: normalizedSku,
          name: command.name,
          description: command.description,
          unitPrice: command.unitPrice,
          currency: command.currency,
          weightGrams: command.weightGrams,
          initialStockQuantity: command.initialStockQuantity,
          reorderThreshold: command.reorderThreshold,
          createdAtUtc: now,
        });

        if (draftResult.isFailure) {
          return Result.fail<string>(draftResult.error);
        }

        const product = draftResult.value;
        if (command.publishImmediately) {
          const pubResult = product.publish(now);
          if (pubResult.isFailure) {
            return Result.fail<string>(pubResult.error);
          }
        }

        await products.insert(product);
        return Result.ok(product.id);
      });
    },
  });
}

export interface PublishProductCommand {
  readonly productId: string;
}

export function createPublishProductCommandHandler(deps: {
  unitOfWork: CatalogUnitOfWork;
  clock: Clock;
}): CommandHandler<PublishProductCommand, void> {
  return withValidation(
    (cmd) =>
      isValidUuid(cmd.productId)
        ? []
        : [Errors.validationItem("ProductId.Invalid", "Valid productId is required.")],
    {
      async handle(command: PublishProductCommand): Promise<Result<void>> {
        return deps.unitOfWork.runInTransaction(async ({ products }) => {
          const product = await products.getById(command.productId);
          if (!product) {
            return Result.fail(CatalogErrors.productNotFound(command.productId));
          }

          const res = product.publish(deps.clock.utcNow());
          if (res.isFailure) {
            return res;
          }

          await products.update(product);
          return Result.ok();
        });
      },
    },
  );
}

export interface UpdateProductDetailsCommand {
  readonly productId: string;
  readonly name: string;
  readonly description: string;
  readonly weightGrams: number;
}

export function createUpdateProductDetailsCommandHandler(deps: {
  unitOfWork: CatalogUnitOfWork;
  clock: Clock;
}): CommandHandler<UpdateProductDetailsCommand, void> {
  return withValidation(
    (cmd) => {
      const errs: DomainError[] = [];
      if (!isValidUuid(cmd.productId)) {
        errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
      }
      if (typeof cmd.name !== "string" || cmd.name.trim().length === 0 || cmd.name.length > 200) {
        errs.push(Errors.validationItem("Name.Invalid", "Name is required (max 200 chars)."));
      }
      if (typeof cmd.description !== "string" || cmd.description.length > 2000) {
        errs.push(Errors.validationItem("Description.Invalid", "Description max 2000 chars."));
      }
      if (typeof cmd.weightGrams !== "number" || !Number.isInteger(cmd.weightGrams) || cmd.weightGrams <= 0) {
        errs.push(Errors.validationItem("WeightGrams.Invalid", "WeightGrams must be > 0."));
      }
      return errs;
    },
    {
      async handle(command: UpdateProductDetailsCommand): Promise<Result<void>> {
        return deps.unitOfWork.runInTransaction(async ({ products }) => {
          const product = await products.getById(command.productId);
          if (!product) {
            return Result.fail(CatalogErrors.productNotFound(command.productId));
          }

          const res = product.updateDetails(
            command.name,
            command.description,
            command.weightGrams,
            deps.clock.utcNow(),
          );
          if (res.isFailure) {
            return res;
          }

          await products.update(product);
          return Result.ok();
        });
      },
    },
  );
}

export interface UpdateProductPriceCommand {
  readonly productId: string;
  readonly unitPrice: number;
}

export function createUpdateProductPriceCommandHandler(deps: {
  unitOfWork: CatalogUnitOfWork;
  clock: Clock;
}): CommandHandler<UpdateProductPriceCommand, void> {
  return withValidation(
    (cmd) => {
      const errs: DomainError[] = [];
      if (!isValidUuid(cmd.productId)) {
        errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
      }
      if (typeof cmd.unitPrice !== "number" || !Number.isFinite(cmd.unitPrice) || cmd.unitPrice <= 0) {
        errs.push(Errors.validationItem("UnitPrice.Invalid", "Unit price must be > 0."));
      }
      return errs;
    },
    {
      async handle(command: UpdateProductPriceCommand): Promise<Result<void>> {
        return deps.unitOfWork.runInTransaction(async ({ products }) => {
          const product = await products.getById(command.productId);
          if (!product) {
            return Result.fail(CatalogErrors.productNotFound(command.productId));
          }

          const res = product.updatePrice(command.unitPrice, deps.clock.utcNow());
          if (res.isFailure) {
            return res;
          }

          await products.update(product);
          return Result.ok();
        });
      },
    },
  );
}

export interface DiscontinueProductCommand {
  readonly productId: string;
}

export function createDiscontinueProductCommandHandler(deps: {
  unitOfWork: CatalogUnitOfWork;
  clock: Clock;
}): CommandHandler<DiscontinueProductCommand, void> {
  return withValidation(
    (cmd) =>
      isValidUuid(cmd.productId)
        ? []
        : [Errors.validationItem("ProductId.Invalid", "Valid productId is required.")],
    {
      async handle(command: DiscontinueProductCommand): Promise<Result<void>> {
        return deps.unitOfWork.runInTransaction(async ({ products }) => {
          const product = await products.getById(command.productId);
          if (!product) {
            return Result.fail(CatalogErrors.productNotFound(command.productId));
          }

          const res = product.discontinue(deps.clock.utcNow());
          if (res.isFailure) {
            return res;
          }

          await products.update(product);
          return Result.ok();
        });
      },
    },
  );
}

export type GetCategoriesQuery = Record<string, never>;

interface CategoryRow extends Record<string, unknown> {
  id: string;
  slug: string;
  name: string;
  description: string;
  product_count: number | string;
  created_at_utc: Date | string;
}

export function createGetCategoriesQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetCategoriesQuery, readonly CategoryResponse[]> {
  return {
    async handle(_query: GetCategoriesQuery): Promise<Result<readonly CategoryResponse[]>> {
      const sql = `
        SELECT
          c.id,
          c.slug,
          c.name,
          c.description,
          COUNT(p.id)::int AS product_count,
          c.created_at_utc
        FROM catalog.categories c
        LEFT JOIN catalog.products p ON p.category_id = c.id
        GROUP BY c.id, c.slug, c.name, c.description, c.created_at_utc
        ORDER BY c.name ASC
      `;
      const rows = await db.query<CategoryRow>(sql);
      return Result.ok(
        rows.map((r) => ({
          id: r.id,
          slug: r.slug,
          name: r.name,
          description: r.description,
          productCount: Number(r.product_count),
          createdAtUtc: new Date(r.created_at_utc).toISOString(),
        })),
      );
    },
  };
}

interface ProductSqlRow extends Record<string, unknown> {
  id: string;
  category_id: string;
  category_name: string;
  sku: string;
  name: string;
  description: string;
  unit_price: string | number;
  currency: string;
  weight_grams: number | string;
  initial_stock_quantity: number | string;
  reorder_threshold: number | string;
  status: string;
  created_at_utc: Date | string;
  updated_at_utc: Date | string;
}

function mapProductRow(row: ProductSqlRow): ProductResponse {
  return {
    id: row.id,
    categoryId: row.category_id,
    categoryName: row.category_name,
    sku: row.sku,
    name: row.name,
    description: row.description,
    unitPrice: Number(row.unit_price),
    currency: row.currency,
    weightGrams: Number(row.weight_grams),
    initialStockQuantity: Number(row.initial_stock_quantity),
    reorderThreshold: Number(row.reorder_threshold),
    status: row.status,
    createdAtUtc: new Date(row.created_at_utc).toISOString(),
    updatedAtUtc: new Date(row.updated_at_utc).toISOString(),
  };
}

export interface GetProductByIdQuery {
  readonly productId: string;
}

export function createGetProductByIdQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetProductByIdQuery, ProductResponse> {
  return {
    async handle(query: GetProductByIdQuery): Promise<Result<ProductResponse>> {
      const sql = `
        SELECT
          p.id,
          p.category_id,
          c.name AS category_name,
          p.sku,
          p.name,
          p.description,
          p.unit_price,
          p.currency,
          p.weight_grams,
          p.initial_stock_quantity,
          p.reorder_threshold,
          p.status,
          p.created_at_utc,
          p.updated_at_utc
        FROM catalog.products p
        JOIN catalog.categories c ON c.id = p.category_id
        WHERE p.id = $1::uuid
      `;
      const rows = await db.query<ProductSqlRow>(sql, [query.productId]);
      const row = rows[0];
      if (!row) {
        return Result.fail<ProductResponse>(CatalogErrors.productNotFound(query.productId));
      }
      return Result.ok(mapProductRow(row));
    },
  };
}

export interface SearchProductsQuery {
  readonly searchTerm?: string | null;
  readonly categoryId?: string | null;
  readonly status?: string | null;
  readonly page?: number;
  readonly pageSize?: number;
}

export function createSearchProductsQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<SearchProductsQuery, PagedList<ProductResponse>> {
  return {
    async handle(query: SearchProductsQuery): Promise<Result<PagedList<ProductResponse>>> {
      const page = Math.max(1, Math.trunc(query.page ?? 1));
      const pageSize = Math.min(100, Math.max(1, Math.trunc(query.pageSize ?? 25)));
      const offset = (page - 1) * pageSize;

      const categoryId =
        query.categoryId && query.categoryId.trim().length > 0 ? query.categoryId.trim() : null;
      if (categoryId !== null && !isValidUuid(categoryId)) {
        return Result.fail<PagedList<ProductResponse>>(
          Errors.validation([
            Errors.validationItem("CategoryId.Invalid", "categoryId must be a valid UUID."),
          ]),
        );
      }

      const status = query.status && query.status.trim().length > 0 ? query.status.trim() : null;
      const searchPattern =
        query.searchTerm && query.searchTerm.trim().length > 0
          ? `%${query.searchTerm.trim()}%`
          : null;

      const countSql = `
        SELECT COUNT(*)::int AS total_count
        FROM catalog.products p
        WHERE ($1::uuid IS NULL OR p.category_id = $1::uuid)
          AND ($2::varchar IS NULL OR p.status = $2::varchar)
          AND ($3::varchar IS NULL OR p.name ILIKE $3::varchar OR p.sku ILIKE $3::varchar)
      `;
      const countRows = await db.query<{ total_count: number | string }>(countSql, [
        categoryId,
        status,
        searchPattern,
      ]);
      const totalCount = Number(countRows[0]?.total_count ?? 0);

      const itemsSql = `
        SELECT
          p.id,
          p.category_id,
          c.name AS category_name,
          p.sku,
          p.name,
          p.description,
          p.unit_price,
          p.currency,
          p.weight_grams,
          p.initial_stock_quantity,
          p.reorder_threshold,
          p.status,
          p.created_at_utc,
          p.updated_at_utc
        FROM catalog.products p
        JOIN catalog.categories c ON c.id = p.category_id
        WHERE ($1::uuid IS NULL OR p.category_id = $1::uuid)
          AND ($2::varchar IS NULL OR p.status = $2::varchar)
          AND ($3::varchar IS NULL OR p.name ILIKE $3::varchar OR p.sku ILIKE $3::varchar)
        ORDER BY p.created_at_utc DESC
        LIMIT $4 OFFSET $5
      `;
      const itemRows = await db.query<ProductSqlRow>(itemsSql, [
        categoryId,
        status,
        searchPattern,
        pageSize,
        offset,
      ]);

      return Result.ok(
        createPagedList(itemRows.map(mapProductRow), page, pageSize, totalCount),
      );
    },
  };
}

export function createProductPublishedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ProductPublishedDomainEvent> {
  return {
    handlerName: "Catalog.ProductPublishedDomainEventHandler",
    eventType: "Catalog.ProductPublishedDomainEvent",
    async handle(domainEvent: ProductPublishedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createProductPublishedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          productId: domainEvent.productId,
          sku: domainEvent.sku,
          name: domainEvent.name,
          unitPrice: domainEvent.unitPrice,
          currency: domainEvent.currency,
          initialStockQuantity: domainEvent.initialStockQuantity,
          reorderThreshold: domainEvent.reorderThreshold,
        }),
      );
    },
  };
}

export function createProductPriceUpdatedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ProductPriceUpdatedDomainEvent> {
  return {
    handlerName: "Catalog.ProductPriceUpdatedDomainEventHandler",
    eventType: "Catalog.ProductPriceUpdatedDomainEvent",
    async handle(domainEvent: ProductPriceUpdatedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createProductPriceUpdatedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          productId: domainEvent.productId,
          sku: domainEvent.sku,
          previousUnitPrice: domainEvent.previousUnitPrice,
          newUnitPrice: domainEvent.newUnitPrice,
          currency: domainEvent.currency,
        }),
      );
    },
  };
}

export function createProductDiscontinuedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ProductDiscontinuedDomainEvent> {
  return {
    handlerName: "Catalog.ProductDiscontinuedDomainEventHandler",
    eventType: "Catalog.ProductDiscontinuedDomainEvent",
    async handle(domainEvent: ProductDiscontinuedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createProductDiscontinuedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          productId: domainEvent.productId,
          sku: domainEvent.sku,
        }),
      );
    },
  };
}
