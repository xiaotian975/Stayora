FROM eclipse-temurin:8u512-b09-jre
WORKDIR /app
COPY reserve-service/target/app.jar app.jar
USER 10001
EXPOSE 18083
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65.0", "-jar", "/app/app.jar"]
