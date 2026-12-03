param(
    [Parameter(Mandatory = $true)]
    [ValidatePattern('^[A-Z][a-zA-Z0-9]+$')]
    [string]$ModuleName,

    [Parameter(Mandatory = $false)]
    [string]$SchemaName = "",

    [Parameter(Mandatory = $false)]
    [string]$SolutionPrefix = "Orbit",

    [Parameter(Mandatory = $false)]
    [ValidateSet("dotnet", "rust", "go", "typescript", "python", "java")]
    [string]$Runtime = "dotnet"
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot

if ([string]::IsNullOrWhiteSpace($SchemaName)) {
    $SchemaName = ($ModuleName -creplace '([a-z0-9])([A-Z])', '$1_$2').ToLowerInvariant()
}

if ($Runtime -ne "dotnet") {
    Push-Location $RepoRoot
    try {
        dotnet run scripts/PolyglotCli.cs -- scaffold $ModuleName $SchemaName --runtime $Runtime
        exit $LASTEXITCODE
    }
    finally {
        Pop-Location
    }
}

$ModuleRoot = Join-Path $RepoRoot "src/Modules/$ModuleName"
if (Test-Path $ModuleRoot) {
    throw "Module directory already exists at $ModuleRoot"
}

$DomainProj = "$SolutionPrefix.Modules.$ModuleName.Domain"
$EventsProj = "$SolutionPrefix.Modules.$ModuleName.IntegrationEvents"
$AppProj    = "$SolutionPrefix.Modules.$ModuleName.Application"
$PresProj   = "$SolutionPrefix.Modules.$ModuleName.Presentation"
$InfraProj  = "$SolutionPrefix.Modules.$ModuleName.Infrastructure"

foreach ($proj in @($DomainProj, $EventsProj, $AppProj, $PresProj, $InfraProj)) {
    New-Item -ItemType Directory -Force -Path (Join-Path $ModuleRoot $proj) | Out-Null
}

Set-Content -Path (Join-Path $ModuleRoot "$DomainProj/$DomainProj.csproj") -Value @"
<Project Sdk="Microsoft.NET.Sdk">
  <ItemGroup>
    <ProjectReference Include="..\..\..\Common\$SolutionPrefix.Common.Domain\$SolutionPrefix.Common.Domain.csproj" />
  </ItemGroup>
</Project>
"@

Set-Content -Path (Join-Path $ModuleRoot "$DomainProj/I${ModuleName}UnitOfWork.cs") -Value @"
namespace $DomainProj;

public interface I${ModuleName}UnitOfWork
{
    Task<int> SaveChangesAsync(CancellationToken cancellationToken = default);
}
"@

Set-Content -Path (Join-Path $ModuleRoot "$EventsProj/$EventsProj.csproj") -Value @"
<Project Sdk="Microsoft.NET.Sdk">
  <ItemGroup>
    <ProjectReference Include="..\..\..\Common\$SolutionPrefix.Common.Application\$SolutionPrefix.Common.Application.csproj" />
  </ItemGroup>
</Project>
"@

Set-Content -Path (Join-Path $ModuleRoot "$AppProj/$AppProj.csproj") -Value @"
<Project Sdk="Microsoft.NET.Sdk">
  <ItemGroup>
    <ProjectReference Include="..\..\..\Common\$SolutionPrefix.Common.Application\$SolutionPrefix.Common.Application.csproj" />
    <ProjectReference Include="..\$DomainProj\$DomainProj.csproj" />
    <ProjectReference Include="..\$EventsProj\$EventsProj.csproj" />
  </ItemGroup>
</Project>
"@

Set-Content -Path (Join-Path $ModuleRoot "$AppProj/AssemblyReference.cs") -Value @"
using System.Reflection;

namespace $AppProj;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}
"@

Set-Content -Path (Join-Path $ModuleRoot "$PresProj/$PresProj.csproj") -Value @"
<Project Sdk="Microsoft.NET.Sdk">
  <ItemGroup>
    <ProjectReference Include="..\..\..\Common\$SolutionPrefix.Common.Presentation\$SolutionPrefix.Common.Presentation.csproj" />
    <ProjectReference Include="..\$AppProj\$AppProj.csproj" />
  </ItemGroup>
</Project>
"@

Set-Content -Path (Join-Path $ModuleRoot "$PresProj/AssemblyReference.cs") -Value @"
using System.Reflection;

namespace $PresProj;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}

internal static class Tags
{
    internal const string $ModuleName = "$ModuleName";
}
"@

Set-Content -Path (Join-Path $ModuleRoot "$InfraProj/$InfraProj.csproj") -Value @"
<Project Sdk="Microsoft.NET.Sdk">
  <ItemGroup>
    <ProjectReference Include="..\..\..\Common\$SolutionPrefix.Common.Infrastructure\$SolutionPrefix.Common.Infrastructure.csproj" />
    <ProjectReference Include="..\$AppProj\$AppProj.csproj" />
    <ProjectReference Include="..\$PresProj\$PresProj.csproj" />
  </ItemGroup>
</Project>
"@

Set-Content -Path (Join-Path $ModuleRoot "$InfraProj/${ModuleName}Module.cs") -Value @"
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using $SolutionPrefix.Common.Infrastructure;
using $SolutionPrefix.Common.Infrastructure.Inbox;
using $SolutionPrefix.Common.Infrastructure.Outbox;
using $SolutionPrefix.Common.Infrastructure.Pipeline;
using $SolutionPrefix.Common.Presentation.Endpoints;
using $DomainProj;

namespace $InfraProj;

public static class Schemas
{
    public const string $ModuleName = "$SchemaName";
}

public sealed class ${ModuleName}DbContext(DbContextOptions<${ModuleName}DbContext> options)
    : DbContext(options), I${ModuleName}UnitOfWork
{
    protected override void OnModelCreating(ModelBuilder modelBuilder)
    {
        modelBuilder.HasDefaultSchema(Schemas.$ModuleName);

        modelBuilder.ApplyConfiguration(new OutboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new OutboxMessageConsumerConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConsumerConfiguration());
    }
}

public static class ${ModuleName}Module
{
    public static IServiceCollection Add${ModuleName}Module(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddModuleApplication(Application.AssemblyReference.Assembly);
        services.AddEndpoints(Presentation.AssemblyReference.Assembly);

        services.AddModuleDatabase<${ModuleName}DbContext>(
            configuration,
            moduleName: "$ModuleName",
            schemaName: Schemas.$ModuleName,
            domainAssembly: typeof(I${ModuleName}UnitOfWork).Assembly);

        services.AddScoped<I${ModuleName}UnitOfWork>(sp => sp.GetRequiredService<${ModuleName}DbContext>());

        return services;
    }
}
"@

Write-Host "Scaffolded module '$ModuleName' with schema '$SchemaName' at $ModuleRoot" -ForegroundColor Green
Write-Host "Next steps: see .agents/skills/scaffold-module/SKILL.md to register in Orbit.slnx, Orbit.Api, Migrations, and ArchitectureTests." -ForegroundColor Yellow
