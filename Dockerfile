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
ENV VSE_DATA=/data VSE_PORT=9400 JAVA_OPTS="-XX:MaxRAMPercentage=75"
EXPOSE 9400
VOLUME /data
HEALTHCHECK --interval=10s --timeout=3s CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/9400"]
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /opt/vse/vse.jar"]
