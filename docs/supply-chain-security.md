# Supply-chain security

This repo publishes signed artifacts — `@biltorg/*` npm packages and a
GPG-signed Java/Android library on Maven Central. Because a compromised
dependency would ship to every consumer, Socket scans our dependencies at
three points, and the publish pipelines fail closed on blocking alerts.

> [!NOTE]
> The gates below describe the target state. Each one lands with its own pull
> request — `socket.yml` trigger paths (#207), the npm gate (#208), the Maven
> gate (#209) and the CVE bumps it depends on (#210); the hardened alert
> policy is applied via a Socket repository label scoped to this repo. Until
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
`gptDidYouMean`, `bidi`, `invisibleChars`, `zeroWidth`,
`homoglyphs`, `highEntropyStrings`, `urlStrings`, plus CVE alerts
(`cve`, `criticalCVE`).

**Monitor/warn alerts** (reported, non-blocking): `gptAnomaly`,
`networkAccess`, `shellAccess`, `filesystemAccess`, `envVars`, `usesEval`,
`dynamicRequire`, `hasNativeCode`.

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
   resolution comment — see the accepted-risk record below for the format
   used for the existing baseline exceptions.
3. Exceptions are per-repo and revisited when the advisory is fixed upstream;
   they are not a bypass for newly introduced risky dependencies.

Never work around a failing gate (removing a scan step, downgrading a
manifest check) — that is a security-sensitive change and needs explicit
platform-security approval.

## Accepted-risk exceptions (baseline, 2026-12-01)

The first full-repo Socket scan surfaced CVE alerts whose advisories then
had **no fixed upstream release** — bumping the version would clear nothing.
These were reviewed and accepted as `tolerable_risk` alert resolutions
scoped to this repository, each with the rationale below. They are
suppressed only here, and each must be re-checked when upstream ships a
fixing release. Entries whose fixed versions have since landed move to
[Resolved baseline exceptions](#resolved-baseline-exceptions).

| Package | Flagged versions | Advisory | Why tolerable |
|---|---|---|---|
| jackson-databind (maven) | 2.18.2, 2.18.3 | GHSA-j3rv, GHSA-rmj7, GHSA-3pjw + 2025 disputed batch | Polymorphic-validator bypasses; unfixed even in 2.20.1 |
| jackson-core (maven) | 2.18.2, 2.18.3 | GHSA-72hv, GHSA-7hhh, GHSA-p6pp, GHSA-r7wm | Parser DoS class; same unfixed upstream batch |
| guava (maven) | 32.0.1, 33.4.0 | GHSA-xxph | Deserialization gadget; the SDK never deserializes attacker-controlled Java-serialized data; disputed upstream |
| netty-codec (maven) | 4.1.93, 4.1.110 | GHSA-3p8m, GHSA-558v, GHSA-mj4r | Decoder DoS; netty is transitive only — the repo constructs no netty engines; unfixed in 4.1.128 |
| netty-codec-http (maven) | 4.1.93, 4.1.110 | GHSA-38f8, GHSA-pwqr + smuggling variants | Request smuggling needs a hostile upstream server; the SDK's server runs Javalin, not netty HTTP; unfixed in 4.1.128 |
| netty-codec-http2 (maven) | 4.1.93, 4.1.110 | GHSA-563q, GHSA-prj3 | HTTP/2 reset DoS; transitive only; unfixed in 4.1.128 |
| netty-handler (maven) | 4.1.93, 4.1.110 | GHSA-3qp7, GHSA-c4c3, GHSA-c653, GHSA-4g8c, GHSA-x4gw | TLS/SNI issues; the repo builds no netty SslContext/SslHandler/SSLEngine |
| bcprov-jdk18on (maven) | 1.80.2 | GHSA-9pwp, GHSA-qp49 | Cert name-constraints bypass + ASN.1 nesting DoS; still flagged on 1.83 |
| bcpg-jdk18on (maven) | 1.80 | GHSA-cj8j | Uncontrolled resource consumption; unfixed on 1.83 |

### Resolved baseline exceptions

| Package | Former flagged version | Advisory | Resolution |
|---|---|---|---|
| activesupport (gem) | 8.1.2.1 | GHSA-2w9f, GHSA-8474 | Fixed upstream; upgraded to 8.1.4.1 in #223 |
| rubyzip (gem) | 2.4.1 | GHSA-47m2 | Fixed upstream; upgraded to 3.7.1 in #223 |

**Re-check rule:** when Socket flags that an advisory above gained a fixed
upstream release (or a routine dependency bump clears it), remove the
tolerable-risk resolution and upgrade instead. The npm CVEs found in the
same baseline (vite, ws, cross-spawn) were fixed in #210, not excepted.

### Addendum — 2026-12-02 (Maven gate tuning)

Two follow-up decisions, again scoped to this repository only:

- **`gptAnomaly` demoted error → warn.** Socket's AI anomaly check is broad
  and fires on legitimate packages often enough to block the Maven publish
  gate, so this repo's policy records it as a warning rather than a block.
  Every other malware-relevant alert type stays blocking.
- **3 `gptSecurity` findings accepted as `tolerable_risk`:** unreachable
  deserialization / class-loading sinks in transitive-only dependencies —
  netty-codec 4.1.110 and 4.1.93, and jakarta.activation-api 1.2.1. None of
  these code paths is reachable from SDK usage.
- Two further netty-handler resolutions cover an alert-type quirk: Socket
  flips `cve` ↔ `criticalCVE` for the same advisory between scans, so both
  variants are resolved per artifact (4.1.110 and 4.1.93).

These follow the same re-check rule as the baseline table above.

## Reporting a vulnerability

See [SECURITY.md](../SECURITY.md).
