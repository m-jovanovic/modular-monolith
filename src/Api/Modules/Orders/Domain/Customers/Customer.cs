using ModularMonolith.Common.Domain;

namespace ModularMonolith.Modules.Orders.Domain.Customers;

public sealed class Customer : Entity
{
    private Customer()
    {
        Email = string.Empty;
        FirstName = string.Empty;
        LastName = string.Empty;
    }

    public Guid Id { get; private set; }

    public string Email { get; private set; }

    public string FirstName { get; private set; }

    public string LastName { get; private set; }

    public string FullName => $"{FirstName} {LastName}".Trim();

    public DateTime CreatedAtUtc { get; private set; }

    public static Customer Create(Guid id, string email, string firstName, string lastName, DateTime createdAtUtc) =>
        new()
        {
            Id = id,
            Email = email.Trim().ToLowerInvariant(),
            FirstName = firstName.Trim(),
            LastName = lastName.Trim(),
            CreatedAtUtc = createdAtUtc
        };

    public void UpdateName(string firstName, string lastName)
    {
        FirstName = firstName.Trim();
        LastName = lastName.Trim();
    }
}
