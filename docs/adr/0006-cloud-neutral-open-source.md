# Cloud-neutral, and open source with Agent Substrate

Status: accepted, 2026-12-14

The sandbox for the Camunda AI Agent is built cloud-neutral: Agent Substrate on any Kubernetes cluster that serves the
pod-certificate APIs (GA from Kubernetes 1.37), with S3-compatible object storage, PostgreSQL and Kubernetes Secrets.
Nothing depends on one cloud's services. Managed code interpreters, such as AWS AgentCore, tie the feature to one
provider; the sandbox protocol lets them sit behind the same AI Agent, but this project does not build on them.

The connector, `sandboxd`, the controller, the install and the demos are open source (Apache 2.0), next to Agent
Substrate. GKE is where the managed-cluster runs happened; it is evidence, not a requirement.
