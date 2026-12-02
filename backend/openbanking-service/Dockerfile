FROM golang:1.27.4-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . ./
RUN CGO_ENABLED=0 go build -trimpath -o /openbanking-service ./cmd/openbanking

FROM alpine:3.24.4
RUN apk add --no-cache ca-certificates
COPY --from=build /openbanking-service /usr/local/bin/openbanking-service
USER 65532:65532
EXPOSE 8097 9097
ENTRYPOINT ["/usr/local/bin/openbanking-service"]
