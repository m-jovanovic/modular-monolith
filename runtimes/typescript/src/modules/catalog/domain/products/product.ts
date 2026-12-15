import { Entity, Money, newUuid, Result } from "../../../../common/domain/index.js";
import { CatalogErrors } from "./catalog-errors.js";
import type { ProductDiscontinuedDomainEvent } from "./product-discontinued-domain-event.js";
import type { ProductPriceUpdatedDomainEvent } from "./product-price-updated-domain-event.js";
import type { ProductPublishedDomainEvent } from "./product-published-domain-event.js";
import type { ProductStatus } from "./product-status.js";

export interface ProductProps {
  readonly id: string;
  readonly categoryId: string;
  readonly sku: string;
  name: string;
  description: string;
  unitPrice: Money;
  readonly currency: string;
  weightGrams: number;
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
  public get unitPrice(): Money {
    return this.props.unitPrice;
  }
  public get currency(): string {
    return this.props.currency;
  }
  public get weightGrams(): number {
    return this.props.weightGrams;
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
    unitPrice: Money;
    currency: string;
    weightGrams: number;
    createdAtUtc: Date;
  }): Result<Product> {
    if (!params.unitPrice.isPositive) {
      return Result.fail<Product>(CatalogErrors.nonPositivePrice);
    }
    if (params.unitPrice.exceedsMoneyColumn) {
      return Result.fail<Product>(CatalogErrors.priceTooLarge);
    }

    return Result.ok(
      new Product({
        id: newUuid(),
        categoryId: params.categoryId,
        sku: params.sku.trim().toUpperCase(),
        name: params.name.trim(),
        description: params.description.trim(),
        unitPrice: params.unitPrice,
        currency:
          params.currency && params.currency.trim().length > 0
            ? params.currency.trim().toUpperCase()
            : "USD",
        weightGrams: Math.max(1, Math.trunc(params.weightGrams)),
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
    if (!this.props.unitPrice.isPositive) {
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
      unitPrice: this.props.unitPrice.toNumber(),
      currency: this.props.currency,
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

  public updatePrice(newUnitPrice: Money, utcNow: Date): Result<void> {
    if (this.props.status === "Discontinued") {
      return Result.fail(CatalogErrors.cannotModifyDiscontinuedProduct);
    }
    if (!newUnitPrice.isPositive) {
      return Result.fail(CatalogErrors.nonPositivePrice);
    }
    if (newUnitPrice.exceedsMoneyColumn) {
      return Result.fail(CatalogErrors.priceTooLarge);
    }

    const rounded = newUnitPrice;
    if (this.props.unitPrice.equals(rounded)) {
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
        previousUnitPrice: previousUnitPrice.toNumber(),
        newUnitPrice: rounded.toNumber(),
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
