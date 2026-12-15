# Camunda's plain connectors runtime, without the out-of-the-box connectors, with only the Substrate sandbox connector.
# Next to a Camunda cluster's own connectors runtime it works only the sandbox job type, so nothing else of the
# cluster changes. Build from the repository root after `mvn -f connector package`:
#   docker build -f images/connectors-sandbox/Dockerfile -t <registry>/connectors-sandbox:<tag> .
# Keep the base tag equal to the connector SDK version in connector/pom.xml and to images/connectors-bundle.
FROM camunda/connectors:8.10.11
COPY connector/target/substrate-sandbox-connector-0.1.0-SNAPSHOT-runtime.jar /opt/custom/substrate-sandbox-connector.jar
