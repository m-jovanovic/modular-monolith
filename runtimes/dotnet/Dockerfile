FROM mcr.microsoft.com/dotnet/sdk:11.0 AS build
WORKDIR /src

COPY global.json Directory.Build.props Directory.Packages.props .editorconfig ./

COPY src/Api/Orbit.Api.csproj src/Api/
COPY src/Common/Orbit.Common/Orbit.Common.csproj src/Common/Orbit.Common/
COPY src/Modules/Orbit.Modules.csproj src/Modules/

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
