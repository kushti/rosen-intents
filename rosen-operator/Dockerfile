FROM gradle:8.10.2-jdk17 AS build
WORKDIR /workspace
COPY . .
RUN ./gradlew :rosen-operator:installDist --no-daemon

FROM eclipse-temurin:17-jre
WORKDIR /opt/rosen-operator
COPY --from=build /workspace/rosen-operator/build/install/rosen-operator /opt/rosen-operator
USER 10001
EXPOSE 9090
ENTRYPOINT ["/opt/rosen-operator/bin/rosen-operator"]
