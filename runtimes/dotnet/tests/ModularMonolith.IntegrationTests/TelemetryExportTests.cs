using System.Collections.Concurrent;
using System.Diagnostics;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.AspNetCore.Server.Kestrel.Core;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using OpenTelemetry.Logs;
using OpenTelemetry.Metrics;
using OpenTelemetry.Trace;
using Xunit;

namespace ModularMonolith.IntegrationTests;

/// <summary>With <c>OTEL_EXPORTER_OTLP_ENDPOINT</c> set, traces, metrics and logs reach that collector over gRPC.</summary>
public sealed class TelemetryExportTests(ModularMonolithWebAppFactory factory) : IClassFixture<ModularMonolithWebAppFactory>
{
    [Fact]
    public async Task AnOtlpEndpoint_ReceivesTracesMetricsAndLogs()
    {
        ConcurrentDictionary<string, string> received = new();
        await using WebApplication collector = await StartCollectorAsync(received);

        await using WebApplicationFactory<Program> exporting = factory.WithWebHostBuilder(builder =>
            builder.UseSetting("OTEL_EXPORTER_OTLP_ENDPOINT", collector.Urls.Single()));
        using HttpClient client = exporting.CreateClient();

        // The client gets its response before the server ends the request's span, so one flush can come too early.
        for (Stopwatch elapsed = Stopwatch.StartNew(); ;)
        {
            (await client.GetAsync("/api/system/architecture")).EnsureSuccessStatusCode();
            exporting.Services.GetRequiredService<ILogger<TelemetryExportTests>>().LogWarning("exported-log-line");

            Assert.True(exporting.Services.GetRequiredService<TracerProvider>().ForceFlush(10_000));
            Assert.True(exporting.Services.GetRequiredService<MeterProvider>().ForceFlush(10_000));
            Assert.True(exporting.Services.GetRequiredService<LoggerProvider>().ForceFlush(10_000));

            bool complete = Exported("trace.v1.TraceService").Contains("/api/system/architecture", StringComparison.Ordinal)
                && Exported("metrics.v1.MetricsService").Contains("http.server.request.duration", StringComparison.Ordinal)
                && Exported("logs.v1.LogsService").Contains("exported-log-line", StringComparison.Ordinal);
            if (complete || elapsed.Elapsed > TimeSpan.FromSeconds(10))
            {
                break;
            }

            await Task.Delay(50);
        }

        // The payload is protobuf, in which names stay readable.
        Assert.Contains("/api/system/architecture", Exported("trace.v1.TraceService"), StringComparison.Ordinal);
        Assert.Contains("http.server.request.duration", Exported("metrics.v1.MetricsService"), StringComparison.Ordinal);
        Assert.Contains("exported-log-line", Exported("logs.v1.LogsService"), StringComparison.Ordinal);

        string Exported(string service) => received.GetValueOrDefault($"/opentelemetry.proto.collector.{service}/Export", string.Empty);
    }

    /// <summary>Answers every gRPC export with an empty success and keeps what was sent, per service.</summary>
    private static async Task<WebApplication> StartCollectorAsync(ConcurrentDictionary<string, string> received)
    {
        WebApplicationBuilder builder = WebApplication.CreateSlimBuilder();
        builder.Logging.ClearProviders();
        builder.WebHost.UseUrls("http://127.0.0.1:0");
        builder.WebHost.ConfigureKestrel(kestrel => kestrel.ConfigureEndpointDefaults(e => e.Protocols = HttpProtocols.Http2));
        WebApplication collector = builder.Build();
        collector.MapPost("/{service}/Export", async (HttpContext context) =>
        {
            using MemoryStream body = new();
            await context.Request.Body.CopyToAsync(body);
            string text = System.Text.Encoding.Latin1.GetString(body.ToArray());
            received.AddOrUpdate(context.Request.Path.Value!, text, (_, earlier) => earlier + text);

            context.Response.ContentType = "application/grpc";
            context.Response.DeclareTrailer("grpc-status");
            await context.Response.Body.WriteAsync(new byte[5]);
            context.Response.AppendTrailer("grpc-status", "0");
        });
        await collector.StartAsync();
        return collector;
    }
}
