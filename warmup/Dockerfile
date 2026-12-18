# The control plane's image, for ECS Fargate (infra/modules/control-plane).
#   docker build -t mini-paas-control-plane warmup
# Tests run in CI before this; the image build only compiles.

FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
# Build files first, so dependency downloads are cached until they change.
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
COPY domain/build.gradle domain/
COPY provider/build.gradle provider/
COPY reconciler/build.gradle reconciler/
COPY api/build.gradle api/
RUN ./gradlew --no-daemon --quiet :api:dependencies > /dev/null
COPY domain/src/main domain/src/main
COPY provider/src/main provider/src/main
COPY reconciler/src/main reconciler/src/main
COPY api/src/main api/src/main
RUN ./gradlew --no-daemon --quiet :api:bootJar \
 && java -Djarmode=tools -jar api/build/libs/api-0.0.1-SNAPSHOT.jar extract --layers --launcher --destination /extracted

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S app && adduser -S -G app -u 10001 app
WORKDIR /app
# Spring Boot layers, least to most often changed.
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
# The root filesystem is read-only on ECS, so /tmp (Tomcat's work directory) is a task volume.
# Fargate creates such a volume owned by root with mode 0755 unless the image declares the path a
# VOLUME, in which case it takes the image's ownership and mode: writable by everyone, sticky.
RUN chmod 1777 /tmp
VOLUME ["/tmp"]
USER 10001
# 8080: the API. 9090: actuator (MANAGEMENT_SERVER_PORT=9090 on AWS), never behind the load balancer.
EXPOSE 8080 9090
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
