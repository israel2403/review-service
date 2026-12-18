# Review service

Specialist-only JSON:API for contribution review, per-take verdicts, correction requests and daily goals. A transactional PostgreSQL read model follows recording-service's internal event feed. Take audio is served by recording-service.

Run `./gradlew test` with Docker available for the PostgreSQL Testcontainers tests. Run `./gradlew bootJar` to build `build/libs/review-service.jar`, then `docker build -t review-service:dev .` for the container image.

Set `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, and `SPRING_DATASOURCE_PASSWORD` for PostgreSQL. Flyway uses the `review_service` schema. Set `RECORDING_FEED_TOKEN` to the shared token configured for recording-service. `RECORDING_FEED_URL` and `IDENTITY_JWKS_URI` default to the staging cluster services. The default poll interval is two seconds (`review.feed.poll-interval`) and the goal time zone is `America/Mexico_City` (`review.time-zone`).

## Verdict events

Reviews write verdicts, correction requests, and result changes to
`review_service.outbox` in the same transaction as the review. Set
`REVIEW_KAFKA_PUBLISH_ENABLED=true` to publish to Kafka. This is independent of
`REVIEW_SOURCE`. The publisher uses the same bootstrap servers, SCRAM
credentials, and PEM CA as the consumer. Its defaults are
`review.kafka.publish-topic=review.verdicts`, `review.kafka.batch-size=100`,
and `review.kafka.publish-interval=2s`. The consumer keeps its own topic and
poll interval.

`TakeVerdictGiven` and `CorrectionRequested` describe successful writes to
individual takes. `ReviewClosed` is emitted when all takes have verdicts,
once per contribution and final result. A later correction can change a
completed result to `CORRECTION_REQUESTED` and emit that result once.
Kafka records use the contribution ID as their key. Consumers should deduplicate
by `eventId` because a publish can be retried after broker acknowledgment.

On the first start of this version, Flyway V3 backfills historical take verdicts,
closed review results and current correction requests for active contributions.
Corrections for deleted contributions are skipped. V3 preserves any outbox
events already written by V2, including published events. The relay sends the
backfill through the normal `review.verdicts` envelope. Its verdict and closure
payloads use the fields and UTC instant format expected by corpus-service.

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

## Contributor assignments

With `REVIEW_SOURCE=kafka`, the review consumer group subscribes to both
`recording.contributions` and `REVIEW_ASSIGNMENTS_TOPIC` (default
`admin.assignments`). The compacted assignment topic carries the contributor
UUID as key and a versioned `ContributorAssignmentChanged` event. Flyway V4
creates the assignments projection. Each contributor's newer assignment
version replaces its older version, including an explicit null specialist
when unassigned. Replays and older versions cannot restore a stale assignment.

`REVIEW_ASSIGNMENTS_ENFORCED` (property `review.assignments.enforced`) defaults
to false so the projection can catch up before enabling enforcement. When
true, specialist directory and review-item list queries include only the
calling specialist's assigned contributors, before filtering and paging.
Unknown items return 404; existing items assigned elsewhere or unassigned
return a JSON:API 403 `FORBIDDEN` for detail, verdict and correction requests.
Denied mutations do not change review state or append outbox events.
The review-stats endpoint retains its existing behavior.
