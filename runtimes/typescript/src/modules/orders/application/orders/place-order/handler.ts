import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { ICatalogPublicApi } from "../../../../catalog/public-api/index.js";
import {
  Customer,
  Order,
  OrderErrors,
  type OrderLineSnapshot,
  type OrdersUnitOfWork,
} from "../../../domain/index.js";
import type { PlaceOrderCommand } from "./command.js";
import { validatePlaceOrder } from "./validator.js";

export function createPlaceOrderCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  catalogPublicApi: ICatalogPublicApi;
  clock: Clock;
}): CommandHandler<PlaceOrderCommand, string> {
  return withValidation(validatePlaceOrder, {
    async handle(command: PlaceOrderCommand): Promise<Result<string>> {
      const consolidatedMap = new Map<string, { productId: string; quantity: number }>();
      for (const item of command.items) {
        const key = item.productId.toLowerCase();
        const existing = consolidatedMap.get(key);
        if (existing) {
          consolidatedMap.set(key, {
            productId: existing.productId,
            quantity: existing.quantity + item.quantity,
          });
        } else {
          consolidatedMap.set(key, { productId: item.productId, quantity: item.quantity });
        }
      }
      const consolidatedLines = Array.from(consolidatedMap.values());
      const productIds = consolidatedLines.map((l) => l.productId);

      const activeProducts = await deps.catalogPublicApi.getActiveProductsByIds(productIds);

      const snapshots: OrderLineSnapshot[] = [];
      let orderCurrency: string | null = null;

      for (const requested of consolidatedLines) {
        const product = activeProducts.get(requested.productId.toLowerCase());
        if (!product) {
          return Result.fail<string>(OrderErrors.productUnavailable(requested.productId));
        }

        if (orderCurrency === null) {
          orderCurrency = product.currency;
        } else if (orderCurrency.toUpperCase() !== product.currency.toUpperCase()) {
          return Result.fail<string>(OrderErrors.mixedCurrenciesNotSupported);
        }

        snapshots.push({
          productId: product.productId,
          sku: product.sku,
          productName: product.name,
          quantity: requested.quantity,
          unitPrice: product.unitPrice,
        });
      }

      const utcNow = deps.clock.utcNow();
      return deps.unitOfWork.runInTransaction(async ({ customers, orders }) => {
        let customer = await customers.getById(command.customerId);
        if (!customer) {
          if (!command.fallbackEmail || command.fallbackEmail.trim().length === 0) {
            return Result.fail<string>(OrderErrors.customerNotFound(command.customerId));
          }
          const fallbackName =
            command.fallbackCustomerName && command.fallbackCustomerName.trim().length > 0
              ? command.fallbackCustomerName.trim()
              : (command.fallbackEmail.split("@")[0] ?? "Customer");

          customer = Customer.create({
            id: command.customerId,
            email: command.fallbackEmail,
            firstName: fallbackName,
            lastName: "",
            createdAtUtc: utcNow,
          });
          await customers.insert(customer);
        }

        const createResult = Order.create({
          customerId: customer.id,
          customerName: customer.fullName,
          recipientName: command.fallbackCustomerName,
          customerEmail: customer.email,
          shippingStreet: command.shippingStreet,
          shippingCity: command.shippingCity,
          shippingCountry: command.shippingCountry,
          shippingPostalCode: command.shippingPostalCode,
          currency: orderCurrency ?? "USD",
          lineSnapshots: snapshots,
          utcNow,
        });

        if (createResult.isFailure) {
          return Result.fail<string>(createResult.error);
        }

        await orders.insert(createResult.value);
        return Result.ok(createResult.value.id);
      });
    },
  });
}
