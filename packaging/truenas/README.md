# TrueNAS catalog app (draft)

`garage-server/` is a draft of the app for the TrueNAS apps catalog, community train
(<https://github.com/truenas/apps>). It mirrors `ix-dev/community/<app>/` in that repo and follows
its [CONTRIBUTIONS.md](https://github.com/truenas/apps/blob/master/CONTRIBUTIONS.md). It was modeled
on the community app `kept` (single container, any non-root user, read-only root filesystem).

It is not used by anything in this repo. At release it is copied into a truenas/apps fork and
submitted there. Release tracker: issue #13.

## What it sets up

- One container, `ghcr.io/fearmikey/garage-server`, running as the chosen user (default `568:568`,
  the TrueNAS `apps` user), read-only root filesystem, `tmpfs` on `/tmp`, health check on
  `/healthz`.
- A permissions init container (library default) that gives `/data` to that user when it is empty.
- Questions: time zone, base URL, secure cookies, backups to keep, max upload size, additional env
  vars, user/group, web port (default `30655`, free in the catalog when this was drafted),
  data storage (ixVolume or host path), an optional read-only import folder at `/import`
  (host path; its permissions are never changed), additional storage, labels, resources.
- `GARAGE_PORT` and `GARAGE_DATA_DIR` are set by the template, not left to the image defaults, as
  the catalog guidelines ask. **Keep env var names and storage paths stable**: renaming one later
  needs a migration script in the catalog app.

## Submitting it (at release)

1. Make this repo public and set the GHCR package to public; tag `v1.0.0` and check that
   `docker pull ghcr.io/fearmikey/garage-server:1.0.0` works without logging in.
2. Open an issue or draft PR on truenas/apps to claim the app.
3. In a fork of truenas/apps:

   ```sh
   cp -r <Garage-Server>/packaging/truenas/garage-server ix-dev/community/
   ./.github/scripts/port_validation.py          # the default port must still be free
   ./.github/scripts/ci.py --app garage-server --train community --test-file basic-values.yaml --wait=true
   ./.github/scripts/ci.py --app garage-server --train community --test-file import-values.yaml
   ```

   `ci.py` fills in `capabilities`, `lib_version_hash` and `item.yaml`. `import-values.yaml`
   needs `/opt/tests/mnt/garage-server/import` to exist (`sudo mkdir -p` it first).
4. Before opening the PR, update:
   - `app.yaml`: `app_version` and `ix_values.yaml` `tag` to the released version (optionally
     pinned with `@sha256:...` like other apps), `date_added`, `lib_version` to the newest
     `library/2.x.x` in truenas/apps (re-run `ci.py` after changing it), `version` stays `1.0.0`.
   - `ix_values.yaml`: the `container_utils_image` tag to what current apps use.
   - Icon and 2-3 screenshots: attach them to the PR; the reviewer uploads them to the TrueNAS CDN
     and gives the URLs to put in `icon` and `screenshots` (the current ones are placeholders).
5. Open the PR with their app-addition template.

After the merge their bot bumps `app_version` on each new SemVer tag.

## Testing here

`.github/workflows/truenas-catalog.yml` builds the image, runs it as `568:568` with a read-only
root filesystem, then copies `garage-server/` into a truenas/apps checkout and runs `ci.py` on each
test values file (render plus a real `docker compose up --wait`, with the locally built image).
