package infrastructure

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"time"
)

// ParseW3CTraceParent parses "00-<32hex>-<16hex>-<2hex>" and returns (traceID, spanID, ok).
func ParseW3CTraceParent(tp string) (string, string, bool) {
	parts := strings.Split(strings.TrimSpace(tp), "-")
	if len(parts) != 4 || len(parts[1]) != 32 || len(parts[2]) != 16 {
		return "", "", false
	}
	if _, err := hex.DecodeString(parts[1]); err != nil {
		return "", "", false
	}
	if _, err := hex.DecodeString(parts[2]); err != nil {
		return "", "", false
	}
	// Reject all-zero trace or span IDs per W3C spec.
	if parts[1] == strings.Repeat("0", 32) || parts[2] == strings.Repeat("0", 16) {
		return "", "", false
	}
	return strings.ToLower(parts[1]), strings.ToLower(parts[2]), true
}

func randomHex(byteLen int) string {
	b := make([]byte, byteLen)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// GenerateChildOrRootTraceParent creates a W3C traceparent inheriting traceID if valid, or generating a new root trace.
func GenerateChildOrRootTraceParent(incoming string) (traceID, parentSpanID, spanID, newTraceParent string) {
	if tid, pid, ok := ParseW3CTraceParent(incoming); ok {
		sid := randomHex(8)
		return tid, pid, sid, fmt.Sprintf("00-%s-%s-01", tid, sid)
	}
	tid := randomHex(16)
	sid := randomHex(8)
	return tid, "", sid, fmt.Sprintf("00-%s-%s-01", tid, sid)
}

type otlpSpan struct {
	TraceID           string          `json:"traceId"`
	SpanID            string          `json:"spanId"`
	ParentSpanID      string          `json:"parentSpanId,omitempty"`
	Name              string          `json:"name"`
	Kind              int             `json:"kind"`
	StartTimeUnixNano string          `json:"startTimeUnixNano"`
	EndTimeUnixNano   string          `json:"endTimeUnixNano"`
	Attributes        []otlpKeyValue  `json:"attributes,omitempty"`
	Status            *otlpSpanStatus `json:"status,omitempty"`
}

type otlpSpanStatus struct {
	Code    int    `json:"code"`
	Message string `json:"message,omitempty"`
}

type otlpKeyValue struct {
	Key   string       `json:"key"`
	Value otlpAnyValue `json:"value"`
}

type otlpAnyValue struct {
	StringValue string `json:"stringValue"`
}

type otlpExportPayload struct {
	ResourceSpans []otlpResourceSpan `json:"resourceSpans"`
}

type otlpResourceSpan struct {
	Resource   otlpResource    `json:"resource"`
	ScopeSpans []otlpScopeSpan `json:"scopeSpans"`
}

type otlpResource struct {
	Attributes []otlpKeyValue `json:"attributes"`
}

type otlpScopeSpan struct {
	Scope otlpScope  `json:"scope"`
	Spans []otlpSpan `json:"spans"`
}

type otlpScope struct {
	Name string `json:"name"`
}

// OTLPTracer implements application.SpanRecorder and asynchronously ships spans to OTLP HTTP (/v1/traces).
type OTLPTracer struct {
	serviceName     string
	tracesEndpoint  string
	displayEndpoint string
	ch              chan otlpSpan
	client          *http.Client
}

func NewOTLPTracer(cfg Config) *OTLPTracer {
	displayEndpoint := cfg.OtelHttpEndpoint
	if displayEndpoint == "" {
		displayEndpoint = cfg.OtelEndpoint
	}

	httpBase := cfg.OtelHttpEndpoint
	if httpBase == "" && cfg.OtelEndpoint != "" && !strings.EqualFold(cfg.OtelProtocol, "grpc") {
		httpBase = cfg.OtelEndpoint
	}

	tracesURL := ""
	if httpBase != "" {
		trimmed := strings.TrimRight(httpBase, "/")
		if strings.HasSuffix(trimmed, "/v1/traces") {
			tracesURL = trimmed
		} else {
			tracesURL = trimmed + "/v1/traces"
		}
	}

	t := &OTLPTracer{
		serviceName:     cfg.OtelServiceName,
		tracesEndpoint:  tracesURL,
		displayEndpoint: displayEndpoint,
		ch:              make(chan otlpSpan, 2048),
		client:          &http.Client{Timeout: 3 * time.Second},
	}
	return t
}

func (t *OTLPTracer) Enabled() bool {
	return t.displayEndpoint != ""
}

func (t *OTLPTracer) DisplayEndpoint() *string {
	if t.displayEndpoint == "" {
		return nil
	}
	s := t.displayEndpoint
	return &s
}

func (t *OTLPTracer) Start(ctx context.Context) {
	if t.tracesEndpoint == "" {
		return
	}
	go func() {
		ticker := time.NewTicker(1 * time.Second)
		defer ticker.Stop()

		batch := make([]otlpSpan, 0, 64)
		flush := func() {
			if len(batch) == 0 {
				return
			}
			toSend := make([]otlpSpan, len(batch))
			copy(toSend, batch)
			batch = batch[:0]
			t.exportBatch(toSend)
		}

		for {
			select {
			case <-ctx.Done():
				flush()
				return
			case s := <-t.ch:
				batch = append(batch, s)
				if len(batch) >= 64 {
					flush()
				}
			case <-ticker.C:
				flush()
			}
		}
	}()
}

// RecordSpan records an OTLP span linked to parentTraceParent and returns the child W3C traceparent.
func (t *OTLPTracer) RecordSpan(
	name string,
	kind int,
	parentTraceParent string,
	startUTC, endUTC time.Time,
	attrs map[string]string,
	errMsg string,
) string {
	tid, pid, sid, childTP := GenerateChildOrRootTraceParent(parentTraceParent)
	if t.tracesEndpoint == "" {
		return childTP
	}

	kv := make([]otlpKeyValue, 0, len(attrs))
	for k, v := range attrs {
		kv = append(kv, otlpKeyValue{
			Key:   k,
			Value: otlpAnyValue{StringValue: v},
		})
	}

	var status *otlpSpanStatus
	if errMsg != "" {
		status = &otlpSpanStatus{Code: 2, Message: errMsg}
	} else {
		status = &otlpSpanStatus{Code: 1}
	}

	if endUTC.Before(startUTC) {
		endUTC = startUTC
	}

	span := otlpSpan{
		TraceID:           tid,
		SpanID:            sid,
		ParentSpanID:      pid,
		Name:              name,
		Kind:              kind,
		StartTimeUnixNano: fmt.Sprintf("%d", startUTC.UnixNano()),
		EndTimeUnixNano:   fmt.Sprintf("%d", endUTC.UnixNano()),
		Attributes:        kv,
		Status:            status,
	}

	select {
	case t.ch <- span:
	default:
	}
	return childTP
}

func (t *OTLPTracer) exportBatch(spans []otlpSpan) {
	payload := otlpExportPayload{
		ResourceSpans: []otlpResourceSpan{
			{
				Resource: otlpResource{
					Attributes: []otlpKeyValue{
						{Key: "service.name", Value: otlpAnyValue{StringValue: t.serviceName}},
						{Key: "telemetry.sdk.language", Value: otlpAnyValue{StringValue: "go"}},
					},
				},
				ScopeSpans: []otlpScopeSpan{
					{
						Scope: otlpScope{Name: "ModularMonolith.Go.Telemetry"},
						Spans: spans,
					},
				},
			},
		},
	}

	body, err := json.Marshal(payload)
	if err != nil {
		return
	}

	req, err := http.NewRequest(http.MethodPost, t.tracesEndpoint, bytes.NewReader(body))
	if err != nil {
		return
	}
	req.Header.Set("Content-Type", "application/json")

	resp, err := t.client.Do(req)
	if err == nil && resp != nil {
		_ = resp.Body.Close()
	}
}
