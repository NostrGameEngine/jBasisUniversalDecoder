#!/usr/bin/env bash
set -euo pipefail

deployment_id="$1"
release_version="$2"
expected_bundle="org.ngengine.basis-jBasisUniversalDecoder-$release_version-bundle.zip"
api=https://central.sonatype.com/api/v1/publisher
auth="$(printf '%s:%s' "$JRELEASER_MAVENCENTRAL_USERNAME" "$JRELEASER_MAVENCENTRAL_PASSWORD" | base64 | tr -d '\n')"

central_post() {
    printf 'header = "Authorization: Bearer %s"\n' "$auth" |
        curl --config - --silent --show-error --fail-with-body --max-time 60 \
            --request POST --header 'Content-Length: 0' "$@"
}

publish_attempted=false
for (( attempt = 1; attempt <= 60; attempt++ )); do
    if ! response="$(central_post "$api/status?id=$deployment_id")"; then
        printf 'Unable to read deployment %s. Response: %s\n' "$deployment_id" "$response" >&2
        exit 1
    fi
    state="$(jq -er --arg id "$deployment_id" --arg bundle "$expected_bundle" \
        'select(.deploymentId == $id and .deploymentName == $bundle) | .deploymentState' <<< "$response")" || {
        printf 'Deployment %s does not match expected bundle %s.\n' "$deployment_id" "$expected_bundle" >&2
        exit 1
    }
    printf 'Maven Central deployment %s: %s\n' "$deployment_id" "$state"
    case "$state" in
        VALIDATED)
            if ! "$publish_attempted"; then
                publish_attempted=true
                if ! response="$(central_post "$api/deployment/$deployment_id")"; then
                    printf 'Publish request failed for %s. Response: %s\n' "$deployment_id" "$response" >&2
                    exit 1
                fi
            fi
            ;;
        PENDING|VALIDATING|PUBLISHING) ;;
        PUBLISHED) exit 0 ;;
        FAILED)
            jq -c '.errors // {}' <<< "$response" >&2
            exit 1
            ;;
        *) exit 1 ;;
    esac
    sleep 10
done

printf 'Timed out waiting for Maven Central deployment %s.\n' "$deployment_id" >&2
exit 1
