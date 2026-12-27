#!/usr/bin/env bash
set -euo pipefail
api=https://central.sonatype.com/api/v1/publisher
token=$(printf '%s:%s' "$RELEASE_CENTRAL_USERNAME" "$RELEASE_CENTRAL_PASSWORD" | base64 -w0)
echo "::add-mask::$token"
curl_args=(--silent --show-error --fail --connect-timeout 15 --max-time 120 --header "Authorization: Bearer $token")
id=$(curl "${curl_args[@]}" --form "bundle=@$RUNNER_TEMP/central-bundle.zip" \
  "$api/upload?publishingType=USER_MANAGED&name=fletch-$VERSION")
[[ "$id" =~ ^[0-9a-fA-F-]{36}$ ]] || { echo 'Unexpected deployment ID from Central'; exit 1; }
echo "Central deployment $id" >> "$GITHUB_STEP_SUMMARY"
deadline=$((SECONDS + 1800))
while (( SECONDS < deadline )); do
  state=$(curl "${curl_args[@]}" --retry 2 --request POST "$api/status?id=$id" | jq -er '.deploymentState')
  case "$state" in
    VALIDATED)
      echo "Review and publish fletch-$VERSION in [Central Portal](https://central.sonatype.com/publishing/deployments)." >> "$GITHUB_STEP_SUMMARY"
      exit 0 ;;
    PENDING|VALIDATING) sleep 15 ;;
    *) echo "Deployment $id entered state $state"; exit 1 ;;
  esac
done
echo "Timed out waiting for Central deployment $id"
exit 1
