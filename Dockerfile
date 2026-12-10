FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
RUN mkdir -p src/main/java/com/senati/streamflix src/main/resources/static
COPY *.java src/main/java/com/senati/streamflix/
COPY index.html manifest.json sw.js icon-*.png src/main/resources/static/
RUN mvn clean package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70"
EXPOSE 10000
CMD java -jar app.jar --server.port=${PORT:-10000}
