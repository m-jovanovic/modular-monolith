FROM golang:1.27-alpine AS build
WORKDIR /src

COPY runtimes/go/go.mod runtimes/go/go.sum* ./runtimes/go/
WORKDIR /src/runtimes/go
RUN go mod download

COPY runtimes/go/ ./
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/modular-monolith-api ./cmd/modular-monolith-api

FROM alpine:3.25 AS final
RUN apk --no-cache add ca-certificates tzdata \
    && adduser -D -u 10001 modular_monolith
WORKDIR /app
COPY --from=build /out/modular-monolith-api /app/modular-monolith-api
# Go collects garbage whenever the heap doubles, and this heap is so small that it doubles many times a second.
# Letting it grow fivefold spends about 100 MB more under full load and gives that CPU time back to requests.
# Set GOMEMLIMIT as well when the container has a tight memory limit.
ENV GOGC=400
USER modular_monolith
EXPOSE 8080
ENTRYPOINT ["/app/modular-monolith-api"]
