# The sandbox connector's runtime jar alone, for an init container: it copies the jar into /opt/custom of Camunda's own,
# unchanged connectors runtime image (camunda/connectors or camunda/connectors-bundle), which loads every jar there.
# So the runtime needs no image of its own, and this repository publishes nothing built on Camunda's images.
# Build from the repository root after `mvn -f connector package`:
#   docker build -f images/connector-jar/Dockerfile -t <registry>/connector-jar:<tag> .
# Use it as an init container that mounts the runtime's /opt/custom (an emptyDir) at /opt/custom.
FROM busybox:1.37.0
COPY connector/target/substrate-sandbox-connector-0.1.0-SNAPSHOT-runtime.jar /connector/substrate-sandbox-connector.jar
USER 1001:1001
ENTRYPOINT ["cp", "/connector/substrate-sandbox-connector.jar", "/opt/custom/"]
