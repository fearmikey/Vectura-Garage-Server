#!/bin/sh
# Points the store packages at a published server release: packaging/set-store-version.sh 1.2.0
# Reads the multi-arch digest from GHCR, so run it after CI has pushed the image for the tag.
# Unraid uses :latest and Home Assistant has its own set-version.sh.
set -eu
cd "$(dirname "$0")"
version=${1:?usage: set-store-version.sh X.Y.Z}
image=fearmikey/garage-server
token=$(curl -fsS "https://ghcr.io/token?scope=repository:$image:pull" | sed 's/.*"token":"\([^"]*\)".*/\1/')
digest=$(curl -fsSI -H "Authorization: Bearer $token" -H "Accept: application/vnd.oci.image.index.v1+json" \
  "https://ghcr.io/v2/$image/manifests/$version" | tr -d '\r' | sed -n 's/^docker-content-digest: //Ip')
case $digest in sha256:*) ;; *) echo "no image index for $version on GHCR" >&2; exit 1 ;; esac

sed -i "/garage-server$/{n;s|tag: .*|tag: \"$version@$digest\"|}" truenas/vectura-garage-server/ix_values.yaml
sed -i "s/^app_version: .*/app_version: $version/" truenas/vectura-garage-server/app.yaml
sed -i "s|image: ghcr.io/$image:.*|image: ghcr.io/$image:$version@$digest|" umbrel/fearmikey-garage-server/docker-compose.yml
sed -i "s/^version: .*/version: \"$version\"/" umbrel/fearmikey-garage-server/umbrel-app.yml
sed -i -e "s|image: ghcr.io/$image:.*|image: ghcr.io/$image:$version|" -e "s/^  version: .*/  version: \"$version\"/" \
  -e "s/^  update_at: .*/  update_at: \"$(date +%F)\"/" casaos/GarageServer/docker-compose.yml
echo "$version@$digest"
