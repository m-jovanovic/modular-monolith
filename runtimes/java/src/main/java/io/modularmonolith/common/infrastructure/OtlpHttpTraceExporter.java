package io.modularmonolith.common.infrastructure;

import io.modularmonolith.common.application.TraceContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

public final class OtlpHttpTraceExporter implements TraceContext.Exporter, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OtlpHttpTraceExporter.class);

    private final String serviceName;
    private final URI tracesUri;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final LinkedBlockingQueue<TraceContext.RecordedSpan> queue = new LinkedBlockingQueue<>(4096);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread exporterThread;

    public OtlpHttpTraceExporter(String serviceName, String tracesUrl, ObjectMapper objectMapper) {
        this.serviceName = serviceName;
        this.tracesUri = (tracesUrl != null && !tracesUrl.isBlank()) ? URI.create(tracesUrl) : null;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    public synchronized void start() {
        if (tracesUri == null || !running.compareAndSet(false, true)) {
            return;
        }
        exporterThread = Thread.ofVirtual()
                .name("modular-monolith-otlp-exporter")
                .start(this::exportLoop);
    }

    @Override
    public void export(TraceContext.RecordedSpan span) {
        if (tracesUri == null || !running.get()) {
            return;
        }
        queue.offer(span);
    }

    private void exportLoop() {
        List<TraceContext.RecordedSpan> batch = new ArrayList<>(64);
        while (running.get()) {
            try {
                TraceContext.RecordedSpan first = queue.poll(250, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.add(first);
                queue.drainTo(batch, 63);
                sendBatch(batch);
                batch.clear();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ex) {
                batch.clear();
                LOG.debug("OTLP HTTP trace export batch skipped: {}", ex.getMessage());
            }
        }
    }

    private void sendBatch(List<TraceContext.RecordedSpan> spans) throws Exception {
        List<Map<String, Object>> otlpSpans = new ArrayList<>(spans.size());
        for (TraceContext.RecordedSpan s : spans) {
            Map<String, Object> spanObj = new LinkedHashMap<>();
            spanObj.put("traceId", s.traceId());
            spanObj.put("spanId", s.spanId());
            if (s.parentSpanId() != null && !s.parentSpanId().isBlank()) {
                spanObj.put("parentSpanId", s.parentSpanId());
            }
            spanObj.put("name", s.name());
            spanObj.put("kind", s.kind().otlpValue());
            spanObj.put("startTimeUnixNano", Long.toString(s.startTimeUnixNano()));
            spanObj.put("endTimeUnixNano", Long.toString(s.endTimeUnixNano()));

            List<Map<String, Object>> attrs = new ArrayList<>();
            for (Map.Entry<String, String> entry : s.attributes().entrySet()) {
                attrs.add(stringAttribute(entry.getKey(), entry.getValue()));
            }
            spanObj.put("attributes", attrs);

            Map<String, Object> status = new LinkedHashMap<>();
            status.put("code", s.isError() ? 2 : 1);
            if (s.isError() && s.errorMessage() != null) {
                status.put("message", s.errorMessage());
            }
            spanObj.put("status", status);
            otlpSpans.add(spanObj);
        }

        Map<String, Object> scopeSpan = Map.of(
                "scope", Map.of("name", "ModularMonolith.Java.Tracing", "version", "1.0.0"),
                "spans", otlpSpans);

        Map<String, Object> resourceSpan = Map.of(
                "resource", Map.of("attributes", List.of(
                        stringAttribute("service.name", serviceName),
                        stringAttribute("telemetry.sdk.language", "java"),
                        stringAttribute("process.runtime.name", "Java 21"))),
                "scopeSpans", List.of(scopeSpan));

        String json = objectMapper.writeValueAsString(Map.of("resourceSpans", List.of(resourceSpan)));

        HttpRequest request = HttpRequest.newBuilder(tracesUri)
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        httpClient.send(request, HttpResponse.BodyHandlers.discarding());
    }

    private static Map<String, Object> stringAttribute(String key, String value) {
        return Map.of("key", key, "value", Map.of("stringValue", value != null ? value : ""));
    }

    @Override
    public synchronized void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (exporterThread != null) {
            exporterThread.interrupt();
            exporterThread = null;
        }
    }
}
