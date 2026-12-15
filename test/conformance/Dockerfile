# Conformance runner image: the connector classes, the conformance driver and their dependencies.
# Built by hack/m2-conformance after `mvn test-compile dependency:copy-dependencies -DincludeScope=test`.
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY connector/target/dependency/ dependency/
COPY connector/target/classes/ classes/
COPY connector/target/test-classes/ test-classes/
USER 65532:65532
ENTRYPOINT ["java", "-cp", "classes:test-classes:dependency/*", \
  "io.camunda.connector.sandbox.substrate.conformance.ConformanceMain"]
