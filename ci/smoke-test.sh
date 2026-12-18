#!/bin/sh
# Starts the built image against a throwaway PostgreSQL: health must be UP and the API must refuse
# an anonymous request.
# Kafka is required, so it points at a port where nothing listens (the client keeps retrying);
# the integration tests cover the real consumer.
set -eu
: "${IMAGE_REF:?Set IMAGE_REF}"
curl_image=curlimages/curl:8.17.0@sha256:935d9100e9ba842cdb060de42472c7ca90cfe9a7c96e4dacb55e79e560b3ff40
run_id="review-smoke-${BUILD_NUMBER:-local}-$$"
db="$run_id-db"
app="$run_id-app"
password=$(cat /proc/sys/kernel/random/uuid)
mkdir -p build/ci-reports
cleanup() {
    docker logs "$app" >build/ci-reports/smoke-application.log 2>&1 || true
    docker rm -fv "$app" "$db" >/dev/null 2>&1 || true
    docker network rm "$run_id" >/dev/null 2>&1 || true
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' HUP TERM
docker network create "$run_id" >/dev/null
docker run -d --name "$db" --network "$run_id" --network-alias postgres \
    -e POSTGRES_DB=review -e POSTGRES_USER=review -e POSTGRES_PASSWORD="$password" \
    postgres:17-alpine >/dev/null
attempt=0
until docker exec "$db" pg_isready -U review -d review >/dev/null 2>&1; do
    attempt=$((attempt + 1))
    [ "$attempt" -lt 60 ] || { echo 'PostgreSQL did not become ready' >&2; exit 1; }
    sleep 2
done
docker run -d --name "$app" --network "$run_id" --network-alias app \
    --read-only --tmpfs /tmp:rw,nosuid,size=128m --cap-drop ALL \
    --security-opt no-new-privileges:true \
    -e SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/review \
    -e SPRING_DATASOURCE_USERNAME=review -e SPRING_DATASOURCE_PASSWORD="$password" \
    -e REVIEW_KAFKA_BOOTSTRAP=postgres:9093 -e REVIEW_KAFKA_USERNAME=smoke -e REVIEW_KAFKA_PASSWORD="$password" \
    -e REVIEW_KAFKA_CA_PATH=/etc/ssl/certs/ca-certificates.crt \
    -e IDENTITY_JWKS_URI=http://app:8080/no-jwks \
    "$IMAGE_REF" >/dev/null
docker run --rm --network "$run_id" "$curl_image" \
    --fail --silent --show-error --retry 60 --retry-all-errors --retry-delay 2 \
    --retry-max-time 180 http://app:8080/actuator/health/readiness \
    >build/ci-reports/smoke-health.json
grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' build/ci-reports/smoke-health.json
status=$(docker run --rm --network "$run_id" "$curl_image" \
    --silent --output /dev/null --write-out '%{http_code}' \
    -H 'Accept: application/vnd.api+json' http://app:8080/api/v1/review-items)
[ "$status" = 401 ] || { echo "Expected HTTP 401, received $status" >&2; exit 1; }
