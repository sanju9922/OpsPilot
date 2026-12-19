FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY src ./src
RUN mvn -q -DskipTests package
# Keep Maven/build tools out of the runtime image used by the demo service.
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/demo-commerce-0.1.0.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
