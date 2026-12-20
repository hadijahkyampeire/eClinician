# Build the jar.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
# Dependencies first, in their own layer, so a source-only change does not download
# the whole of Maven Central again.
COPY pom.xml .
RUN mvn -B -ntp dependency:go-offline
COPY src ./src
RUN mvn -B -ntp clean package -DskipTests

# Run it. Listens on 8080 unless PORT says otherwise.
FROM eclipse-temurin:21-jre
WORKDIR /app
# The API needs no privileges, so it does not run as root inside the container.
RUN groupadd --system app && useradd --system --gid app --no-create-home app
COPY --from=build /app/target/*.jar app.jar
USER app
EXPOSE 8080

# The container is capped at 768MB (deploy/docker-compose.yml). The JVM would otherwise
# cap the heap at 25% of that and spend its time in GC, so give it most of the container.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+UseSerialGC -Xss512k"

# exec, so java replaces the shell as PID 1 and receives the SIGTERM docker sends on a
# deploy: Spring then shuts down gracefully instead of being killed ten seconds later.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
