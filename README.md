# Review service

Specialist-only JSON:API for contribution review, per-take verdicts, correction requests and daily goals. A transactional PostgreSQL read model follows recording-service's internal event feed. Take audio is served by recording-service.

Run `./gradlew test` with Docker available for the PostgreSQL Testcontainers tests. Run `./gradlew bootJar` to build `build/libs/review-service.jar`, then `docker build -t review-service:dev .` for the container image.

Set `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, and `SPRING_DATASOURCE_PASSWORD` for PostgreSQL. Flyway uses the `review_service` schema. Set `RECORDING_FEED_TOKEN` to the shared token configured for recording-service. `RECORDING_FEED_URL` and `IDENTITY_JWKS_URI` default to the staging cluster services. The default poll interval is two seconds (`review.feed.poll-interval`) and the goal time zone is `America/Mexico_City` (`review.time-zone`).
