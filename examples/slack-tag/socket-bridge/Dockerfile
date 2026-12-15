FROM --platform=$BUILDPLATFORM golang:1.24-bookworm AS build
ARG TARGETOS TARGETARCH
WORKDIR /src
COPY examples/slack-tag/socket-bridge/go.mod examples/slack-tag/socket-bridge/go.sum ./
RUN go mod download
COPY examples/slack-tag/socket-bridge/*.go ./
RUN CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH go build -trimpath -ldflags='-s -w' -o /out/socket-bridge .

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/socket-bridge /socket-bridge
ENTRYPOINT ["/socket-bridge"]
