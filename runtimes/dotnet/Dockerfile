FROM mcr.microsoft.com/dotnet/sdk:11.0 AS build
WORKDIR /src

COPY global.json Directory.Build.props Directory.Packages.props .editorconfig ./

COPY src/Api/ModularMonolith.Api.csproj src/Api/
COPY src/Common/ModularMonolith.Common/ModularMonolith.Common.csproj src/Common/ModularMonolith.Common/

RUN dotnet restore src/Api/ModularMonolith.Api.csproj

COPY src/Common/ src/Common/
COPY src/Api/ src/Api/
ARG RUN_ANALYZERS=true
RUN dotnet publish src/Api/ModularMonolith.Api.csproj -c Release --no-restore -p:RunAnalyzers=${RUN_ANALYZERS} -o /app/publish

FROM mcr.microsoft.com/dotnet/aspnet:11.0 AS final
WORKDIR /app
COPY --from=build /app/publish .
USER $APP_UID
EXPOSE 8080
ENTRYPOINT ["dotnet", "ModularMonolith.Api.dll"]
