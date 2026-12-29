# Home Assistant add-on

The repository root holds `repository.yaml`, so the repo URL itself is the add-on repository users add
in Home Assistant. The Supervisor finds the add-on in `garage-server/` here.

- `config.yaml`: add-on metadata, port 8080, options (`base_url`, `admin_username`, `admin_password`, `secure_cookies`), cold backups.
- `Dockerfile` + `run.sh`: built by Home Assistant on install. `FROM ghcr.io/fearmikey/garage-server:<version>`
  (the Supervisor passes the add-on version as `BUILD_VERSION`), then a start script that chowns the
  Supervisor-created `/data` to 10001:10001, maps the options to `GARAGE_BASE_URL`,
  `GARAGE_ADMIN_USER`, `GARAGE_ADMIN_PASSWORD` and `GARAGE_SECURE_COOKIES`, and drops to 10001 with `setpriv`. The plain image can't be used directly:
  it runs as 10001 and the add-on `/data` folder belongs to root.
- `DOCS.md` (Documentation tab), `README.md` (store page), `translations/en.yaml`, `icon.png`, `logo.png`.

No Ingress yet: the add-on is opened on its own port with the server's own login.

## Releasing

The add-on version must equal the server version, since it selects the image tag:

1. In the release PR, bump `version` in `build.gradle.kts` and run
   `packaging/homeassistant/set-version.sh` (copies it into `config.yaml`). The **Home Assistant
   add-on** workflow fails when the two differ, and on a `v*` tag when they differ from the tag.
2. Push the `v*` tag right after merging. Home Assistant offers the update as soon as `config.yaml`
   changes on `main`, and the install fails until CI has pushed the image for that tag.

## Checks

`.github/workflows/homeassistant.yml` lints the add-on with
[frenck/action-addon-linter](https://github.com/frenck/action-addon-linter), then builds the server
image and the add-on from it and runs it the way the Supervisor does: a root-owned `/data` with an
`options.json`, checking that it gets healthy, runs as 10001, owns its files, prints the setup link
with the configured base URL, and starts again after a restart. It is not tested on a real Home
Assistant Supervisor in CI.
