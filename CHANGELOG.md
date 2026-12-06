# Changelog

All notable changes to Garage Server are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
[Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- Proof of concept: read-only web dashboard for Garage backups (vehicles, service history with
  attachments, fuel log with economy chart, charging log, expiration dates, CSV export).
- Backups in by built-in WebDAV target (app passwords), watched folder and manual upload;
  validation, snapshot history with rollback.
- First-start setup link, Argon2id passwords, signed session cookies, CSRF protection, login
  rate limiting, strict security headers, no outbound connections.
- Docker image (non-root, read-only root filesystem) and sample docker-compose.yml.
- Branded, colorful UI matching the Garage app (logo, indigo/cyan/violet theme, light and
  dark mode, mobile layout): dashboard with totals and upcoming dates, vehicle pages with
  tabs, service search and category filters, year grouping, color-coded dates, onboarding steps.
- Show/hide (eye) button on the sign-in and setup password fields.
- All of the app's vehicle tabs: schedule, expenses, specs, parts, mods, documents, recalls,
  notes and trips; tabs hidden in the app stay hidden.
- Readable fuel economy chart: gridlines and dates, trend line, hover details, unusual
  fill-ups marked and left out of best/average/worst.
- Upload progress bar for manual backups (bytes sent, then "checking and importing"); the form still works without JavaScript.
