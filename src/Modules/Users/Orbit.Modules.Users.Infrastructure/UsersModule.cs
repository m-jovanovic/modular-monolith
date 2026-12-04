using System.Globalization;
using System.IdentityModel.Tokens.Jwt;
using System.Security.Claims;
using System.Security.Cryptography;
using System.Text;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Options;
using Microsoft.IdentityModel.Tokens;
using Orbit.Common.Application.Authorization;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Infrastructure;
using Orbit.Common.Infrastructure.Authentication;
using Orbit.Common.Infrastructure.Inbox;
using Orbit.Common.Infrastructure.Outbox;
using Orbit.Common.Infrastructure.Pipeline;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Modules.Users.Application.Users;
using Orbit.Modules.Users.Domain.Abstractions;
using Orbit.Modules.Users.Domain.Users;
using Org.BouncyCastle.Crypto.Generators;
using Org.BouncyCastle.Crypto.Parameters;

namespace Orbit.Modules.Users.Infrastructure;

public static class Schemas
{
    public const string Users = "users";
}

public sealed class UsersDbContext(DbContextOptions<UsersDbContext> options)
    : DbContext(options), IUsersUnitOfWork
{
    internal DbSet<User> Users => Set<User>();

    protected override void OnModelCreating(ModelBuilder modelBuilder)
    {
        modelBuilder.HasDefaultSchema(Schemas.Users);

        modelBuilder.ApplyConfiguration(new OutboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new OutboxMessageConsumerConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConsumerConfiguration());

        modelBuilder.ApplyConfiguration(new PermissionConfiguration());
        modelBuilder.ApplyConfiguration(new RoleConfiguration());
        modelBuilder.ApplyConfiguration(new UserConfiguration());
    }

    public override Task<int> SaveChangesAsync(CancellationToken cancellationToken = default)
    {
        ChangeTracker.DetectChanges();
        foreach (Microsoft.EntityFrameworkCore.ChangeTracking.EntityEntry<Role> roleEntry in ChangeTracker.Entries<Role>())
        {
            if (roleEntry.State == EntityState.Added)
            {
                roleEntry.State = EntityState.Unchanged;
            }
        }

        return base.SaveChangesAsync(cancellationToken);
    }
}

internal sealed class PermissionConfiguration : IEntityTypeConfiguration<Permission>
{
    public void Configure(EntityTypeBuilder<Permission> builder)
    {
        builder.ToTable("permissions");
        builder.HasKey(p => p.Code);
        builder.Property(p => p.Code).HasMaxLength(100);

        builder.HasData(
            Permission.GetUser,
            Permission.ModifyUser,
            Permission.ReadCatalog,
            Permission.ModifyCatalog,
            Permission.ReadInventory,
            Permission.ModifyInventory,
            Permission.ReadOrders,
            Permission.CreateOrders,
            Permission.ManageOrders,
            Permission.ReadShipments,
            Permission.ManageShipments,
            Permission.ReadSystem);
    }
}

internal sealed class RoleConfiguration : IEntityTypeConfiguration<Role>
{
    public void Configure(EntityTypeBuilder<Role> builder)
    {
        builder.ToTable("roles");
        builder.HasKey(r => r.Name);
        builder.Property(r => r.Name).HasMaxLength(50);

        builder
            .HasMany<User>()
            .WithMany(u => u.Roles)
            .UsingEntity(
                "user_roles",
                u => u.HasOne(typeof(User)).WithMany().HasForeignKey("user_id").HasPrincipalKey(nameof(User.Id)),
                r => r.HasOne(typeof(Role)).WithMany().HasForeignKey("role_name").HasPrincipalKey(nameof(Role.Name)),
                je => je.HasKey("user_id", "role_name"));

        builder
            .HasMany<Permission>()
            .WithMany()
            .UsingEntity(
                "role_permissions",
                p => p.HasOne(typeof(Permission)).WithMany().HasForeignKey("permission_code").HasPrincipalKey(nameof(Permission.Code)),
                r => r.HasOne(typeof(Role)).WithMany().HasForeignKey("role_name").HasPrincipalKey(nameof(Role.Name)),
                je =>
                {
                    je.HasKey("role_name", "permission_code");
                    je.HasData(
                        // Admin has full permissions across all modules
                        Grant(Role.Admin, Permission.GetUser),
                        Grant(Role.Admin, Permission.ModifyUser),
                        Grant(Role.Admin, Permission.ReadCatalog),
                        Grant(Role.Admin, Permission.ModifyCatalog),
                        Grant(Role.Admin, Permission.ReadInventory),
                        Grant(Role.Admin, Permission.ModifyInventory),
                        Grant(Role.Admin, Permission.ReadOrders),
                        Grant(Role.Admin, Permission.CreateOrders),
                        Grant(Role.Admin, Permission.ManageOrders),
                        Grant(Role.Admin, Permission.ReadShipments),
                        Grant(Role.Admin, Permission.ManageShipments),
                        Grant(Role.Admin, Permission.ReadSystem),
                        // CatalogManager
                        Grant(Role.CatalogManager, Permission.GetUser),
                        Grant(Role.CatalogManager, Permission.ReadCatalog),
                        Grant(Role.CatalogManager, Permission.ModifyCatalog),
                        Grant(Role.CatalogManager, Permission.ReadInventory),
                        Grant(Role.CatalogManager, Permission.ReadOrders),
                        Grant(Role.CatalogManager, Permission.ReadSystem),
                        // WarehouseOperator
                        Grant(Role.WarehouseOperator, Permission.GetUser),
                        Grant(Role.WarehouseOperator, Permission.ReadCatalog),
                        Grant(Role.WarehouseOperator, Permission.ReadInventory),
                        Grant(Role.WarehouseOperator, Permission.ModifyInventory),
                        Grant(Role.WarehouseOperator, Permission.ReadOrders),
                        Grant(Role.WarehouseOperator, Permission.ReadShipments),
                        Grant(Role.WarehouseOperator, Permission.ManageShipments),
                        Grant(Role.WarehouseOperator, Permission.ReadSystem),
                        // Customer
                        Grant(Role.Customer, Permission.GetUser),
                        Grant(Role.Customer, Permission.ReadCatalog),
                        Grant(Role.Customer, Permission.ReadInventory),
                        Grant(Role.Customer, Permission.ReadOrders),
                        Grant(Role.Customer, Permission.CreateOrders),
                        Grant(Role.Customer, Permission.ReadShipments));
                });

        builder.HasData(
            Role.Admin,
            Role.CatalogManager,
            Role.WarehouseOperator,
            Role.Customer);
    }

    private static object Grant(Role role, Permission permission) =>
        new
        {
            role_name = role.Name,
            permission_code = permission.Code
        };
}

internal sealed class UserConfiguration : IEntityTypeConfiguration<User>
{
    public void Configure(EntityTypeBuilder<User> builder)
    {
        builder.ToTable("users");
        builder.HasKey(u => u.Id);

        builder.Property(u => u.Email).HasMaxLength(256).IsRequired();
        builder.Property(u => u.FirstName).HasMaxLength(100).IsRequired();
        builder.Property(u => u.LastName).HasMaxLength(100).IsRequired();
        builder.Property(u => u.PasswordHash).HasMaxLength(512).IsRequired(false);
        builder.Property(u => u.IdentityId).HasMaxLength(128).IsRequired();

        builder.HasIndex(u => u.Email).IsUnique();
        builder.HasIndex(u => u.IdentityId).IsUnique();

        builder.Navigation(u => u.Roles)
            .UsePropertyAccessMode(PropertyAccessMode.Field);
    }
}

internal sealed class UserRepository(UsersDbContext dbContext) : IUserRepository
{
    public async Task<User?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default) =>
        await dbContext.Users
            .Include(u => u.Roles)
            .SingleOrDefaultAsync(u => u.Id == id, cancellationToken);

    public async Task<User?> GetByIdentityIdAsync(string identityId, CancellationToken cancellationToken = default) =>
        await dbContext.Users
            .Include(u => u.Roles)
            .SingleOrDefaultAsync(u => u.IdentityId == identityId, cancellationToken);

    public async Task<User?> GetByEmailAsync(string email, CancellationToken cancellationToken = default) =>
        await dbContext.Users
            .Include(u => u.Roles)
            .SingleOrDefaultAsync(u => u.Email == email, cancellationToken);

    public async Task<bool> ExistsByEmailAsync(string email, CancellationToken cancellationToken = default) =>
        await dbContext.Users.AnyAsync(u => u.Email == email, cancellationToken);

    public void Insert(User user)
    {
        foreach (Role role in user.Roles)
        {
            dbContext.Attach(role);
        }

        dbContext.Users.Add(user);
    }
}

internal sealed class PasswordHasher : IPasswordHasher
{
    private const int SaltSize = 16;
    private const int HashSize = 32;
    private const int Argon2MemoryKiB = 19_456;
    private const int Argon2Iterations = 2;
    private const int Argon2Parallelism = 1;
    private const int LegacyPbkdf2Iterations = 100_000;
    private static readonly HashAlgorithmName LegacyPbkdf2Algorithm = HashAlgorithmName.SHA512;

    public string Hash(string password)
    {
        byte[] salt = RandomNumberGenerator.GetBytes(SaltSize);
        return HashWithSalt(password, salt);
    }

    internal static string HashWithSalt(string password, byte[] salt)
    {
        byte[] hash = DeriveArgon2id(password, salt, Argon2MemoryKiB, Argon2Iterations, Argon2Parallelism, HashSize);
        string saltB64 = Convert.ToBase64String(salt).TrimEnd('=');
        string hashB64 = Convert.ToBase64String(hash).TrimEnd('=');
        return $"$argon2id$v=19$m={Argon2MemoryKiB},t={Argon2Iterations},p={Argon2Parallelism}${saltB64}${hashB64}";
    }

    public bool Verify(string password, string passwordHash)
    {
        if (string.IsNullOrWhiteSpace(passwordHash))
        {
            return false;
        }

        return passwordHash.StartsWith("$argon2id$", StringComparison.Ordinal)
            ? VerifyArgon2idPhc(password, passwordHash)
            : VerifyLegacyPbkdf2(password, passwordHash);
    }

    private static bool VerifyArgon2idPhc(string password, string phcHash)
    {
        string[] parts = phcHash.Split('$');
        if (parts.Length != 6 ||
            !string.Equals(parts[1], "argon2id", StringComparison.Ordinal) ||
            !string.Equals(parts[2], "v=19", StringComparison.Ordinal))
        {
            return false;
        }

        if (!TryParseArgon2Params(parts[3], out int memoryKiB, out int iterations, out int parallelism) ||
            !TryDecodeUnpaddedBase64(parts[4], out byte[] salt) ||
            !TryDecodeUnpaddedBase64(parts[5], out byte[] expectedHash) ||
            salt.Length < 8 ||
            expectedHash.Length < 16)
        {
            return false;
        }

        byte[] computed = DeriveArgon2id(password, salt, memoryKiB, iterations, parallelism, expectedHash.Length);
        return CryptographicOperations.FixedTimeEquals(expectedHash, computed);
    }

    private static bool VerifyLegacyPbkdf2(string password, string legacyHash)
    {
        string[] parts = legacyHash.Split('-');
        if (parts.Length != 2 || parts[0].Length != HashSize * 2 || parts[1].Length == 0 || parts[1].Length % 2 != 0)
        {
            return false;
        }

        try
        {
            byte[] expectedHash = Convert.FromHexString(parts[0]);
            byte[] salt = Convert.FromHexString(parts[1]);
            byte[] inputHash = Rfc2898DeriveBytes.Pbkdf2(password, salt, LegacyPbkdf2Iterations, LegacyPbkdf2Algorithm, HashSize);
            return CryptographicOperations.FixedTimeEquals(expectedHash, inputHash);
        }
        catch (FormatException)
        {
            return false;
        }
    }

    private static bool TryParseArgon2Params(string paramSegment, out int memoryKiB, out int iterations, out int parallelism)
    {
        memoryKiB = 0;
        iterations = 0;
        parallelism = 0;

        foreach (string token in paramSegment.Split(','))
        {
            string[] kv = token.Split('=');
            if (kv.Length != 2 || !int.TryParse(kv[1], NumberStyles.None, CultureInfo.InvariantCulture, out int val))
            {
                return false;
            }

            switch (kv[0])
            {
                case "m":
                    memoryKiB = val;
                    break;
                case "t":
                    iterations = val;
                    break;
                case "p":
                    parallelism = val;
                    break;
                default:
                    return false;
            }
        }

        return memoryKiB is >= 8 and <= 524_288
            && iterations is >= 1 and <= 32
            && parallelism is >= 1 and <= 16;
    }

    private static bool TryDecodeUnpaddedBase64(string value, out byte[] decoded)
    {
        decoded = [];
        if (string.IsNullOrEmpty(value))
        {
            return false;
        }

        int remainder = value.Length % 4;
        if (remainder == 1)
        {
            return false;
        }

        string padded = remainder == 0 ? value : value.PadRight(value.Length + (4 - remainder), '=');
        try
        {
            decoded = Convert.FromBase64String(padded);
            return true;
        }
        catch (FormatException)
        {
            return false;
        }
    }

    private static byte[] DeriveArgon2id(
        string password,
        byte[] salt,
        int memoryKiB,
        int iterations,
        int parallelism,
        int hashSize)
    {
        Argon2Parameters parameters = new Argon2Parameters.Builder(Argon2Parameters.Argon2id)
            .WithVersion(Argon2Parameters.Version13)
            .WithMemoryAsKB(memoryKiB)
            .WithIterations(iterations)
            .WithParallelism(parallelism)
            .WithSalt(salt)
            .Build();

        Argon2BytesGenerator generator = new();
        generator.Init(parameters);

        byte[] output = new byte[hashSize];
        generator.GenerateBytes(Encoding.UTF8.GetBytes(password), output);
        return output;
    }
}

internal sealed class JwtProvider(IOptions<JwtOptions> options) : IJwtProvider
{
    private readonly JwtOptions _options = options.Value;

    public string CreateToken(Guid userId, string identityId, string email, IEnumerable<string> roles)
    {
        List<Claim> claims =
        [
            new(JwtRegisteredClaimNames.Sub, userId.ToString()),
            new(ClaimTypes.NameIdentifier, identityId),
            new(JwtRegisteredClaimNames.Email, email),
            new(JwtRegisteredClaimNames.Jti, Guid.NewGuid().ToString())
        ];

        foreach (string role in roles)
        {
            claims.Add(new Claim(ClaimTypes.Role, role));
        }

        SymmetricSecurityKey securityKey = new(Encoding.UTF8.GetBytes(_options.SecretKey));
        SigningCredentials credentials = new(securityKey, SecurityAlgorithms.HmacSha512);

        JwtSecurityToken token = new(
            issuer: _options.Issuer,
            audience: _options.Audience,
            claims: claims,
            expires: DateTime.UtcNow.AddMinutes(_options.ExpirationInMinutes),
            signingCredentials: credentials);

        return new JwtSecurityTokenHandler().WriteToken(token);
    }
}

internal sealed class PermissionService(
    IQueryHandler<GetUserPermissionsQuery, PermissionsResponse> queryHandler,
    ICommandHandler<ProvisionExternalUserCommand, Guid> provisionHandler) : IPermissionService
{
    public async Task<Result<PermissionsResponse>> GetUserPermissionsAsync(
        string identityId,
        CancellationToken cancellationToken = default)
    {
        return await queryHandler.Handle(new GetUserPermissionsQuery(identityId), cancellationToken);
    }

    public async Task<Result<PermissionsResponse>> GetOrProvisionExternalUserAsync(
        ExternalIdentityInfo externalIdentity,
        CancellationToken cancellationToken = default)
    {
        Result<Guid> provisioned = await provisionHandler.Handle(
            new ProvisionExternalUserCommand(
                externalIdentity.IdentityId,
                externalIdentity.Email,
                externalIdentity.FirstName,
                externalIdentity.LastName),
            cancellationToken);

        if (provisioned.IsFailure)
        {
            return Result.Failure<PermissionsResponse>(provisioned.Error);
        }

        return await queryHandler.Handle(
            new GetUserPermissionsQuery(externalIdentity.IdentityId),
            cancellationToken);
    }
}

public static class UsersModule
{
    public static IServiceCollection AddUsersModule(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddModuleApplication(Application.AssemblyReference.Assembly);
        services.AddEndpoints(Presentation.AssemblyReference.Assembly);

        services.AddModuleDatabase<UsersDbContext>(
            configuration,
            moduleName: "Users",
            schemaName: Schemas.Users,
            domainAssembly: typeof(User).Assembly);

        services.AddScoped<IUserRepository, UserRepository>();
        services.AddScoped<IUsersUnitOfWork>(sp => sp.GetRequiredService<UsersDbContext>());
        services.AddSingleton<IPasswordHasher, PasswordHasher>();
        services.AddSingleton<IJwtProvider, JwtProvider>();
        services.AddScoped<IPermissionService, PermissionService>();

        return services;
    }
}
