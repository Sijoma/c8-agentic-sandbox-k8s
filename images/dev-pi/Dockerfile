# Sandbox image dev-pi: py312-data plus git, search tools, Node.js, Go, and the pi coding agent harness.
# Build from the repository root:
#   docker build -f images/dev-pi/Dockerfile --build-arg BASE=<sandbox-py312-data image> .
ARG BASE=ghcr.io/sijoma/c8-agentic-sandbox-k8s/sandbox-py312-data:main
FROM ${BASE}

ARG TARGETARCH
ARG NODE_MAJOR=22
ARG GO_VERSION=1.24.2
ARG PI_VERSION=latest

USER root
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
 && rm -rf /var/lib/apt/lists/*

ENV PATH="/usr/local/go/bin:/usr/local/bin:${PATH}"
ENV GOPATH="/workspace/.go"
ENV GOCACHE="/workspace/.cache/go-build"
ENV PI_CODING_AGENT_DIR="/workspace/.pi"

COPY images/dev-pi/run-pi-turn /usr/local/bin/run-pi-turn
COPY images/dev-pi/export-pr-tree.py /usr/local/bin/export-pr-tree
RUN chmod 0755 /usr/local/bin/run-pi-turn /usr/local/bin/export-pr-tree \
 && pi --version \
 && git --version \
 && go version \
 && rg --version

USER 1000:1000
