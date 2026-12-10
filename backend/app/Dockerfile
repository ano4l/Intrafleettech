# Build context: the backend folder.  docker build -f app/Dockerfile .
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY codec codec
COPY simulator simulator
COPY app app
RUN mvn -q -pl app -am package -DskipTests

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 ift
USER ift
COPY --from=build /src/app/target/app-*.jar /opt/ift/app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/opt/ift/app.jar"]
