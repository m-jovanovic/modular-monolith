namespace ModularMonolith.Common;

public sealed record RegisteredModuleSchema(
    string ModuleName,
    string SchemaName,
    Type DbContextType);

public sealed class ModuleSchemaRegistry
{
    private readonly List<RegisteredModuleSchema> _modules = [];

    public ModuleSchemaRegistry(IEnumerable<RegisteredModuleSchema>? descriptors = null)
    {
        if (descriptors is null)
        {
            return;
        }

        foreach (RegisteredModuleSchema descriptor in descriptors)
        {
            Register(descriptor);
        }
    }

    public IReadOnlyCollection<RegisteredModuleSchema> Modules => _modules.AsReadOnly();

    public void Register(RegisteredModuleSchema descriptor)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(descriptor.ModuleName);
        ArgumentException.ThrowIfNullOrWhiteSpace(descriptor.SchemaName);

        if (_modules.Contains(descriptor))
        {
            return;
        }

        if (_modules.Any(m => m.DbContextType == descriptor.DbContextType ||
            string.Equals(m.ModuleName, descriptor.ModuleName, StringComparison.OrdinalIgnoreCase) ||
            string.Equals(m.SchemaName, descriptor.SchemaName, StringComparison.OrdinalIgnoreCase)))
        {
            throw new InvalidOperationException(
                $"Conflicting module registration for '{descriptor.ModuleName}' and schema '{descriptor.SchemaName}'.");
        }

        _modules.Add(descriptor);
    }
}
