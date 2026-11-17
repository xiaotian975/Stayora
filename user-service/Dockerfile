FROM eclipse-temurin:8u512-b09-jre
WORKDIR /app
COPY user-service/target/app.jar app.jar
USER 10001
EXPOSE 18081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65.0", "-jar", "/app/app.jar"]
