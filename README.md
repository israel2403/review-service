# Review service

Specialist-only JSON:API for contribution review, per-take verdicts, correction requests and daily goals. A transactional PostgreSQL read model follows recording-service's internal event feed. Take audio is served by recording-service.

Run `./gradlew test` with Docker available for the PostgreSQL Testcontainers tests. Run `./gradlew bootJar` to build `build/libs/review-service.jar`, then `docker build -t review-service:dev .` for the container image.

Set `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, and `SPRING_DATASOURCE_PASSWORD` for PostgreSQL. Flyway uses the `review_service` schema. Set `RECORDING_FEED_TOKEN` to the shared token configured for recording-service. `RECORDING_FEED_URL` and `IDENTITY_JWKS_URI` default to the staging cluster services. The default poll interval is two seconds (`review.feed.poll-interval`) and the goal time zone is `America/Mexico_City` (`review.time-zone`).

## Structured logs

Console logs use ECS JSON. Set `LOG_ENVIRONMENT` to the deployment environment
and use `LOG_FORMAT=` (an empty value) for plain text locally. Requests echo a
validated or generated `X-Request-Id`. Search for the same value in the
`request.id` log field. Request-completion messages include only the response
status. API error identifiers and documents retain their existing format.
Recording feed calls forward the ID of the request that started the poll.
When a scheduled poll starts independently, it generates its own ID.

When phase 3 event producers and consumers are wired for correlation, the
producer will carry the originating ID in the Kafka record header
`request-id`. The consumer will validate it, set `request.id` while processing
and clear it afterward. This phase changes HTTP correlation only.
