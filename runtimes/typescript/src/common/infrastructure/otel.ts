import type { RecordedSpan, SpanExporter } from "../application/index.js";

const SPAN_KIND_MAP: Readonly<Record<RecordedSpan["kind"], number>> = {
  INTERNAL: 1,
  SERVER: 2,
  CLIENT: 3,
  PRODUCER: 4,
  CONSUMER: 5,
};

const STATUS_CODE_MAP: Readonly<Record<RecordedSpan["statusCode"], number>> = {
  UNSET: 0,
  OK: 1,
  ERROR: 2,
};

export class OtlpHttpSpanExporter implements SpanExporter {
  private readonly tracesUrl: string;
  private readonly serviceName: string;
  private readonly queue: RecordedSpan[] = [];
  private timer: NodeJS.Timeout | null = null;
  private flushing = false;

  public constructor(otlpEndpoint: string, serviceName: string) {
    const trimmed = otlpEndpoint.replace(/\/+$/, "");
    this.tracesUrl = trimmed.endsWith("/v1/traces") ? trimmed : `${trimmed}/v1/traces`;
    this.serviceName = serviceName;
    this.timer = setInterval(() => {
      void this.flush();
    }, 2000);
    this.timer.unref();
  }

  public exportSpan(span: RecordedSpan): void {
    if (this.queue.length >= 2048) {
      this.queue.shift();
    }
    this.queue.push(span);
    if (this.queue.length >= 64) {
      void this.flush();
    }
  }

  public async shutdown(): Promise<void> {
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = null;
    }
    await this.flush();
  }

  private async flush(): Promise<void> {
    if (this.flushing || this.queue.length === 0) {
      return;
    }
    this.flushing = true;
    const batch = this.queue.splice(0, 256);
    try {
      const payload = {
        resourceSpans: [
          {
            resource: {
              attributes: [
                { key: "service.name", value: { stringValue: this.serviceName } },
                { key: "telemetry.sdk.language", value: { stringValue: "nodejs" } },
              ],
            },
            scopeSpans: [
              {
                scope: { name: "ModularMonolith.Telemetry", version: "1.0.0" },
                spans: batch.map((s) => ({
                  traceId: s.traceId,
                  spanId: s.spanId,
                  parentSpanId: s.parentSpanId ?? "",
                  name: s.name,
                  kind: SPAN_KIND_MAP[s.kind],
                  startTimeUnixNano: s.startTimeUnixNano.toString(),
                  endTimeUnixNano: s.endTimeUnixNano.toString(),
                  attributes: Object.entries(s.attributes).map(([k, v]) => ({
                    key: k,
                    value:
                      typeof v === "boolean"
                        ? { boolValue: v }
                        : typeof v === "number"
                          ? Number.isInteger(v)
                            ? { intValue: v.toString() }
                            : { doubleValue: v }
                          : { stringValue: v },
                  })),
                  status: {
                    code: STATUS_CODE_MAP[s.statusCode],
                    message: s.statusMessage ?? "",
                  },
                })),
              },
            ],
          },
        ],
      };

      await fetch(this.tracesUrl, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
        signal: AbortSignal.timeout(2500),
      });
    } catch {
      // Non-fatal: collector may be offline in local dev
    } finally {
      this.flushing = false;
    }
  }
}
