FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml ./
COPY gateway/pom.xml gateway/pom.xml
COPY mock-upstream/pom.xml mock-upstream/pom.xml
COPY gateway/src gateway/src
COPY mock-upstream/src mock-upstream/src
ARG MODULE=gateway
RUN --mount=type=cache,target=/root/.m2,sharing=locked mvn -B -ntp -Daether.connector.http.retryHandler.count=5 -Dmaven.wagon.http.retryHandler.count=5 -pl ${MODULE} -am package -Dmaven.test.skip=true

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
ARG MODULE=gateway
COPY --from=build /build/${MODULE}/target/${MODULE}-0.1.0-SNAPSHOT.jar app.jar
USER 10001:10001
EXPOSE 8080 8081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "app.jar"]
