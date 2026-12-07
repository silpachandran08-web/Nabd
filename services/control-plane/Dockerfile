# PLT-061: the Control Plane image. Build context is this directory (docker build -f Dockerfile .), so nothing of Core can enter it.
# Tests are not run here: the control-plane workflow runs them, then packages the jar once (mvn -f pom.xml package).
ARG JAVA_RUNTIME=gcr.io/distroless/java21-debian12:nonroot@sha256:7e37784d94dccbf5ccb195c73b295f5ad00cd266512dfbac12eb9c3c28f8077d

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70 AS layers
WORKDIR /build
COPY target/control-plane-0.1.0.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --destination extracted

FROM ${JAVA_RUNTIME}
WORKDIR /app
COPY --from=layers /build/extracted/dependencies/ ./
COPY --from=layers /build/extracted/spring-boot-loader/ ./
COPY --from=layers /build/extracted/snapshot-dependencies/ ./
COPY --from=layers /build/extracted/application/ ./
USER 10001:10001
# 8080 public (/healthz only in phase 1); 8081 metrics and health, never routed by the ingress.
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
