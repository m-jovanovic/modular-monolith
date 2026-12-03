import {
  type DomainError,
  Entity,
  Errors,
  type IDomainEvent,
  Result,
  newUuid,
  roundMoney,
} from "../../../common/domain/index.js";

export type ProductStatus = "Draft" | "Active" | "Discontinued";

export interface ProductPublishedDomainEvent extends IDomainEvent {
  readonly eventType: "Catalog.ProductPublishedDomainEvent";
  readonly productId: string;
  readonly sku: string;
  readonly name: string;
  readonly unitPrice: number;
  readonly currency: string;
  readonly initialStockQuantity: number;
  readonly reorderThreshold: number;
}

export interface ProductPriceUpdatedDomainEvent extends IDomainEvent {
  readonly eventType: "Catalog.ProductPriceUpdatedDomainEvent";
  readonly productId: string;
  readonly sku: string;
  readonly previousUnitPrice: number;
  readonly newUnitPrice: number;
  readonly currency: string;
}

export interface ProductDiscontinuedDomainEvent extends IDomainEvent {
  readonly eventType: "Catalog.ProductDiscontinuedDomainEvent";
  readonly productId: string;
  readonly sku: string;
}

export const CatalogErrors = {
  categoryNotFound(categoryId: string): DomainError {
    return Errors.notFound("Catalog.CategoryNotFound", `Category '${categoryId}' was not found.`);
  },
  categorySlugAlreadyExists: Errors.conflict(
    "Catalog.CategorySlugExists",
    "A category with the same slug already exists.",
  ),
  productNotFound(productId: string): DomainError {
    return Errors.notFound("Catalog.ProductNotFound", `Product '${productId}' was not found.`);
  },
  duplicateSku(sku: string): DomainError {
    return Errors.conflict("Catalog.DuplicateSku", `A product with SKU '${sku}' already exists.`);
  },
  nonPositivePrice: Errors.problem(
    "Catalog.NonPositivePrice",
    "Unit price must be greater than zero.",
  ),
  cannotPublishDiscontinuedProduct: Errors.problem(
    "Catalog.CannotPublishDiscontinued",
    "A discontinued product cannot be republished.",
  ),
  productAlreadyPublished: Errors.conflict(
    "Catalog.AlreadyPublished",
    "Product is already active in the catalog.",
  ),
  cannotModifyDiscontinuedProduct: Errors.problem(
    "Catalog.ProductDiscontinued",
    "Discontinued products cannot be modified.",
  ),
  productNotActiveForDiscontinue: Errors.problem(
    "Catalog.NotActive",
    "Only active or draft products can be discontinued.",
  ),
} as const;

export interface CategoryProps {
  readonly id: string;
  readonly slug: string;
  readonly name: string;
  readonly description: string;
  readonly createdAtUtc: Date;
}

export class Category extends Entity {
  private readonly props: CategoryProps;

  private constructor(props: CategoryProps) {
    super();
    this.props = props;
  }

  public get id(): string {
    return this.props.id;
  }
  public get slug(): string {
    return this.props.slug;
  }
  public get name(): string {
    return this.props.name;
  }
  public get description(): string {
    return this.props.description;
  }
  public get createdAtUtc(): Date {
    return this.props.createdAtUtc;
  }

  public static create(params: {
    slug: string;
    name: string;
    description: string;
    createdAtUtc: Date;
  }): Result<Category> {
    if (!params.slug || params.slug.trim().length === 0 || !params.name || params.name.trim().length === 0) {
      return Result.fail<Category>(
        Errors.problem("Catalog.InvalidCategory", "Category slug and name are required."),
      );
    }

    return Result.ok(
      new Category({
        id: newUuid(),
        slug: params.slug.trim().toLowerCase(),
        name: params.name.trim(),
        description: params.description.trim(),
        createdAtUtc: params.createdAtUtc,
      }),
    );
  }

  public static rehydrate(props: CategoryProps): Category {
    return new Category({ ...props });
  }
}

export interface ProductProps {
  readonly id: string;
  readonly categoryId: string;
  readonly sku: string;
  name: string;
  description: string;
  unitPrice: number;
  readonly currency: string;
  weightGrams: number;
  readonly initialStockQuantity: number;
  readonly reorderThreshold: number;
  status: ProductStatus;
  readonly createdAtUtc: Date;
  updatedAtUtc: Date;
}

export class Product extends Entity {
  private readonly props: ProductProps;

  private constructor(props: ProductProps) {
    super();
    this.props = props;
  }

  public get id(): string {
    return this.props.id;
  }
  public get categoryId(): string {
    return this.props.categoryId;
  }
  public get sku(): string {
    return this.props.sku;
  }
  public get name(): string {
    return this.props.name;
  }
  public get description(): string {
    return this.props.description;
  }
  public get unitPrice(): number {
    return this.props.unitPrice;
  }
  public get currency(): string {
    return this.props.currency;
  }
  public get weightGrams(): number {
    return this.props.weightGrams;
  }
  public get initialStockQuantity(): number {
    return this.props.initialStockQuantity;
  }
  public get reorderThreshold(): number {
    return this.props.reorderThreshold;
  }
  public get status(): ProductStatus {
    return this.props.status;
  }
  public get createdAtUtc(): Date {
    return this.props.createdAtUtc;
  }
  public get updatedAtUtc(): Date {
    return this.props.updatedAtUtc;
  }

  public static createDraft(params: {
    categoryId: string;
    sku: string;
    name: string;
    description: string;
    unitPrice: number;
    currency: string;
    weightGrams: number;
    initialStockQuantity: number;
    reorderThreshold: number;
    createdAtUtc: Date;
  }): Result<Product> {
    if (!Number.isFinite(params.unitPrice) || params.unitPrice <= 0) {
      return Result.fail<Product>(CatalogErrors.nonPositivePrice);
    }

    return Result.ok(
      new Product({
        id: newUuid(),
        categoryId: params.categoryId,
        sku: params.sku.trim().toUpperCase(),
        name: params.name.trim(),
        description: params.description.trim(),
        unitPrice: roundMoney(params.unitPrice),
        currency:
          params.currency && params.currency.trim().length > 0
            ? params.currency.trim().toUpperCase()
            : "USD",
        weightGrams: Math.max(1, Math.trunc(params.weightGrams)),
        initialStockQuantity: Math.max(0, Math.trunc(params.initialStockQuantity)),
        reorderThreshold: Math.max(0, Math.trunc(params.reorderThreshold)),
        status: "Draft",
        createdAtUtc: params.createdAtUtc,
        updatedAtUtc: params.createdAtUtc,
      }),
    );
  }

  public static rehydrate(props: ProductProps): Product {
    return new Product({ ...props });
  }

  public publish(utcNow: Date): Result<void> {
    if (this.props.status === "Discontinued") {
      return Result.fail(CatalogErrors.cannotPublishDiscontinuedProduct);
    }
    if (this.props.status === "Active") {
      return Result.fail(CatalogErrors.productAlreadyPublished);
    }
    if (this.props.unitPrice <= 0) {
      return Result.fail(CatalogErrors.nonPositivePrice);
    }

    this.props.status = "Active";
    this.props.updatedAtUtc = utcNow;

    this.raise({
      id: newUuid(),
      eventType: "Catalog.ProductPublishedDomainEvent",
      occurredOnUtc: utcNow,
      productId: this.props.id,
      sku: this.props.sku,
      name: this.props.name,
      unitPrice: this.props.unitPrice,
      currency: this.props.currency,
      initialStockQuantity: this.props.initialStockQuantity,
      reorderThreshold: this.props.reorderThreshold,
    } satisfies ProductPublishedDomainEvent);

    return Result.ok();
  }

  public updateDetails(name: string, description: string, weightGrams: number, utcNow: Date): Result<void> {
    if (this.props.status === "Discontinued") {
      return Result.fail(CatalogErrors.cannotModifyDiscontinuedProduct);
    }

    this.props.name = name.trim();
    this.props.description = description.trim();
    this.props.weightGrams = Math.max(1, Math.trunc(weightGrams));
    this.props.updatedAtUtc = utcNow;
    return Result.ok();
  }

  public updatePrice(newUnitPrice: number, utcNow: Date): Result<void> {
    if (this.props.status === "Discontinued") {
      return Result.fail(CatalogErrors.cannotModifyDiscontinuedProduct);
    }
    if (!Number.isFinite(newUnitPrice) || newUnitPrice <= 0) {
      return Result.fail(CatalogErrors.nonPositivePrice);
    }

    const rounded = roundMoney(newUnitPrice);
    if (this.props.unitPrice === rounded) {
      return Result.ok();
    }

    const previousUnitPrice = this.props.unitPrice;
    this.props.unitPrice = rounded;
    this.props.updatedAtUtc = utcNow;

    if (this.props.status === "Active") {
      this.raise({
        id: newUuid(),
        eventType: "Catalog.ProductPriceUpdatedDomainEvent",
        occurredOnUtc: utcNow,
        productId: this.props.id,
        sku: this.props.sku,
        previousUnitPrice,
        newUnitPrice: rounded,
        currency: this.props.currency,
      } satisfies ProductPriceUpdatedDomainEvent);
    }

    return Result.ok();
  }

  public discontinue(utcNow: Date): Result<void> {
    if (this.props.status === "Discontinued") {
      return Result.fail(CatalogErrors.productNotActiveForDiscontinue);
    }

    const wasActive = this.props.status === "Active";
    this.props.status = "Discontinued";
    this.props.updatedAtUtc = utcNow;

    if (wasActive) {
      this.raise({
        id: newUuid(),
        eventType: "Catalog.ProductDiscontinuedDomainEvent",
        occurredOnUtc: utcNow,
        productId: this.props.id,
        sku: this.props.sku,
      } satisfies ProductDiscontinuedDomainEvent);
    }

    return Result.ok();
  }
}

export interface CategoryRepository {
  getById(id: string): Promise<Category | null>;
  existsBySlug(slug: string): Promise<boolean>;
  insert(category: Category): Promise<void>;
}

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
