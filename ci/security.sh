#!/bin/sh
# source: secrets in the repository and HIGH/CRITICAL advisories Trivy can read from the sources.
# image:  HIGH/CRITICAL vulnerabilities in the built image (OS packages and the jar's libraries).
set -eu
mkdir -p build/ci-reports
case "${1:-}" in
    source)
        .ci-tools/trivy fs --no-progress --scanners secret,vuln --severity HIGH,CRITICAL \
            --exit-code 1 --skip-dirs .git --skip-dirs .ci-tools --skip-dirs build --skip-dirs .gradle \
            --format json --output build/ci-reports/source.json .
        ;;
    image)
        : "${IMAGE_REF:?Set IMAGE_REF}"
        trap 'rm -f ci-image.tar' EXIT HUP INT TERM
        docker save --output ci-image.tar "$IMAGE_REF"
        .ci-tools/trivy image --no-progress --input ci-image.tar --scanners vuln \
            --severity HIGH,CRITICAL --ignore-unfixed --exit-code 1 \
            --format json --output build/ci-reports/image.json
        ;;
    *) echo 'Usage: ci/security.sh source|image' >&2; exit 2 ;;
esac
