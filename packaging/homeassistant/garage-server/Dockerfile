# Home Assistant builds this on install: the published server image plus a start script that fits
# the add-on's /data folder (created by the Supervisor, owned by root). Home Assistant passes the
# add-on version from config.yaml as BUILD_VERSION, so each add-on version runs the same server release.
ARG BUILD_VERSION
FROM ghcr.io/fearmikey/garage-server:${BUILD_VERSION}

# Start as root only to hand /data to the server's user; run.sh then drops to 10001:10001.
USER root
COPY run.sh /run.sh
ENTRYPOINT ["/bin/sh", "/run.sh"]

LABEL io.hass.type="addon" \
      io.hass.arch="amd64|aarch64"
