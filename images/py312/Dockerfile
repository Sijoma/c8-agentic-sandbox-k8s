# Sandbox images, from the repository root:
#   docker build -f images/py312/Dockerfile -t <registry>/sandbox-py312:<tag> .                    sandboxd and Python 3.12
#   docker build -f images/py312/Dockerfile --target data -t <registry>/sandbox-py312-data:<tag> .  plus pandas,
#     matplotlib and openpyxl, for agent tasks on business data
# The data image is a stage of the same build, so it always builds on the sandbox image of the same commit.

# The Go build runs on the build machine and cross-compiles for the target platform.
FROM --platform=$BUILDPLATFORM golang:1.27-bookworm AS build
ARG TARGETOS TARGETARCH
WORKDIR /src
COPY sandboxd/ ./
RUN CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH go build -trimpath -ldflags='-s -w' -o /out/sandboxd ./cmd/sandboxd

FROM python:3.12-slim-bookworm AS sandbox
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

# The data sandbox: the sandbox plus the common data tools. Pinned, without a cache; matplotlib writes its cache to the
# workspace (HOME) at run time.
FROM sandbox AS data
USER root
RUN pip install --no-cache-dir pandas==2.3.3 matplotlib==3.10.7 openpyxl==3.1.5 \
 && python -c "import pandas, matplotlib, openpyxl"
ENV MPLBACKEND=Agg
USER 1000:1000

# The default target: the plain sandbox.
FROM sandbox
