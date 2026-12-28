# 1. Build the jar and split it into layers: dependencies change rarely, classes on every commit.
FROM maven:3.9-eclipse-temurin-21-alpine AS build
WORKDIR /src
COPY pom.xml ./
# Its own layer, so a change in the source does not download the dependencies again.
RUN mvn -B -ntp -q dependency:resolve
COPY src src
RUN mvn -B -ntp -q package -DskipTests \
 && java -Djarmode=tools -jar target/vaultrail.jar extract --layers --launcher --destination /layers

# 2. Run it on a JRE, as a user without privileges.
FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S vaultrail && adduser -S vaultrail -G vaultrail
WORKDIR /app
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/spring-boot-loader/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
USER vaultrail
EXPOSE 8080 9091
HEALTHCHECK --interval=5s --timeout=3s --start-period=60s --retries=5 \
  CMD wget -qO- http://127.0.0.1:9091/actuator/health/readiness || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "org.springframework.boot.loader.launch.JarLauncher"]
