using System.Reflection;

namespace Orbit.Modules.Catalog.Application;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}
