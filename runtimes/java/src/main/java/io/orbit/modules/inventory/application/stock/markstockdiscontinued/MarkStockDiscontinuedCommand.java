package io.orbit.modules.inventory.application.stock.markstockdiscontinued;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record MarkStockDiscontinuedCommand(UUID productId) implements ICommand<Void> {
}
