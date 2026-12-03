import {
  type DomainError,
  Entity,
  Errors,
  type IDomainEvent,
  Result,
  compactUuidPrefixUpper,
  formatDateStampUtc,
  newUuid,
  roundMoney,
} from "../../../common/domain/index.js";

export type OrderStatus =
  | "PendingStock"
  | "Confirmed"
  | "Shipped"
  | "Delivered"
  | "StockRejected"
  | "Cancelled";

export interface OrderLineSnapshot {
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
  readonly unitPrice: number;
}

export interface OrderPlacedDomainEvent extends IDomainEvent {
  readonly eventType: "Orders.OrderPlacedDomainEvent";
  readonly orderId: string;
  readonly orderNumber: string;
  readonly customerId: string;
  readonly customerName: string;
  readonly customerEmail: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly items: readonly OrderLineSnapshot[];
}

export interface OrderCancelledDomainEvent extends IDomainEvent {
  readonly eventType: "Orders.OrderCancelledDomainEvent";
  readonly orderId: string;
  readonly orderNumber: string;
  readonly reason: string;
}

export const OrderErrors = {
  notFound(orderId: string): DomainError {
    return Errors.notFound("Orders.NotFound", `Order '${orderId}' was not found.`);
  },
  customerNotFound(customerId: string): DomainError {
    return Errors.notFound(
      "Orders.CustomerNotFound",
      `Customer '${customerId}' has not been registered in Orders.`,
    );
  },
  productUnavailable(productId: string): DomainError {
    return Errors.problem(
      "Orders.ProductUnavailable",
      `Product '{${productId}}' is not active in the catalog.`.replace("{", "").replace("}", ""),
    );
  },
  emptyOrder: Errors.problem("Orders.EmptyItems", "An order must contain at least one line item."),
  mixedCurrenciesNotSupported: Errors.problem(
    "Orders.MixedCurrencies",
    "All items in an order must share the same currency.",
  ),
  cannotCancelInStatus(status: OrderStatus): DomainError {
    return Errors.conflict(
      "Orders.CannotCancel",
      `Order in status '${status}' cannot be cancelled.`,
    );
  },
} as const;

export interface CustomerProps {
  readonly id: string;
  readonly email: string;
  firstName: string;
  lastName: string;
  readonly createdAtUtc: Date;
}

export class Customer extends Entity {
  private readonly props: CustomerProps;

  private constructor(props: CustomerProps) {
    super();
    this.props = props;
  }

  public get id(): string {
    return this.props.id;
  }
  public get email(): string {
    return this.props.email;
  }
  public get firstName(): string {
    return this.props.firstName;
  }
  public get lastName(): string {
    return this.props.lastName;
  }
  public get fullName(): string {
    return `${this.props.firstName} ${this.props.lastName}`.trim();
  }
  public get createdAtUtc(): Date {
    return this.props.createdAtUtc;
  }

  public static create(params: CustomerProps): Customer {
    return new Customer({
      id: params.id,
      email: params.email.trim().toLowerCase(),
      firstName: params.firstName.trim(),
      lastName: params.lastName.trim(),
      createdAtUtc: params.createdAtUtc,
    });
  }

  public static rehydrate(props: CustomerProps): Customer {
    return new Customer({ ...props });
  }

  public updateName(firstName: string, lastName: string): void {
    this.props.firstName = firstName.trim();
    this.props.lastName = lastName.trim();
  }
}

export interface OrderItem {
  readonly id: string;
  readonly orderId: string;
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
  readonly unitPrice: number;
  readonly lineTotal: number;
}

export interface OrderProps {
  readonly id: string;
  readonly orderNumber: string;
  readonly customerId: string;
  readonly customerName: string;
  readonly customerEmail: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly currency: string;
  readonly totalAmount: number;
  status: OrderStatus;
  carrier: string | null;
  trackingCode: string | null;
  rejectionReason: string | null;
  cancellationReason: string | null;
  readonly createdAtUtc: Date;
  updatedAtUtc: Date;
  readonly items: OrderItem[];
}

export class Order extends Entity {
  private readonly props: OrderProps;

  private constructor(props: OrderProps) {
    super();
    this.props = props;
  }

  public get id(): string {
    return this.props.id;
  }
  public get orderNumber(): string {
    return this.props.orderNumber;
  }
  public get customerId(): string {
    return this.props.customerId;
  }
  public get customerName(): string {
    return this.props.customerName;
  }
  public get customerEmail(): string {
    return this.props.customerEmail;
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
  public get currency(): string {
    return this.props.currency;
  }
  public get totalAmount(): number {
    return this.props.totalAmount;
  }
  public get status(): OrderStatus {
    return this.props.status;
  }
  public get carrier(): string | null {
    return this.props.carrier;
  }
  public get trackingCode(): string | null {
    return this.props.trackingCode;
  }
  public get rejectionReason(): string | null {
    return this.props.rejectionReason;
  }
  public get cancellationReason(): string | null {
    return this.props.cancellationReason;
  }
  public get createdAtUtc(): Date {
    return this.props.createdAtUtc;
  }
  public get updatedAtUtc(): Date {
    return this.props.updatedAtUtc;
  }
  public get items(): readonly OrderItem[] {
    return this.props.items;
  }

  public static create(params: {
    customerId: string;
    customerName: string;
    recipientName?: string | null;
    customerEmail: string;
    shippingStreet: string;
    shippingCity: string;
    shippingCountry: string;
    shippingPostalCode: string;
    currency: string;
    lineSnapshots: readonly OrderLineSnapshot[];
    utcNow: Date;
  }): Result<Order> {
    if (params.lineSnapshots.length === 0) {
      return Result.fail<Order>(OrderErrors.emptyOrder);
    }

    const orderId = newUuid();
    const shortToken = compactUuidPrefixUpper(orderId, 8);
    const orderNumber = `ORB-${formatDateStampUtc(params.utcNow)}-${shortToken}`;

    const items: OrderItem[] = [];
    let total = 0;
    for (const line of params.lineSnapshots) {
      const lineTotal = roundMoney(line.unitPrice * line.quantity);
      items.push({
        id: newUuid(),
        orderId,
        productId: line.productId,
        sku: line.sku,
        productName: line.productName,
        quantity: line.quantity,
        unitPrice: line.unitPrice,
        lineTotal,
      });
      total += lineTotal;
    }

    const cleanCustomerName = params.customerName.trim();
    const effectiveRecipient =
      params.recipientName && params.recipientName.trim().length > 0
        ? params.recipientName.trim()
        : cleanCustomerName;

    const order = new Order({
      id: orderId,
      orderNumber,
      customerId: params.customerId,
      customerName: cleanCustomerName,
      customerEmail: params.customerEmail.trim().toLowerCase(),
      shippingStreet: params.shippingStreet.trim(),
      shippingCity: params.shippingCity.trim(),
      shippingCountry: params.shippingCountry.trim(),
      shippingPostalCode: params.shippingPostalCode.trim(),
      currency: params.currency.trim().toUpperCase(),
      totalAmount: roundMoney(total),
      status: "PendingStock",
      carrier: null,
      trackingCode: null,
      rejectionReason: null,
      cancellationReason: null,
      createdAtUtc: params.utcNow,
      updatedAtUtc: params.utcNow,
      items,
    });

    order.raise({
      id: newUuid(),
      eventType: "Orders.OrderPlacedDomainEvent",
      occurredOnUtc: params.utcNow,
      orderId: order.id,
      orderNumber: order.orderNumber,
      customerId: order.customerId,
      customerName: effectiveRecipient,
      customerEmail: order.customerEmail,
      shippingStreet: order.shippingStreet,
      shippingCity: order.shippingCity,
      shippingCountry: order.shippingCountry,
      shippingPostalCode: order.shippingPostalCode,
      items: params.lineSnapshots,
    } satisfies OrderPlacedDomainEvent);

    return Result.ok(order);
  }

  public static rehydrate(props: OrderProps): Order {
    return new Order({
      ...props,
      items: [...props.items],
    });
  }

  public confirmStock(utcNow: Date): void {
    if (this.props.status !== "PendingStock") {
      return;
    }
    this.props.status = "Confirmed";
    this.props.updatedAtUtc = utcNow;
  }

  public rejectNoStock(reason: string, utcNow: Date): void {
    if (this.props.status !== "PendingStock") {
      return;
    }
    this.props.status = "StockRejected";
    this.props.rejectionReason = reason;
    this.props.updatedAtUtc = utcNow;
  }

  public cancel(reason: string, utcNow: Date): Result<void> {
    if (this.props.status !== "PendingStock" && this.props.status !== "Confirmed") {
      return Result.fail(OrderErrors.cannotCancelInStatus(this.props.status));
    }

    const cleanReason =
      reason && reason.trim().length > 0 ? reason.trim() : "Customer requested cancellation";
    this.props.status = "Cancelled";
    this.props.cancellationReason = cleanReason;
    this.props.updatedAtUtc = utcNow;

    this.raise({
      id: newUuid(),
      eventType: "Orders.OrderCancelledDomainEvent",
      occurredOnUtc: utcNow,
      orderId: this.props.id,
      orderNumber: this.props.orderNumber,
      reason: cleanReason,
    } satisfies OrderCancelledDomainEvent);

    return Result.ok();
  }

  public markShipped(carrier: string, trackingCode: string, utcNow: Date): void {
    if (
      this.props.status === "Cancelled" ||
      this.props.status === "StockRejected" ||
      this.props.status === "Delivered"
    ) {
      return;
    }
    this.props.status = "Shipped";
    this.props.carrier = carrier;
    this.props.trackingCode = trackingCode;
    this.props.updatedAtUtc = utcNow;
  }

  public markDelivered(utcNow: Date): void {
    if (this.props.status !== "Shipped" && this.props.status !== "Confirmed") {
      return;
    }
    this.props.status = "Delivered";
    this.props.updatedAtUtc = utcNow;
  }
}

export interface CustomerRepository {
  getById(id: string): Promise<Customer | null>;
  insert(customer: Customer): Promise<void>;
  update(customer: Customer): Promise<void>;
}

export interface OrderRepository {
  getById(id: string): Promise<Order | null>;
  insert(order: Order): Promise<void>;
  update(order: Order): Promise<void>;
}

export interface OrdersUnitOfWork {
  runInTransaction<T>(
    work: (repos: { customers: CustomerRepository; orders: OrderRepository }) => Promise<T>,
  ): Promise<T>;
}
