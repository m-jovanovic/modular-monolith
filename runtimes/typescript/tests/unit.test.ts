import assert from "node:assert/strict";
import { describe, it } from "node:test";
import type { IIntegrationEvent } from "../src/common/application/index.js";
import { ErrorType, newUuid } from "../src/common/domain/index.js";
import {
  BoundedAsyncChannel,
  ChannelEventBus,
  TopicSubscriptionRegistry,
  buildTopicName,
} from "../src/common/event-bus/index.js";
import {
  HmacJwtProvider,
  Pbkdf2PasswordHasher,
  parseDatabaseConnection,
} from "../src/common/infrastructure/index.js";
import { Product } from "../src/modules/catalog/domain/index.js";
import { StockItem } from "../src/modules/inventory/domain/index.js";
import { Order } from "../src/modules/orders/domain/index.js";
import { Shipment } from "../src/modules/shipments/domain/index.js";
import { Role, User } from "../src/modules/users/domain/index.js";

const FIXED_NOW = new Date("2026-12-03T12:00:00.000Z");

describe("Cryptography, JWT, and Connection String Parsing", () => {
  it("PBKDF2-HMAC-SHA512 matches canonical cross-runtime test vector and verifies in constant time", () => {
    const hasher = new Pbkdf2PasswordHasher();
    const salt = Buffer.from("000102030405060708090A0B0C0D0E0F", "hex");
    const expected =
      "AEE12FFC94473B57590DA31B7A88C652F54DEE2FFD43394DDEEC51F0F9B6C646-000102030405060708090A0B0C0D0E0F";

    const actual = hasher.hashWithSalt("Orbit!Admin123", salt);
    assert.equal(actual, expected);
    assert.equal(hasher.verify("Orbit!Admin123", expected), true);
    assert.equal(hasher.verify("WrongPassword123", expected), false);
    assert.equal(hasher.verify("Orbit!Admin123", "malformed-hash"), false);
  });

  it("HS256 JWT signs and verifies claims accurately", () => {
    const jwt = new HmacJwtProvider({
      issuer: "orbit-api",
      audience: "orbit-web",
      secretKey: "orbit-unit-test-jwt-signing-key-at-least-32-bytes!",
      expirationInMinutes: 60,
    });

    const userId = newUuid();
    const token = jwt.createToken(userId, userId, "admin@orbit.io", ["Admin"]);
    const claims = jwt.verifyToken(token);

    assert.ok(claims);
    assert.equal(claims.sub, userId);
    assert.equal(claims.email, "admin@orbit.io");
    assert.equal(claims.iss, "orbit-api");
    assert.equal(claims.aud, "orbit-web");
    assert.equal(jwt.verifyToken(`${token}tampered`), null);
  });

  it("Parses both PostgreSQL URLs and ADO.NET key-value connection strings", () => {
    const urlCfg = parseDatabaseConnection("postgres://orbit:secret@db-host:5432/orbit_db");
    assert.equal(urlCfg.connectionString, "postgres://orbit:secret@db-host:5432/orbit_db");

    const adoCfg = parseDatabaseConnection(
      "Host=postgres;Port=15433;Database=orbit;Username=orbit_user;Password=orbit_pw;",
    );
    assert.equal(adoCfg.host, "postgres");
    assert.equal(adoCfg.port, 15433);
    assert.equal(adoCfg.database, "orbit");
    assert.equal(adoCfg.user, "orbit_user");
    assert.equal(adoCfg.password, "orbit_pw");
  });
});

describe("Domain Aggregate Invariants", () => {
  it("Product lifecycle enforces positive price, publish, price update event, and discontinue rules", () => {
    const zeroPrice = Product.createDraft({
      categoryId: newUuid(),
      sku: "sku-1",
      name: "Node",
      description: "Desc",
      unitPrice: 0,
      currency: "USD",
      weightGrams: 1000,
      initialStockQuantity: 10,
      reorderThreshold: 2,
      createdAtUtc: FIXED_NOW,
    });
    assert.equal(zeroPrice.isFailure, true);

    const draftRes = Product.createDraft({
      categoryId: newUuid(),
      sku: "srv-01",
      name: "Blade Node",
      description: "Desc",
      unitPrice: 1500,
      currency: "usd",
      weightGrams: 5000,
      initialStockQuantity: 10,
      reorderThreshold: 2,
      createdAtUtc: FIXED_NOW,
    });
    assert.equal(draftRes.isSuccess, true);
    const product = draftRes.value;
    assert.equal(product.sku, "SRV-01");
    assert.equal(product.status, "Draft");

    assert.equal(product.publish(FIXED_NOW).isSuccess, true);
    assert.equal(product.status, "Active");
    assert.equal(product.domainEvents.length, 1);
    assert.equal(product.domainEvents[0]?.eventType, "Catalog.ProductPublishedDomainEvent");

    product.clearDomainEvents();
    assert.equal(product.updatePrice(1650, FIXED_NOW).isSuccess, true);
    assert.equal(product.domainEvents[0]?.eventType, "Catalog.ProductPriceUpdatedDomainEvent");

    assert.equal(product.discontinue(FIXED_NOW).isSuccess, true);
    assert.equal(product.status, "Discontinued");
    assert.equal(product.publish(FIXED_NOW).isFailure, true);
    assert.equal(product.updatePrice(1800, FIXED_NOW).isFailure, true);
  });

  it("StockItem reserve, release, dispatch, and low-stock signal maintain exact quantities", () => {
    const { item } = StockItem.provision({
      productId: newUuid(),
      sku: "gpu-01",
      productName: "Tensor Card",
      initialQuantity: 5,
      reorderThreshold: 2,
      utcNow: FIXED_NOW,
    });

    const reserveRes = item.reserve(3, "ORB-1001", FIXED_NOW);
    assert.equal(reserveRes.isSuccess, true);
    assert.equal(item.quantityOnHand, 5);
    assert.equal(item.quantityReserved, 3);
    assert.equal(item.availableQuantity, 2);
    assert.equal(item.domainEvents[0]?.eventType, "Inventory.LowStockDetectedDomainEvent");

    const overReserve = item.reserve(3, "ORB-1002", FIXED_NOW);
    assert.equal(overReserve.isFailure, true);
    if (overReserve.isFailure) {
      assert.equal(overReserve.error.type, ErrorType.Conflict);
    }

    item.commitDispatch(2, "SHP-1001", FIXED_NOW);
    assert.equal(item.quantityOnHand, 3);
    assert.equal(item.quantityReserved, 1);
    assert.equal(item.availableQuantity, 2);

    item.releaseReservation(1, "ORB-1001", FIXED_NOW);
    assert.equal(item.quantityOnHand, 3);
    assert.equal(item.quantityReserved, 0);
    assert.equal(item.availableQuantity, 3);
  });

  it("User, Order, and Shipment aggregates enforce role, profile, and post-dispatch cancellation rules", () => {
    const userRes = User.create({
      email: "  Buyer@Orbit.io ",
      firstName: "Liam",
      lastName: "O'Connor",
      passwordHash: "HASH-SALT",
      initialRole: Role.Customer,
      createdAtUtc: FIXED_NOW,
    });
    assert.equal(userRes.isSuccess, true);
    assert.equal(userRes.value.email, "buyer@orbit.io");
    assert.equal(userRes.value.domainEvents.length, 1);

    const orderRes = Order.create({
      customerId: userRes.value.id,
      customerName: "Liam O'Connor",
      customerEmail: "buyer@orbit.io",
      shippingStreet: "100 Market St",
      shippingCity: "San Francisco",
      shippingCountry: "USA",
      shippingPostalCode: "94105",
      currency: "USD",
      lineSnapshots: [
        {
          productId: newUuid(),
          sku: "SRV-1",
          productName: "Blade",
          quantity: 2,
          unitPrice: 1000,
        },
      ],
      utcNow: FIXED_NOW,
    });
    assert.equal(orderRes.isSuccess, true);
    const order = orderRes.value;
    assert.equal(order.totalAmount, 2000);
    assert.equal(order.status, "PendingStock");

    order.confirmStock(FIXED_NOW);
    assert.equal(order.status, "Confirmed");

    order.markShipped("DHL", "TRK-999", FIXED_NOW);
    assert.equal(order.status, "Shipped");

    const cancelAfterShip = order.cancel("Too late", FIXED_NOW);
    assert.equal(cancelAfterShip.isFailure, true);
    if (cancelAfterShip.isFailure) {
      assert.equal(cancelAfterShip.error.type, ErrorType.Conflict);
    }

    const shipment = Shipment.create({
      orderId: order.id,
      orderNumber: order.orderNumber,
      recipientName: "Liam O'Connor",
      shippingStreet: "100 Market St",
      shippingCity: "San Francisco",
      shippingCountry: "USA",
      shippingPostalCode: "94105",
      items: [{ productId: newUuid(), sku: "SRV-1", productName: "Blade", quantity: 2 }],
      utcNow: FIXED_NOW,
    });

    assert.equal(shipment.startPicking(FIXED_NOW).isSuccess, true);
    assert.equal(shipment.markPacked(FIXED_NOW).isSuccess, true);
    assert.equal(shipment.dispatch("DHL", null, FIXED_NOW).isSuccess, true);
    assert.match(shipment.trackingCode ?? "", /^TRK-[0-9A-F]{10}$/);
    assert.equal(shipment.cancelBeforeDispatch(FIXED_NOW).isFailure, true);
    assert.equal(shipment.confirmDelivery(FIXED_NOW).isSuccess, true);
    assert.equal(shipment.status, "Delivered");
  });
});

describe("BoundedAsyncChannel & Topic-Routed ChannelEventBus", () => {
  it("buildTopicName converts IntegrationEvent class names to canonical kebab-case topics", () => {
    assert.equal(buildTopicName("UserRegisteredIntegrationEvent"), "user-registered");
    assert.equal(buildTopicName("OrderStockReservedIntegrationEvent"), "order-stock-reserved");
    assert.equal(buildTopicName("ShipmentDispatchedIntegrationEvent"), "shipment-dispatched");
  });

  it("BoundedAsyncChannel enforces capacity, FIFO ordering, and async writer backpressure", async () => {
    const channel = new BoundedAsyncChannel<number>(2, true);
    await channel.write(10);
    await channel.write(20);

    let thirdResolved = false;
    const thirdWritePromise = channel.write(30).then(() => {
      thirdResolved = true;
    });

    await Promise.resolve();
    assert.equal(thirdResolved, false, "Third write must suspend under backpressure when full");
    assert.equal(channel.pendingCount, 3);

    const first = await channel.read();
    assert.equal(first.value, 10);

    await thirdWritePromise;
    assert.equal(thirdResolved, true, "Draining one slot must unblock suspended writer");

    assert.equal((await channel.read()).value, 20);
    assert.equal((await channel.read()).value, 30);
    channel.close();
    assert.equal((await channel.read()).done, true);
  });

  it("ChannelEventBus routes strictly by topic, isolates retries, dead-letters failures, and replays", async () => {
    interface AlphaEvent extends IIntegrationEvent {
      readonly eventTypeName: "AlphaTopicIntegrationEvent";
      readonly payload: string;
    }
    interface BetaEvent extends IIntegrationEvent {
      readonly eventTypeName: "BetaTopicIntegrationEvent";
      readonly amount: number;
    }
    interface UnsubscribedEvent extends IIntegrationEvent {
      readonly eventTypeName: "UnsubscribedTopicIntegrationEvent";
    }

    const alphaOneReceived: string[] = [];
    const alphaTwoReceived: string[] = [];
    const betaReceived: number[] = [];
    const flakyRecovered: string[] = [];
    let flakyFailuresRemaining = 2;

    const registry = new TopicSubscriptionRegistry();
    registry.subscribe<AlphaEvent>({
      eventTypeName: "AlphaTopicIntegrationEvent",
      subscriptionName: "alpha.one",
      handlerTypeName: "AlphaConsumerOne",
      handlerFactory: () => ({
        handlerTypeName: "AlphaConsumerOne",
        async handle(ev) {
          alphaOneReceived.push(ev.payload);
        },
      }),
    });
    registry.subscribe<AlphaEvent>({
      eventTypeName: "AlphaTopicIntegrationEvent",
      subscriptionName: "alpha.two",
      handlerTypeName: "AlphaConsumerTwo",
      handlerFactory: () => ({
        handlerTypeName: "AlphaConsumerTwo",
        async handle(ev) {
          alphaTwoReceived.push(ev.payload);
        },
      }),
    });
    registry.subscribe<BetaEvent>({
      eventTypeName: "BetaTopicIntegrationEvent",
      subscriptionName: "beta.consumer",
      handlerTypeName: "BetaConsumer",
      handlerFactory: () => ({
        handlerTypeName: "BetaConsumer",
        async handle(ev) {
          betaReceived.push(ev.amount);
        },
      }),
    });
    registry.subscribe<AlphaEvent>({
      eventTypeName: "AlphaTopicIntegrationEvent",
      subscriptionName: "alpha.flaky",
      handlerTypeName: "FlakyAlphaConsumer",
      handlerFactory: () => ({
        handlerTypeName: "FlakyAlphaConsumer",
        async handle(ev) {
          if (flakyFailuresRemaining > 0) {
            flakyFailuresRemaining -= 1;
            throw new Error("Simulated transient subscriber fault");
          }
          flakyRecovered.push(ev.payload);
        },
      }),
    });

    const bus = new ChannelEventBus(registry, {
      channelCapacity: 32,
      maxDeliveryAttempts: 2,
      initialRetryDelayMs: 10,
    });
    bus.start();

    try {
      const unsub: UnsubscribedEvent = {
        id: newUuid(),
        eventTypeName: "UnsubscribedTopicIntegrationEvent",
        occurredOnUtc: FIXED_NOW,
      };
      await bus.publish(unsub);

      const alpha: AlphaEvent = {
        id: newUuid(),
        eventTypeName: "AlphaTopicIntegrationEvent",
        occurredOnUtc: FIXED_NOW,
        payload: "order-42",
      };
      await bus.publish(alpha);

      assert.equal(await bus.waitForIdle(5000), true);

      assert.deepEqual(alphaOneReceived, ["order-42"]);
      assert.deepEqual(alphaTwoReceived, ["order-42"]);
      assert.deepEqual(betaReceived, []);
      assert.deepEqual(flakyRecovered, []);

      const snap1 = bus.getSnapshot();
      assert.equal(snap1.totalPublished, 2);
      assert.equal(snap1.totalDelivered, 2);
      assert.equal(snap1.totalRetried, 1);
      assert.equal(snap1.totalDeadLettered, 1);
      assert.equal(snap1.deadLetters.length, 1);

      const dl = snap1.deadLetters[0]!;
      assert.equal(dl.subscriptionName, "alpha.flaky");
      assert.equal(dl.attempts, 2);

      const replayed = await bus.replayDeadLetter(dl.id);
      assert.equal(replayed, true);
      assert.equal(await bus.waitForIdle(5000), true);

      assert.deepEqual(flakyRecovered, ["order-42"]);
      assert.deepEqual(alphaOneReceived, ["order-42"]);
      assert.equal(bus.getSnapshot().deadLetters.length, 0);
    } finally {
      await bus.stop();
    }
  });
});
