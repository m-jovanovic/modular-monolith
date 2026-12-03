import {
  type DomainError,
  Entity,
  Errors,
  type IDomainEvent,
  Result,
  newUuid,
} from "../../../common/domain/index.js";

export type StockMovementType =
  | "InitialStock"
  | "Restock"
  | "Adjustment"
  | "Reserved"
  | "Released"
  | "Dispatched";

export type ReservationStatus = "Reserved" | "Committed" | "Released" | "Rejected";

export interface LowStockDetectedDomainEvent extends IDomainEvent {
  readonly eventType: "Inventory.LowStockDetectedDomainEvent";
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly availableQuantity: number;
  readonly reorderThreshold: number;
}

export interface ReservedLineSnapshot {
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
}

export interface OrderStockReservedDomainEvent extends IDomainEvent {
  readonly eventType: "Inventory.OrderStockReservedDomainEvent";
  readonly orderId: string;
  readonly orderNumber: string;
  readonly recipientName: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly reservedItems: readonly ReservedLineSnapshot[];
}

export interface OrderStockRejectedDomainEvent extends IDomainEvent {
  readonly eventType: "Inventory.OrderStockRejectedDomainEvent";
  readonly orderId: string;
  readonly orderNumber: string;
  readonly reason: string;
}

export const InventoryErrors = {
  stockItemNotFound(productId: string): DomainError {
    return Errors.notFound(
      "Inventory.StockItemNotFound",
      `Stock item for product '${productId}' was not found.`,
    );
  },
  reservationNotFound(orderId: string): DomainError {
    return Errors.notFound(
      "Inventory.ReservationNotFound",
      `Stock reservation for order '${orderId}' was not found.`,
    );
  },
  invalidQuantity: Errors.problem("Inventory.InvalidQuantity", "Stock quantity must be positive."),
  discontinuedRestockForbidden: Errors.problem(
    "Inventory.DiscontinuedProduct",
    "Cannot restock a discontinued product.",
  ),
  insufficientStock(sku: string, requested: number, available: number): DomainError {
    return Errors.conflict(
      "Inventory.InsufficientStock",
      `Insufficient available stock for SKU '${sku}': requested ${requested}, available ${available}.`,
    );
  },
  negativeOnHandResult: Errors.problem(
    "Inventory.NegativeOnHand",
    "Stock adjustment cannot reduce available stock below zero.",
  ),
} as const;

export interface StockMovementProps {
  readonly id: string;
  readonly stockItemId: string;
  readonly productId: string;
  readonly sku: string;
  readonly movementType: StockMovementType;
  readonly quantityDelta: number;
  readonly reference: string;
  readonly occurredAtUtc: Date;
}

export class StockMovement extends Entity {
  private readonly props: StockMovementProps;

  private constructor(props: StockMovementProps) {
    super();
    this.props = props;
  }

  public get id(): string {
    return this.props.id;
  }
  public get stockItemId(): string {
    return this.props.stockItemId;
  }
  public get productId(): string {
    return this.props.productId;
  }
  public get sku(): string {
    return this.props.sku;
  }
  public get movementType(): StockMovementType {
    return this.props.movementType;
  }
  public get quantityDelta(): number {
    return this.props.quantityDelta;
  }
  public get reference(): string {
    return this.props.reference;
  }
  public get occurredAtUtc(): Date {
    return this.props.occurredAtUtc;
  }

  public static create(params: Omit<StockMovementProps, "id">): StockMovement {
    return new StockMovement({
      id: newUuid(),
      ...params,
    });
  }
}

export interface StockItemProps {
  readonly id: string;
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  quantityOnHand: number;
  quantityReserved: number;
  reorderThreshold: number;
  isDiscontinued: boolean;
  updatedAtUtc: Date;
  readonly rowXmin?: string | null;
}

export class StockItem extends Entity {
  private readonly props: StockItemProps;

  private constructor(props: StockItemProps) {
    super();
    this.props = props;
  }

  public get id(): string {
    return this.props.id;
  }
  public get productId(): string {
    return this.props.productId;
  }
  public get sku(): string {
    return this.props.sku;
  }
  public get productName(): string {
    return this.props.productName;
  }
  public get quantityOnHand(): number {
    return this.props.quantityOnHand;
  }
  public get quantityReserved(): number {
    return this.props.quantityReserved;
  }
  public get availableQuantity(): number {
    return this.props.quantityOnHand - this.props.quantityReserved;
  }
  public get reorderThreshold(): number {
    return this.props.reorderThreshold;
  }
  public get isDiscontinued(): boolean {
    return this.props.isDiscontinued;
  }
  public get updatedAtUtc(): Date {
    return this.props.updatedAtUtc;
  }
  public get rowXmin(): string | null {
    return this.props.rowXmin ?? null;
  }

  public static provision(params: {
    productId: string;
    sku: string;
    productName: string;
    initialQuantity: number;
    reorderThreshold: number;
    utcNow: Date;
  }): { item: StockItem; initialMovement: StockMovement | null } {
    const safeInitial = Math.max(0, Math.trunc(params.initialQuantity));
    const item = new StockItem({
      id: newUuid(),
      productId: params.productId,
      sku: params.sku.trim().toUpperCase(),
      productName: params.productName.trim(),
      quantityOnHand: safeInitial,
      quantityReserved: 0,
      reorderThreshold: Math.max(0, Math.trunc(params.reorderThreshold)),
      isDiscontinued: false,
      updatedAtUtc: params.utcNow,
    });

    const initialMovement =
      safeInitial > 0
        ? StockMovement.create({
            stockItemId: item.id,
            productId: item.productId,
            sku: item.sku,
            movementType: "InitialStock",
            quantityDelta: safeInitial,
            reference: "Catalog publish provisioning",
            occurredAtUtc: params.utcNow,
          })
        : null;

    return { item, initialMovement };
  }

  public static rehydrate(props: StockItemProps): StockItem {
    return new StockItem({ ...props });
  }

  public restock(quantity: number, reference: string, utcNow: Date): Result<StockMovement> {
    if (this.props.isDiscontinued) {
      return Result.fail<StockMovement>(InventoryErrors.discontinuedRestockForbidden);
    }
    if (!Number.isInteger(quantity) || quantity <= 0) {
      return Result.fail<StockMovement>(InventoryErrors.invalidQuantity);
    }

    this.props.quantityOnHand += quantity;
    this.props.updatedAtUtc = utcNow;

    return Result.ok(
      StockMovement.create({
        stockItemId: this.props.id,
        productId: this.props.productId,
        sku: this.props.sku,
        movementType: "Restock",
        quantityDelta: quantity,
        reference:
          reference && reference.trim().length > 0 ? reference.trim() : "Manual warehouse restock",
        occurredAtUtc: utcNow,
      }),
    );
  }

  public adjust(
    quantityDelta: number,
    newReorderThreshold: number | null | undefined,
    reason: string,
    utcNow: Date,
  ): Result<StockMovement> {
    const projectedOnHand = this.props.quantityOnHand + Math.trunc(quantityDelta);
    if (projectedOnHand < this.props.quantityReserved) {
      return Result.fail<StockMovement>(InventoryErrors.negativeOnHandResult);
    }

    this.props.quantityOnHand = projectedOnHand;
    if (typeof newReorderThreshold === "number" && Number.isFinite(newReorderThreshold)) {
      this.props.reorderThreshold = Math.max(0, Math.trunc(newReorderThreshold));
    }

    this.props.updatedAtUtc = utcNow;
    this.checkLowStockThreshold(utcNow);

    return Result.ok(
      StockMovement.create({
        stockItemId: this.props.id,
        productId: this.props.productId,
        sku: this.props.sku,
        movementType: "Adjustment",
        quantityDelta: Math.trunc(quantityDelta),
        reference:
          reason && reason.trim().length > 0 ? reason.trim() : "Inventory cycle count adjustment",
        occurredAtUtc: utcNow,
      }),
    );
  }

  public reserve(quantity: number, orderNumber: string, utcNow: Date): Result<StockMovement> {
    if (!Number.isInteger(quantity) || quantity <= 0) {
      return Result.fail<StockMovement>(InventoryErrors.invalidQuantity);
    }
    if (this.availableQuantity < quantity) {
      return Result.fail<StockMovement>(
        InventoryErrors.insufficientStock(this.props.sku, quantity, this.availableQuantity),
      );
    }

    this.props.quantityReserved += quantity;
    this.props.updatedAtUtc = utcNow;
    this.checkLowStockThreshold(utcNow);

    return Result.ok(
      StockMovement.create({
        stockItemId: this.props.id,
        productId: this.props.productId,
        sku: this.props.sku,
        movementType: "Reserved",
        quantityDelta: -quantity,
        reference: `Reserved for order ${orderNumber}`,
        occurredAtUtc: utcNow,
      }),
    );
  }

  public releaseReservation(quantity: number, orderNumber: string, utcNow: Date): StockMovement {
    const released = Math.min(this.props.quantityReserved, Math.max(0, Math.trunc(quantity)));
    this.props.quantityReserved -= released;
    this.props.updatedAtUtc = utcNow;

    return StockMovement.create({
      stockItemId: this.props.id,
      productId: this.props.productId,
      sku: this.props.sku,
      movementType: "Released",
      quantityDelta: released,
      reference: `Released from cancelled order ${orderNumber}`,
      occurredAtUtc: utcNow,
    });
  }

  public commitDispatch(quantity: number, shipmentNumber: string, utcNow: Date): StockMovement {
    const committed = Math.min(this.props.quantityReserved, Math.max(0, Math.trunc(quantity)));
    this.props.quantityReserved -= committed;
    this.props.quantityOnHand = Math.max(0, this.props.quantityOnHand - committed);
    this.props.updatedAtUtc = utcNow;

    return StockMovement.create({
      stockItemId: this.props.id,
      productId: this.props.productId,
      sku: this.props.sku,
      movementType: "Dispatched",
      quantityDelta: -committed,
      reference: `Dispatched in shipment ${shipmentNumber}`,
      occurredAtUtc: utcNow,
    });
  }

  public markDiscontinued(utcNow: Date): void {
    this.props.isDiscontinued = true;
    this.props.updatedAtUtc = utcNow;
  }

  private checkLowStockThreshold(utcNow: Date): void {
    if (this.availableQuantity <= this.props.reorderThreshold && !this.props.isDiscontinued) {
      this.raise({
        id: newUuid(),
        eventType: "Inventory.LowStockDetectedDomainEvent",
        occurredOnUtc: utcNow,
        productId: this.props.productId,
        sku: this.props.sku,
        productName: this.props.productName,
        availableQuantity: this.availableQuantity,
        reorderThreshold: this.props.reorderThreshold,
      } satisfies LowStockDetectedDomainEvent);
    }
  }
}

export interface StockReservationLine {
  readonly id: string;
  readonly stockReservationId: string;
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
}

export interface StockReservationProps {
  readonly id: string;
  readonly orderId: string;
  readonly orderNumber: string;
  readonly recipientName: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  status: ReservationStatus;
  readonly rejectionReason: string | null;
  readonly createdAtUtc: Date;
  updatedAtUtc: Date;
  readonly lines: StockReservationLine[];
}

export class StockReservation extends Entity {
  private readonly props: StockReservationProps;

  private constructor(props: StockReservationProps) {
    super();
    this.props = props;
  }

  public get id(): string {
    return this.props.id;
  }
  public get orderId(): string {
    return this.props.orderId;
  }
  public get orderNumber(): string {
    return this.props.orderNumber;
  }
  public get recipientName(): string {
    return this.props.recipientName;
  }
  public get shippingStreet(): string {
    return this.props.shippingStreet;
  }
  public get shippingCity(): string {
    return this.props.shippingCity;
  }
  public get shippingCountry(): string {
    return this.props.shippingCountry;
  }
  public get shippingPostalCode(): string {
    return this.props.shippingPostalCode;
  }
  public get status(): ReservationStatus {
    return this.props.status;
  }
  public get rejectionReason(): string | null {
    return this.props.rejectionReason;
  }
  public get createdAtUtc(): Date {
    return this.props.createdAtUtc;
  }
  public get updatedAtUtc(): Date {
    return this.props.updatedAtUtc;
  }
  public get lines(): readonly StockReservationLine[] {
    return this.props.lines;
  }

  public static createReserved(params: {
    orderId: string;
    orderNumber: string;
    recipientName: string;
    shippingStreet: string;
    shippingCity: string;
    shippingCountry: string;
    shippingPostalCode: string;
    items: readonly ReservedLineSnapshot[];
    utcNow: Date;
  }): StockReservation {
    const reservationId = newUuid();
    const lines: StockReservationLine[] = params.items.map((item) => ({
      id: newUuid(),
      stockReservationId: reservationId,
      productId: item.productId,
      sku: item.sku,
      productName: item.productName,
      quantity: item.quantity,
    }));

    const reservation = new StockReservation({
      id: reservationId,
      orderId: params.orderId,
      orderNumber: params.orderNumber,
      recipientName: params.recipientName,
      shippingStreet: params.shippingStreet,
      shippingCity: params.shippingCity,
      shippingCountry: params.shippingCountry,
      shippingPostalCode: params.shippingPostalCode,
      status: "Reserved",
      rejectionReason: null,
      createdAtUtc: params.utcNow,
      updatedAtUtc: params.utcNow,
      lines,
    });

    reservation.raise({
      id: newUuid(),
      eventType: "Inventory.OrderStockReservedDomainEvent",
      occurredOnUtc: params.utcNow,
      orderId: params.orderId,
      orderNumber: params.orderNumber,
      recipientName: params.recipientName,
      shippingStreet: params.shippingStreet,
      shippingCity: params.shippingCity,
      shippingCountry: params.shippingCountry,
      shippingPostalCode: params.shippingPostalCode,
      reservedItems: params.items,
    } satisfies OrderStockReservedDomainEvent);

    return reservation;
  }

  public static createRejected(params: {
    orderId: string;
    orderNumber: string;
    recipientName: string;
    shippingStreet?: string;
    shippingCity?: string;
    shippingCountry?: string;
    shippingPostalCode?: string;
    reason: string;
    utcNow: Date;
  }): StockReservation {
    const reservation = new StockReservation({
      id: newUuid(),
      orderId: params.orderId,
      orderNumber: params.orderNumber,
      recipientName: params.recipientName,
      shippingStreet: params.shippingStreet ?? "",
      shippingCity: params.shippingCity ?? "",
      shippingCountry: params.shippingCountry ?? "",
      shippingPostalCode: params.shippingPostalCode ?? "",
      status: "Rejected",
      rejectionReason: params.reason,
      createdAtUtc: params.utcNow,
      updatedAtUtc: params.utcNow,
      lines: [],
    });

    reservation.raise({
      id: newUuid(),
      eventType: "Inventory.OrderStockRejectedDomainEvent",
      occurredOnUtc: params.utcNow,
      orderId: params.orderId,
      orderNumber: params.orderNumber,
      reason: params.reason,
    } satisfies OrderStockRejectedDomainEvent);

    return reservation;
  }

  public static rehydrate(props: StockReservationProps): StockReservation {
    return new StockReservation({
      ...props,
      lines: [...props.lines],
    });
  }

  public markReleased(utcNow: Date): boolean {
    if (this.props.status !== "Reserved") {
      return false;
    }
    this.props.status = "Released";
    this.props.updatedAtUtc = utcNow;
    return true;
  }

  public markCommitted(utcNow: Date): boolean {
    if (this.props.status !== "Reserved") {
      return false;
    }
    this.props.status = "Committed";
    this.props.updatedAtUtc = utcNow;
    return true;
  }
}

export interface StockRepository {
  getByProductId(productId: string): Promise<StockItem | null>;
  getByProductIdsForUpdate(productIds: readonly string[]): Promise<ReadonlyMap<string, StockItem>>;
  getReservationByOrderId(orderId: string): Promise<StockReservation | null>;
  insertStockItem(item: StockItem): Promise<void>;
  updateStockItem(item: StockItem): Promise<void>;
  insertMovement(movement: StockMovement): Promise<void>;
  insertReservation(reservation: StockReservation): Promise<void>;
  updateReservation(reservation: StockReservation): Promise<void>;
}

export interface InventoryUnitOfWork {
  runInTransaction<T>(work: (repo: StockRepository) => Promise<T>): Promise<T>;
}
