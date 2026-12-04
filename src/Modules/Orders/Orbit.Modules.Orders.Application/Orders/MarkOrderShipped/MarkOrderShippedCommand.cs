using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Orders.Application.Orders.MarkOrderShipped;

public sealed record MarkOrderShippedCommand(Guid OrderId, string Carrier, string TrackingCode) : ICommand;
