FROM node:24.16.0-bookworm-slim@sha256:2c87ef9bd3c6a3bd4b472b4bec2ce9d16354b0c574f736c476489d09f560a203 AS frontend-deps
WORKDIR /workspace/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-fund --no-audit

FROM frontend-deps AS frontend-check
COPY frontend/*.config.* frontend/tsconfig.json frontend/.prettierignore frontend/index.html ./
COPY frontend/src ./src
COPY frontend/e2e ./e2e
CMD ["npm", "run", "verify"]

FROM frontend-check AS frontend-build
RUN npm run build

FROM maven:3.9.11-eclipse-temurin-21@sha256:6fdc855a6ed81d288ca7ca37ac6ff5e9308b612485c0801d70b25a858c83d237 AS backend-deps
WORKDIR /workspace/backend
ENV MAVEN_OPTS="-Dmaven.repo.local=/maven-repository"
COPY backend/pom.xml ./
RUN mvn -B -ntp dependency:go-offline
RUN mvn -B -ntp dependency:resolve

FROM backend-deps AS backend-check
COPY backend/src ./src
CMD ["mvn", "-B", "-ntp", "test"]

FROM backend-deps AS backend-build
COPY backend/src/main ./src/main
COPY --from=frontend-build /workspace/frontend/dist/ ./src/main/resources/static/
RUN mvn -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21.0.11_10-jre-jammy@sha256:8208b3a3733529f42c4b565bfcbf16d914eb628f3ead8488b6b4d6363fcbe7cf AS app
WORKDIR /app
COPY --from=backend-build /workspace/backend/target/service-requests.jar ./
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "service-requests.jar"]

FROM mcr.microsoft.com/playwright:v1.58.2-noble@sha256:6446946a1d9fd62d9ae501312a2d76a43ee688542b21622056a372959b65d63d AS e2e
WORKDIR /workspace/frontend
COPY --from=frontend-deps /workspace/frontend/node_modules ./node_modules
COPY frontend/package.json frontend/playwright.config.ts ./
COPY frontend/e2e ./e2e
CMD ["npm", "run", "e2e"]
