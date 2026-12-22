FROM golang:1.27.4-alpine AS builder

WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download

COPY cmd ./cmd
COPY internal ./internal
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath -o /simulation-client ./cmd/simulation-client

FROM alpine:3.25.1

RUN addgroup -g 1001 -S simulation && adduser -S -u 1001 -G simulation simulation

COPY --from=builder /simulation-client /simulation-client

USER simulation
# /healthz and /metrics, while "run" is active.
EXPOSE 3001

ENTRYPOINT ["/simulation-client"]
CMD ["run"]
