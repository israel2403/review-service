#!/bin/sh
# JDK 21 (the Gradle toolchain), Trivy, and the shared library at the commit in ci/nahuatl-shared.ref.
set -eu
mkdir -p .ci-tools build/ci-reports
extract() {
    image=$1 source=$2 destination=$3
    container=$(docker create "$image")
    trap 'docker rm -f "$container" >/dev/null 2>&1 || true' EXIT HUP INT TERM
    docker cp "$container:$source" "$destination"
    docker rm "$container" >/dev/null
    trap - EXIT HUP INT TERM
}
if [ ! -x .ci-tools/jdk/bin/java ]; then
    extract eclipse-temurin:21-jdk-noble@sha256:a14f6874e06bff96fbb3eba067a30fdb3581cf6ec59e1666b0e32b8635242138 /opt/java/openjdk .ci-tools/jdk
fi
if [ ! -x .ci-tools/trivy ]; then
    extract aquasec/trivy:0.77.0@sha256:6c905f47039ccead7e05e9c452b9a880e02d5a410d7eb6b70fa71fd9f7f54a36 /usr/local/bin/trivy .ci-tools/trivy
fi
ref=$(cat ci/nahuatl-shared.ref)
printf '%s\n' "$ref" | grep -Eq '^[0-9a-f]{40}$'
rm -rf .ci-tools/nahuatl-shared
git init -q .ci-tools/nahuatl-shared
git -C .ci-tools/nahuatl-shared fetch -q --depth 1 https://github.com/israel2403/nahuatl-shared.git "$ref"
git -C .ci-tools/nahuatl-shared checkout -q FETCH_HEAD
test "$(git -C .ci-tools/nahuatl-shared rev-parse HEAD)" = "$ref"
.ci-tools/jdk/bin/java -version
.ci-tools/trivy --version
