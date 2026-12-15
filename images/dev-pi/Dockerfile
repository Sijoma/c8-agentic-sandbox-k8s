# Sandbox image dev-pi: self-contained coding sandbox with sandboxd, Python 3.12 + data libs,
# git, search tools, Node.js, Go, and the pi coding agent harness.
# Build from the repository root:
#   docker build -f images/dev-pi/Dockerfile -t <registry>/sandbox-dev-pi:<tag> .

FROM --platform=$BUILDPLATFORM golang:1.27-bookworm AS build
ARG TARGETOS TARGETARCH
WORKDIR /src
COPY sandboxd/ ./
RUN CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH go build -trimpath -ldflags='-s -w' -o /out/sandboxd ./cmd/sandboxd

FROM python:3.12-slim-bookworm
ARG TARGETARCH
ARG NODE_MAJOR=22
ARG GO_VERSION=1.24.2
ARG PI_VERSION=latest

# tini runs as PID 1 and reaps orphaned processes, which sandboxd does not do.
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      ca-certificates \
      curl \
      diffutils \
      fd-find \
      git \
      gnupg \
      jq \
      patch \
      ripgrep \
      tini \
      tree \
 && ln -sf /usr/bin/fdfind /usr/local/bin/fd \
 && mkdir -p /etc/apt/keyrings \
 && curl -fsSL https://deb.nodesource.com/gpgkey/nodesource-repo.gpg.key \
      | gpg --dearmor -o /etc/apt/keyrings/nodesource.gpg \
 && echo "deb [signed-by=/etc/apt/keyrings/nodesource.gpg] https://deb.nodesource.com/node_${NODE_MAJOR}.x nodistro main" \
      > /etc/apt/sources.list.d/nodesource.list \
 && apt-get update \
 && apt-get install -y --no-install-recommends nodejs \
 && npm install -g "@mariozechner/pi-coding-agent@${PI_VERSION}" \
 && npm cache clean --force \
 && curl -fsSL "https://go.dev/dl/go${GO_VERSION}.linux-${TARGETARCH}.tar.gz" \
      | tar -C /usr/local -xz \
 && pip install --no-cache-dir pandas==2.3.3 matplotlib==3.10.7 openpyxl==3.1.5 pytest==8.3.5 pyyaml==6.0.2 \
 && rm -rf /var/lib/apt/lists/* \
 && groupadd --gid 1000 sandbox \
 && useradd --uid 1000 --gid 1000 --home-dir /workspace --no-create-home --shell /bin/sh sandbox \
 && mkdir -p /workspace \
 && chown 1000:1000 /workspace

COPY --from=build /out/sandboxd /usr/local/bin/sandboxd
COPY images/dev-pi/run-pi-turn /usr/local/bin/run-pi-turn
COPY images/dev-pi/export-pr-tree.py /usr/local/bin/export-pr-tree

ENV HOME=/workspace
ENV MPLBACKEND=Agg
ENV PATH="/usr/local/go/bin:/usr/local/bin:${PATH}"
ENV GOPATH="/workspace/.go"
ENV GOCACHE="/workspace/.cache/go-build"
ENV PI_CODING_AGENT_DIR="/workspace/.pi"

RUN chmod 0755 /usr/local/bin/run-pi-turn /usr/local/bin/export-pr-tree \
 && pi --version \
 && git --version \
 && go version \
 && rg --version \
 && python -c "import pandas, matplotlib, openpyxl, pytest, yaml"

WORKDIR /workspace
USER 1000:1000
EXPOSE 80
ENTRYPOINT ["/usr/bin/tini", "--", "/usr/local/bin/sandboxd"]
CMD ["--listen=:80", "--workspace=/workspace"]
