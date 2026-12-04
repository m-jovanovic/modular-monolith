using Orbit.Common.Domain;

namespace Orbit.Modules.Users.Domain.Users;

public sealed class Role
{
    public static readonly Role Admin = new("Admin");
    public static readonly Role CatalogManager = new("CatalogManager");
    public static readonly Role WarehouseOperator = new("WarehouseOperator");
    public static readonly Role Customer = new("Customer");

    private Role()
    {
        Name = string.Empty;
    }

    private Role(string name)
    {
        Name = name;
    }

    public string Name { get; private set; }

    public static Role? FromName(string name) =>
        name switch
        {
            "Admin" => Admin,
            "CatalogManager" => CatalogManager,
            "WarehouseOperator" => WarehouseOperator,
            "Customer" => Customer,
            _ => null
        };
}

public sealed class Permission
{
    public static readonly Permission GetUser = new("users:read");
    public static readonly Permission ModifyUser = new("users:modify");

    public static readonly Permission ReadCatalog = new("catalog:read");
    public static readonly Permission ModifyCatalog = new("catalog:modify");

    public static readonly Permission ReadInventory = new("inventory:read");
    public static readonly Permission ModifyInventory = new("inventory:modify");

    public static readonly Permission ReadOrders = new("orders:read");
    public static readonly Permission CreateOrders = new("orders:create");
    public static readonly Permission ManageOrders = new("orders:manage");

    public static readonly Permission ReadShipments = new("shipments:read");
    public static readonly Permission ManageShipments = new("shipments:manage");

    public static readonly Permission ReadSystem = new("system:read");

    private Permission()
    {
        Code = string.Empty;
    }

    public Permission(string code)
    {
        Code = code;
    }

    public string Code { get; private set; }
}

public sealed record UserRegisteredDomainEvent(Guid UserId) : DomainEvent;

public sealed record UserProfileUpdatedDomainEvent(Guid UserId, string FirstName, string LastName) : DomainEvent;

public static class UserErrors
{
    public static Error NotFound(Guid userId) =>
        Error.NotFound("Users.NotFound", $"The user with identifier '{userId}' was not found.");

    public static readonly Error EmailAlreadyInUse =
        Error.Conflict("Users.EmailAlreadyInUse", "The specified email address is already registered.");

    public static readonly Error InvalidCredentials =
        Error.Problem("Users.InvalidCredentials", "Invalid email or password.");

    public static readonly Error Deactivated =
        Error.Problem("Users.Deactivated", "This user account has been deactivated.");

    public static Error InvalidRole(string roleName) =>
        Error.Problem("Users.InvalidRole", $"The role '{roleName}' is not recognized.");
}

public sealed class User : Entity
{
    private readonly List<Role> _roles = [];

    private User()
    {
        Email = string.Empty;
        FirstName = string.Empty;
        LastName = string.Empty;
        PasswordHash = string.Empty;
        IdentityId = string.Empty;
    }

    public Guid Id { get; private set; }

    public string Email { get; private set; }

    public string FirstName { get; private set; }

    public string LastName { get; private set; }

    public string? PasswordHash { get; private set; }

    public string IdentityId { get; private set; }

    public bool IsActive { get; private set; }

    public DateTime CreatedAtUtc { get; private set; }

    public IReadOnlyCollection<Role> Roles => _roles.AsReadOnly();

    public static Result<User> Create(
        string email,
        string firstName,
        string lastName,
        string passwordHash,
        Role initialRole,
        DateTime createdAtUtc)
    {
        if (string.IsNullOrWhiteSpace(email))
        {
            return Result.Failure<User>(Error.Problem("Users.InvalidEmail", "Email is required."));
        }

        Guid id = Guid.NewGuid();
        User user = new()
        {
            Id = id,
            Email = email.Trim().ToLowerInvariant(),
            FirstName = firstName.Trim(),
            LastName = lastName.Trim(),
            PasswordHash = passwordHash,
            IdentityId = id.ToString(),
            IsActive = true,
            CreatedAtUtc = createdAtUtc
        };

        user._roles.Add(initialRole);
        user.Raise(new UserRegisteredDomainEvent(user.Id));

        return user;
    }

    public static Result<User> CreateFromExternalIdentity(
        string identityId,
        string email,
        string firstName,
        string lastName,
        Role initialRole,
        DateTime createdAtUtc)
    {
        if (string.IsNullOrWhiteSpace(identityId))
        {
            return Result.Failure<User>(Error.Problem("Users.InvalidIdentityId", "External identity subject is required."));
        }

        if (string.IsNullOrWhiteSpace(email))
        {
            return Result.Failure<User>(Error.Problem("Users.InvalidEmail", "Email is required."));
        }

        User user = new()
        {
            Id = Guid.NewGuid(),
            Email = email.Trim().ToLowerInvariant(),
            FirstName = firstName.Trim(),
            LastName = lastName.Trim(),
            PasswordHash = null,
            IdentityId = identityId.Trim(),
            IsActive = true,
            CreatedAtUtc = createdAtUtc
        };

        user._roles.Add(initialRole);
        user.Raise(new UserRegisteredDomainEvent(user.Id));

        return user;
    }

    public void LinkExternalIdentity(string identityId)
    {
        if (!string.IsNullOrWhiteSpace(identityId))
        {
            IdentityId = identityId.Trim();
        }
    }

    public Result UpdateProfile(string firstName, string lastName)
    {
        string trimmedFirst = firstName.Trim();
        string trimmedLast = lastName.Trim();

        if (FirstName == trimmedFirst && LastName == trimmedLast)
        {
            return Result.Success();
        }

        FirstName = trimmedFirst;
        LastName = trimmedLast;

        Raise(new UserProfileUpdatedDomainEvent(Id, FirstName, LastName));
        return Result.Success();
    }

    public void SetSingleRole(Role role)
    {
        _roles.Clear();
        _roles.Add(role);
    }

    public void UpgradePasswordHash(string newPasswordHash)
    {
        if (!string.IsNullOrWhiteSpace(newPasswordHash))
        {
            PasswordHash = newPasswordHash;
        }
    }

    public void Deactivate() => IsActive = false;

    public void Activate() => IsActive = true;
}

public interface IUserRepository
{
    Task<User?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default);

    Task<User?> GetByIdentityIdAsync(string identityId, CancellationToken cancellationToken = default);

    Task<User?> GetByEmailAsync(string email, CancellationToken cancellationToken = default);

    Task<bool> ExistsByEmailAsync(string email, CancellationToken cancellationToken = default);

    void Insert(User user);
}
