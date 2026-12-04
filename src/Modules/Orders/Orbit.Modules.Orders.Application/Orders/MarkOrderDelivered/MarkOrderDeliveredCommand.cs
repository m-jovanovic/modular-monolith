using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Orders.Application.Orders.MarkOrderDelivered;

public sealed record MarkOrderDeliveredCommand(Guid OrderId) : ICommand;
