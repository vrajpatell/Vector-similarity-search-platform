# syntax=docker/dockerfile:1
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q -DskipTests package

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 vse && mkdir -p /data && chown vse /data
USER vse
COPY --from=build /src/target/vse.jar /opt/vse/vse.jar
# Listening on all interfaces requires a security choice: mount a keys file and set
# VSE_API_KEYS_FILE, or set VSE_SECURITY=read-only (or open, deliberately). See docs/SECURITY.md.
ENV VSE_DATA=/data VSE_PORT=9400 VSE_HOST=0.0.0.0 JAVA_OPTS="-XX:MaxRAMPercentage=75"
EXPOSE 9400
VOLUME /data
# Liveness: the process answers HTTP. Orchestrators should route traffic on /_health/ready.
HEALTHCHECK --interval=10s --timeout=3s --start-period=60s CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/9400 && printf 'GET /_health/live HTTP/1.0\\r\\n\\r\\n' >&3 && head -1 <&3 | grep -q ' 200 '"]
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /opt/vse/vse.jar"]
