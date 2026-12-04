package io.orbit.modules.orders.application.orders.markordershipped;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record MarkOrderShippedCommand(UUID orderId, String carrier, String trackingCode) implements ICommand<Void> {
}
