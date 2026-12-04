import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { PlaceOrderCommand } from "./command.js";

export function validatePlaceOrder(cmd: PlaceOrderCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (cmd.fallbackCustomerName != null &&
      (typeof cmd.fallbackCustomerName !== "string" || [...cmd.fallbackCustomerName.trim()].length > 200)) {
    errors.push(Errors.validationItem("RecipientName.Invalid", "Recipient name must be at most 200 characters."));
  }
  if (!isValidUuid(cmd.customerId)) {
    errors.push(Errors.validationItem("CustomerId.Invalid", "Valid customerId is required."));
  }
  if (
    typeof cmd.shippingStreet !== "string" ||
    cmd.shippingStreet.trim().length === 0 ||
    cmd.shippingStreet.length > 250
  ) {
    errors.push(
      Errors.validationItem("ShippingStreet.Invalid", "Shipping street is required (max 250 chars)."),
    );
  }
  if (
    typeof cmd.shippingCity !== "string" ||
    cmd.shippingCity.trim().length === 0 ||
    cmd.shippingCity.length > 100
  ) {
    errors.push(
      Errors.validationItem("ShippingCity.Invalid", "Shipping city is required (max 100 chars)."),
    );
  }
  if (
    typeof cmd.shippingCountry !== "string" ||
    cmd.shippingCountry.trim().length === 0 ||
    cmd.shippingCountry.length > 100
  ) {
    errors.push(
      Errors.validationItem(
        "ShippingCountry.Invalid",
        "Shipping country is required (max 100 chars).",
      ),
    );
  }
  if (
    typeof cmd.shippingPostalCode !== "string" ||
    cmd.shippingPostalCode.trim().length === 0 ||
    cmd.shippingPostalCode.length > 30
  ) {
    errors.push(
      Errors.validationItem(
        "ShippingPostalCode.Invalid",
        "Shipping postal code is required (max 30 chars).",
      ),
    );
  }
  if (!Array.isArray(cmd.items) || cmd.items.length === 0) {
    errors.push(Errors.validationItem("Items.Empty", "At least one order line item is required."));
  } else {
    for (const line of cmd.items) {
      if (!line || !isValidUuid(line.productId)) {
        errors.push(
          Errors.validationItem("Items.ProductId.Invalid", "Each line item requires a valid productId."),
        );
      }
      if (
        !line ||
        typeof line.quantity !== "number" ||
        !Number.isInteger(line.quantity) ||
        line.quantity <= 0 ||
        line.quantity > 10_000
      ) {
        errors.push(
          Errors.validationItem(
            "Items.Quantity.Invalid",
            "Line item quantity must be an integer between 1 and 10000.",
          ),
        );
      }
    }
  }
  return errors;
}
