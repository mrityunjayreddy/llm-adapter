# =====================
# Build stage (Java 25)
# =====================
FROM maven:3.9-eclipse-temurin-25 AS builder

WORKDIR /app
COPY . .

RUN mvn clean package -DskipTests

# =====================
# Run stage (Java 25)
# =====================
FROM eclipse-temurin:25-jdk

WORKDIR /app

COPY --from=builder /app/target/*.jar app.jar

ENTRYPOINT ["java", "-jar", "app.jar"]