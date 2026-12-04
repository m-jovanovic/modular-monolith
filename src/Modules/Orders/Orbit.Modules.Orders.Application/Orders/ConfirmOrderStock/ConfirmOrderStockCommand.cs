using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Orders.Application.Orders.ConfirmOrderStock;

public sealed record ConfirmOrderStockCommand(Guid OrderId) : ICommand;
