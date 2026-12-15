# Publish the images on ghcr.io from CI

Status: accepted, 2026-12-13

The sandbox, controller, installer and conformance images are built by `.github/workflows/images.yaml` and
published on `main` to `ghcr.io/sijoma/c8-agentic-sandbox-k8s/`. The image packages are public, so clusters pull them
without a secret. CI builds amd64 for GKE and arm64 for kind on Apple
silicon. Substrate accepts an actor template image only pinned by digest, so the install resolves the tag to a digest
(`deploy/gke/install.sh`).

The two connectors runtime images are built on Camunda's images and keep Camunda's license terms, so CI builds them to
test the Dockerfiles and does not publish them; users build them, as the kind scripts do.
