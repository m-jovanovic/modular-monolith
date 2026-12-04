package io.orbit.modules.inventory.application.stock.restockitem;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record RestockItemCommand(UUID productId, int quantity, String reference) implements ICommand<Void> {
}
