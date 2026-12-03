FROM golang:1.24-alpine AS build
WORKDIR /src

COPY runtimes/go/go.mod runtimes/go/go.sum* ./runtimes/go/
WORKDIR /src/runtimes/go
RUN go mod download

COPY runtimes/go/ ./
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/orbit-api ./cmd/orbit-api

FROM alpine:3.21 AS final
RUN apk --no-cache add ca-certificates tzdata \
    && adduser -D -u 10001 orbit
WORKDIR /app
COPY --from=build /out/orbit-api /app/orbit-api
USER orbit
EXPOSE 8080
ENTRYPOINT ["/app/orbit-api"]
