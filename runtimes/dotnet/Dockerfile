FROM mcr.microsoft.com/dotnet/sdk:11.0 AS build
WORKDIR /src

COPY global.json Directory.Build.props Directory.Packages.props .editorconfig ./

COPY src/Api/Orbit.Api.csproj src/Api/
COPY src/Common/Orbit.Common.Domain/Orbit.Common.Domain.csproj src/Common/Orbit.Common.Domain/
COPY src/Common/Orbit.Common.Application/Orbit.Common.Application.csproj src/Common/Orbit.Common.Application/
COPY src/Common/Orbit.Common.Presentation/Orbit.Common.Presentation.csproj src/Common/Orbit.Common.Presentation/
COPY src/Common/Orbit.Common.EventBus/Orbit.Common.EventBus.csproj src/Common/Orbit.Common.EventBus/
COPY src/Common/Orbit.Common.Infrastructure/Orbit.Common.Infrastructure.csproj src/Common/Orbit.Common.Infrastructure/

COPY src/Modules/Users/Orbit.Modules.Users.Domain/Orbit.Modules.Users.Domain.csproj src/Modules/Users/Orbit.Modules.Users.Domain/
COPY src/Modules/Users/Orbit.Modules.Users.IntegrationEvents/Orbit.Modules.Users.IntegrationEvents.csproj src/Modules/Users/Orbit.Modules.Users.IntegrationEvents/
COPY src/Modules/Users/Orbit.Modules.Users.Application/Orbit.Modules.Users.Application.csproj src/Modules/Users/Orbit.Modules.Users.Application/
COPY src/Modules/Users/Orbit.Modules.Users.Presentation/Orbit.Modules.Users.Presentation.csproj src/Modules/Users/Orbit.Modules.Users.Presentation/
COPY src/Modules/Users/Orbit.Modules.Users.Infrastructure/Orbit.Modules.Users.Infrastructure.csproj src/Modules/Users/Orbit.Modules.Users.Infrastructure/

COPY src/Modules/Catalog/Orbit.Modules.Catalog.Domain/Orbit.Modules.Catalog.Domain.csproj src/Modules/Catalog/Orbit.Modules.Catalog.Domain/
COPY src/Modules/Catalog/Orbit.Modules.Catalog.PublicApi/Orbit.Modules.Catalog.PublicApi.csproj src/Modules/Catalog/Orbit.Modules.Catalog.PublicApi/
COPY src/Modules/Catalog/Orbit.Modules.Catalog.IntegrationEvents/Orbit.Modules.Catalog.IntegrationEvents.csproj src/Modules/Catalog/Orbit.Modules.Catalog.IntegrationEvents/
COPY src/Modules/Catalog/Orbit.Modules.Catalog.Application/Orbit.Modules.Catalog.Application.csproj src/Modules/Catalog/Orbit.Modules.Catalog.Application/
COPY src/Modules/Catalog/Orbit.Modules.Catalog.Presentation/Orbit.Modules.Catalog.Presentation.csproj src/Modules/Catalog/Orbit.Modules.Catalog.Presentation/
COPY src/Modules/Catalog/Orbit.Modules.Catalog.Infrastructure/Orbit.Modules.Catalog.Infrastructure.csproj src/Modules/Catalog/Orbit.Modules.Catalog.Infrastructure/

COPY src/Modules/Inventory/Orbit.Modules.Inventory.Domain/Orbit.Modules.Inventory.Domain.csproj src/Modules/Inventory/Orbit.Modules.Inventory.Domain/
COPY src/Modules/Inventory/Orbit.Modules.Inventory.IntegrationEvents/Orbit.Modules.Inventory.IntegrationEvents.csproj src/Modules/Inventory/Orbit.Modules.Inventory.IntegrationEvents/
COPY src/Modules/Inventory/Orbit.Modules.Inventory.Application/Orbit.Modules.Inventory.Application.csproj src/Modules/Inventory/Orbit.Modules.Inventory.Application/
COPY src/Modules/Inventory/Orbit.Modules.Inventory.Presentation/Orbit.Modules.Inventory.Presentation.csproj src/Modules/Inventory/Orbit.Modules.Inventory.Presentation/
COPY src/Modules/Inventory/Orbit.Modules.Inventory.Infrastructure/Orbit.Modules.Inventory.Infrastructure.csproj src/Modules/Inventory/Orbit.Modules.Inventory.Infrastructure/

COPY src/Modules/Orders/Orbit.Modules.Orders.Domain/Orbit.Modules.Orders.Domain.csproj src/Modules/Orders/Orbit.Modules.Orders.Domain/
COPY src/Modules/Orders/Orbit.Modules.Orders.IntegrationEvents/Orbit.Modules.Orders.IntegrationEvents.csproj src/Modules/Orders/Orbit.Modules.Orders.IntegrationEvents/
COPY src/Modules/Orders/Orbit.Modules.Orders.Application/Orbit.Modules.Orders.Application.csproj src/Modules/Orders/Orbit.Modules.Orders.Application/
COPY src/Modules/Orders/Orbit.Modules.Orders.Presentation/Orbit.Modules.Orders.Presentation.csproj src/Modules/Orders/Orbit.Modules.Orders.Presentation/
COPY src/Modules/Orders/Orbit.Modules.Orders.Infrastructure/Orbit.Modules.Orders.Infrastructure.csproj src/Modules/Orders/Orbit.Modules.Orders.Infrastructure/

COPY src/Modules/Shipments/Orbit.Modules.Shipments.Domain/Orbit.Modules.Shipments.Domain.csproj src/Modules/Shipments/Orbit.Modules.Shipments.Domain/
COPY src/Modules/Shipments/Orbit.Modules.Shipments.IntegrationEvents/Orbit.Modules.Shipments.IntegrationEvents.csproj src/Modules/Shipments/Orbit.Modules.Shipments.IntegrationEvents/
COPY src/Modules/Shipments/Orbit.Modules.Shipments.Application/Orbit.Modules.Shipments.Application.csproj src/Modules/Shipments/Orbit.Modules.Shipments.Application/
COPY src/Modules/Shipments/Orbit.Modules.Shipments.Presentation/Orbit.Modules.Shipments.Presentation.csproj src/Modules/Shipments/Orbit.Modules.Shipments.Presentation/
COPY src/Modules/Shipments/Orbit.Modules.Shipments.Infrastructure/Orbit.Modules.Shipments.Infrastructure.csproj src/Modules/Shipments/Orbit.Modules.Shipments.Infrastructure/

RUN dotnet restore src/Api/Orbit.Api.csproj

COPY src/Common/ src/Common/
COPY src/Modules/ src/Modules/
COPY src/Api/ src/Api/
ARG RUN_ANALYZERS=true
RUN dotnet publish src/Api/Orbit.Api.csproj -c Release --no-restore -p:RunAnalyzers=${RUN_ANALYZERS} -o /app/publish

FROM mcr.microsoft.com/dotnet/aspnet:11.0 AS final
WORKDIR /app
COPY --from=build /app/publish .
USER $APP_UID
EXPOSE 8080
ENTRYPOINT ["dotnet", "Orbit.Api.dll"]
