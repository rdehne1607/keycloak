#!/usr/bin/env bash
set -eu
here=$(dirname "$0")
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
repo="${HOME}/.m2/repository/org/keycloak"
classpath=$(find "$repo" -name '*-26.8.3.jar' | paste -sd:)
javac --release 21 -proc:none -cp "$classpath" -d "$out" "$here/BulkGroups.java"
mkdir -p "$out/META-INF/services"
echo au.com.thedehnes.keycloak.BulkGroups > "$out/META-INF/services/org.keycloak.events.EventListenerProviderFactory"
jar --create --file "$1" -C "$out" .
