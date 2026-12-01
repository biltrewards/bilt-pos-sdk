# Supply-chain security

This repo publishes signed artifacts — `@biltorg/*` npm packages and a
GPG-signed Java/Android library on Maven Central. Because a compromised
dependency would ship to every consumer, Socket scans our dependencies at
three points, and the publish pipelines fail closed on blocking alerts.

> [!NOTE]
> The gates below describe the target state. Each one lands with its own pull
> request — `socket.yml` trigger paths (#207), the npm gate (#208), the Maven
> gate (#209) and the CVE bumps it depends on (#210); the hardened alert
> policy is applied via a Socket repository label tracked in PLAT-2762. Until
> those merge, a scan may not run — check the workflow files if unsure.

## What Socket scans

- **Pull requests.** The Socket GitHub app runs a dependency-diff scan on any
  PR that touches a dependency manifest. `socket.yml` limits this to the real
  manifests: `js/pnpm-lock.yaml`, `js/**/package.json`, `**/build.gradle.kts`,
  `gradle/libs.versions.toml`, `schema/package*.json`, `docs/Gemfile.lock`.
  PRs that do not touch any of these manifests are not scanned.
- **PR gate in CI.** `js.yml` also runs `socket scan create` +
  `scan report --report-level error` on each PR's `js/` tree against the
  default-branch baseline and fails the check on block-level alerts. Pushes
  to `main` refresh the baseline. Fork PRs (no secret access) are skipped.
- **Releases.** Both publish pipelines run a Socket scan on the exact
  artifacts being released; the release stops before signing/publishing when
  the scan is unhealthy. See below.

## Publish gates

- **npm (`publish-js.yml` → `scripts/npm-release-scan.sh`).** Inside the
  release job, before `publish-npmjs`, the script downloads each staged
  `@biltorg/*` tarball from Artifact Registry, generates a production-only
  dependency manifest, and runs `socket ci` on it — plus a lifecycle-script
  check (no `preinstall`/`install`/`postinstall`/`prepare`), osv-scanner, and
  `npm audit --audit-level=critical`. A package that fails any check is never
  staged for publish.
- **Maven Central (`publish.yml`).** A `Scan dependencies with Socket` step
  runs between `setup-gradle` and the publish step: `socket manifest gradle`
  emits the resolved Gradle dependency graph, then `socket scan create
  --report` fails the job on block-level alerts — before anything is signed
  or uploaded. Manual runs can pass `scan_only` to exercise just the gate.

Both gates use the `SOCKET_API_KEY_CI` repo secret and fail closed if it is
missing. The Socket CLI is installed pinned to `1.18.1` with a verified
checksum (`scripts/install-socket-cli.sh`).

## What Socket blocks

The repo carries a hardened security policy scoped via a Socket repository
label (it overrides the org default only for this repo).

**Block-level alerts** (fail the check / gate): `installScripts`,
`shellScriptOverride`, `binScriptConfusion`, `obfuscatedRequire`,
`manifestConfusion`, `compromisedSSHKey`, `newAuthor`, `gptSecurity`,
`gptAnomaly`, `gptDidYouMean`, `bidi`, `invisibleChars`, `zeroWidth`,
`homoglyphs`, `highEntropyStrings`, `urlStrings`, plus CVE alerts
(`cve`, `criticalCVE`).

**Monitor/warn alerts** (reported, non-blocking): `networkAccess`,
`shellAccess`, `filesystemAccess`, `envVars`, `usesEval`, `dynamicRequire`,
`hasNativeCode`.

## Dev-only escape hatches in the SDK

The terminal client builders
(`java/.../BiltNexoTerminalClient.java`, `kotlin/.../BiltNexoTerminalClient.kt`)
expose `trustAllCertificates()`, which disables TLS certificate and hostname
verification. It exists for local development against terminals with
self-signed certificates and must never ship in production builds — in
production, trust the terminal's issuer CA and verify its identity instead;
see [Configuring Certificate Validation](certificate-validation-setup.md).

## Requesting an exception

A blocking alert is not always a real problem — e.g. a CVE with no fixed
upstream release that cannot be reached in our usage. To get one waived:

1. Open a Linear ticket in the Platform team (or comment on the PR where the
   check failed) tagging the platform security owner, naming the dependency,
   version, alert type and why the risk is acceptable.
2. If approved, the exception is recorded as a Socket **alert resolution**
   (`tolerable_risk`) anchored to this repository, with the rationale in the
   resolution comment — see PLAT-2761 for the format used for the existing
   baseline exceptions.
3. Exceptions are per-repo and revisited when the advisory is fixed upstream;
   they are not a bypass for newly introduced risky dependencies.

Never work around a failing gate (removing a scan step, downgrading a
manifest check) — that is a security-sensitive change and needs explicit
platform-security approval.

## Reporting a vulnerability

See [SECURITY.md](../SECURITY.md).
