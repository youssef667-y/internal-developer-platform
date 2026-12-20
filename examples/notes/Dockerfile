# The notes example, a tenant image. Build the jar first:
#   ..\..\warmup\gradlew.bat -p . bootJar
#   docker build -t notes .
FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S app && adduser -S -G app -u 10001 app
WORKDIR /app
COPY build/libs/notes.jar notes.jar
USER 10001
EXPOSE 8080
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-jar", "/app/notes.jar"]
