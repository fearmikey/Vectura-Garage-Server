#!/bin/sh
# Copies the server version from build.gradle.kts into the Home Assistant add-on's config.yaml.
set -eu
cd "$(dirname "$0")/../.."
version=$(sed -n 's/^version = "\(.*\)"$/\1/p' build.gradle.kts)
[ -n "$version" ] || { echo "no version in build.gradle.kts" >&2; exit 1; }
sed -i "s/^version: .*/version: \"$version\"/" packaging/homeassistant/garage-server/config.yaml
echo "Home Assistant add-on version: $version"
