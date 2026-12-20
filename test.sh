#!/usr/bin/env bash
set -euo pipefail
image=${1:-homelab-keycloak:26.8.3-2}
docker run --rm --network none --entrypoint /bin/bash "$image" -ec '
cd /opt/keycloak/providers
for jar in keycloak-home-idp-discovery.jar keycloak-provider.jar keycloak-scim-outbound-1.2.0.jar homelab-bulk-groups.jar; do
    test -s "$jar"
done
test "$(ls -1 ./*.jar | wc -l)" -eq 4
/opt/keycloak/bin/kc.sh --version | grep -F "Keycloak 26.8.3"
'
