using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Orders.Application.Customers.UpsertCustomer;

public sealed record UpsertCustomerCommand(
    Guid CustomerId,
    string Email,
    string FirstName,
    string LastName) : ICommand;
