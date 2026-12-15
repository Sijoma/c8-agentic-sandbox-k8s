# The Substrate installer: ate-setup and kubectl-ate of the pinned Substrate release, its manifests, and this
# repository's install (deploy/gke/install.sh), run as a Job inside the cluster (deploy/gke/installer-job.yaml), so a
# platform that provisions clusters can install Substrate without a workstation. Build from the repository root:
#   docker build -f images/substrate-installer/Dockerfile --build-arg IMAGES_TAG=sha-<commit> -t <ref> .
# IMAGES_TAG is the tag of this repository's other images the install deploys (sandbox, controller); CI passes the
# tag of the same commit, so an installer always installs the images it was built with.

# Keep these equal to deploy/substrate.env.
ARG SUBSTRATE_REPOSITORY=https://github.com/agent-substrate/substrate.git
ARG SUBSTRATE_COMMIT=20778a6dbb01f13024642851bb592bf67c9fec05
ARG GO_IMAGE=golang:1.27.4-bookworm

FROM ${GO_IMAGE} AS substrate
ARG SUBSTRATE_REPOSITORY
ARG SUBSTRATE_COMMIT
RUN git init -q /src && cd /src && git remote add origin "${SUBSTRATE_REPOSITORY}" \
  && git fetch -q --depth 1 origin "${SUBSTRATE_COMMIT}" && git checkout -q FETCH_HEAD
WORKDIR /src
# The repository vendors its modules: no download at build time.
RUN CGO_ENABLED=0 go build -mod=vendor -trimpath -o /out/ate-setup ./cmd/ate-setup \
  && CGO_ENABLED=0 go build -mod=vendor -trimpath -o /out/kubectl-ate ./cmd/kubectl-ate
# ate-setup runs from the repository root (it looks for go.mod) and reads manifests/; the sources and vendored modules
# are not needed at run time.
RUN mkdir /tree && tar --exclude=./vendor --exclude=./.git --exclude=./site --exclude=./benchmarking -cf - . \
  | tar -xf - -C /tree

FROM debian:bookworm-slim
ARG TARGETARCH
ARG KUBECTL_VERSION=v1.36.0
ARG IMAGES_TAG=main
RUN apt-get update && apt-get install -y --no-install-recommends bash ca-certificates curl gettext-base jq \
  && rm -rf /var/lib/apt/lists/* \
  && curl -fsSL "https://dl.k8s.io/release/${KUBECTL_VERSION}/bin/linux/${TARGETARCH}/kubectl" -o /usr/local/bin/kubectl \
  && chmod 0755 /usr/local/bin/kubectl
COPY --from=substrate /out/ /usr/local/bin/
COPY --from=substrate /tree /opt/substrate
COPY deploy/substrate.env /opt/c8/deploy/substrate.env
COPY deploy/gke/ /opt/c8/deploy/gke/
COPY deploy/kind/controller.yaml /opt/c8/deploy/kind/controller.yaml
COPY deploy/templates/py312-v1.yaml /opt/c8/deploy/templates/py312-v1.yaml
COPY hack/lib/kind.sh /opt/c8/hack/lib/kind.sh
ENV IMAGES_TAG=${IMAGES_TAG} HOME=/tmp
USER 65532:65532
ENTRYPOINT ["/bin/sh", "-c", "exec /opt/c8/deploy/gke/install.sh --in-cluster --substrate-root /opt/substrate --repo-root /opt/c8 --images-tag \"${IMAGES_TAG}\""]
