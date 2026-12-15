# Sandbox image py312-v1: sandboxd plus Python 3.12.
# Build from the repository root:
#   docker build -f images/py312/Dockerfile -t <registry>/camunda-sandbox-py312:<tag> .

# The Go build runs on the build machine and cross-compiles for the target platform.
FROM --platform=$BUILDPLATFORM golang:1.27-bookworm AS build
ARG TARGETOS TARGETARCH
WORKDIR /src
COPY sandboxd/ ./
RUN CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH go build -trimpath -ldflags='-s -w' -o /out/sandboxd ./cmd/sandboxd

FROM python:3.12-slim-bookworm
# tini runs as PID 1 and reaps orphaned processes, which sandboxd does not do.
RUN apt-get update \
 && apt-get install -y --no-install-recommends tini \
 && rm -rf /var/lib/apt/lists/* \
 && groupadd --gid 1000 sandbox \
 && useradd --uid 1000 --gid 1000 --home-dir /workspace --no-create-home --shell /bin/sh sandbox \
 && mkdir -p /workspace \
 && chown 1000:1000 /workspace
COPY --from=build /out/sandboxd /usr/local/bin/sandboxd
ENV HOME=/workspace
WORKDIR /workspace
USER 1000:1000
EXPOSE 80
ENTRYPOINT ["/usr/bin/tini", "--", "/usr/local/bin/sandboxd"]
CMD ["--listen=:80", "--workspace=/workspace"]
