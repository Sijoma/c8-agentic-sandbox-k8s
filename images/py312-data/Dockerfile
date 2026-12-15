# Sandbox image py312-data: the py312 sandbox (images/py312) plus the common data tools, for agent tasks on business
# data (docs/demo/). Build from the repository root:
#   docker build -f images/py312-data/Dockerfile --build-arg BASE=<sandbox-py312 image> .
ARG BASE=ghcr.io/sijoma/c8-agentic-sandbox-k8s/sandbox-py312:main
FROM ${BASE}
USER root
# Pinned, without a cache; matplotlib writes its cache to the workspace (HOME) at run time.
RUN pip install --no-cache-dir pandas==2.3.3 matplotlib==3.10.7 openpyxl==3.1.5 \
 && python -c "import pandas, matplotlib, openpyxl"
ENV MPLBACKEND=Agg
USER 1000:1000
