---
name: observe-telemetry
description: Query live traces, logs and metrics from the local Grafana stack to debug a request, a stuck event or latency.
---

# Query local telemetry

`docker compose up -d` starts Grafana on `http://localhost:${GRAFANA_PORT:-3001}` with no login. If the Grafana MCP server from `.mcp.json` is connected, use its tools. Otherwise query through Grafana's proxy.

The API reports as `ModularMonolith.Api` here, and as `<project>.Api` in a project made with the CLI. The gateway is `ModularMonolith.Gateway`. A trace continues through the outbox and the bus into the consumer, so one trace shows a whole order.

```sh
G=http://localhost:3001/api/datasources/proxy/uid
curl -sG "$G/tempo/api/search" --data-urlencode 'q={status=error || duration>250ms}' --data-urlencode limit=10
curl -s  "$G/tempo/api/traces/<trace-id>"
curl -sG "$G/loki/loki/api/v1/query_range" --data-urlencode 'query={service_name=~".+[.]Api"}' --data-urlencode limit=50
curl -sG "$G/prometheus/api/v1/query" --data-urlencode 'query=up'
```

`curl -s http://localhost:5000/api/system/architecture` shows the running modules, their schemas and every event subscription.
