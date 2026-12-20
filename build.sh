#!/usr/bin/env bash
# Build the four-provider Keycloak distribution in an isolated context.
set -euo pipefail
cd "$(dirname "$0")"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/providers"
scim=6514623fa4a143dcdf8d9b8af9e7bf581c7b3fc2
git init -q "$work/scim"
git -C "$work/scim" fetch --depth=1 https://github.com/TerminSolutions/keycloak-scim-outbound.git "$scim"
git -C "$work/scim" checkout --detach -q FETCH_HEAD
test "$(git -C "$work/scim" rev-parse HEAD)" = "$scim"
mvn -f "$work/scim/pom.xml" -B -ntp -Dkeycloak.version=26.8.3 clean package
cp "$work/scim/target/keycloak-scim-outbound-1.2.0.jar" "$work/providers/"
download() {
    curl --fail --silent --show-error --location --proto '=https' --retry 3 "$1" -o "$work/providers/$2"
    printf '%s  %s\n' "$3" "$work/providers/$2" | sha256sum --check -
}
download https://github.com/privacyidea/keycloak-provider/releases/download/v1.8.0/PrivacyIDEA-Keycloak-Provider-1.8.0.jar \
    keycloak-provider.jar a825dac9bfecab6021f36eaf5482b1c7f429e8e319b9d40f63491795b7382ba6
download https://github.com/sventorben/keycloak-home-idp-discovery/releases/download/v26.2.2/keycloak-home-idp-discovery.jar \
    keycloak-home-idp-discovery.jar c7f762ff5739443bf9d0862821b6b86328ef3cc02f5131ba93a65662215e4151
bash bulk/build.sh "$work/providers/homelab-bulk-groups.jar"
image=${1:-homelab-keycloak:26.8.3-2}
docker build -f Dockerfile -t "$image" "$work/providers"
./test.sh "$image"
