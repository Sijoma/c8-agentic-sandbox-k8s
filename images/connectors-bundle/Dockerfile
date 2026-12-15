# Camunda connectors runtime with the Substrate sandbox connector added. The bundle loads every jar in /opt/custom
# (start.sh sets -Dloader.path=/opt/custom/). Build from the repository root after `mvn -f connector package`:
#   docker build -f images/connectors-bundle/Dockerfile -t <registry>/c8-connectors-substrate:<tag> .
# Keep the base tag equal to the connector SDK version in connector/pom.xml.
FROM camunda/connectors-bundle:8.10.11
COPY connector/target/substrate-sandbox-connector-0.1.0-SNAPSHOT-runtime.jar /opt/custom/substrate-sandbox-connector.jar
