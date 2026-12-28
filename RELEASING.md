# Releasing

`.github/workflows/release.yml` builds a release from its version tag and publishes it as
`com.trustedrouter:trusted-router` in our Maven repository, https://maven.trustedrouter.com.

## Where the repository lives

- The branch `maven-repository` holds the files, in the usual Maven layout. A ruleset forbids deleting
  the branch and rewriting its history.
- GitHub Pages serves the branch, plus the front page `maven-repository/index.html` from `main`. The
  Pages source is "GitHub Actions", and the environment `github-pages` accepts `main` and tags `v*`.
- The DNS record is `maven.trustedrouter.com`, a CNAME to `lore-hex.github.io`, in `infra/` of
  Lore-Hex/quill-router.

It needs no account, password or signing key. The workflow records where each file was built with
GitHub's build attestations, which `gh attestation verify` checks.

## Release procedure

1. Update `TrustedRouter.VERSION`, `CHANGELOG.md`, README dependency examples, and the default
   `VERSION_NAME` together.
2. Run `./gradlew clean check javadoc generatePomFileForMavenPublication`.
3. Inspect the generated POM and release diff.
4. Create and push an annotated tag such as `v0.1.0` from a green `main` commit.
5. Confirm that the release workflow succeeds. Its last step compares the public file with the one
   it built.
6. Resolve `com.trustedrouter:trusted-router:<version>` from clean Java and Android samples before
   announcing the release.

A published version never changes: `scripts/add_release.py` stops a release that would touch the files of
an older one. If the site did not deploy, use "Re-run failed jobs" on the workflow run. To publish an older
tag that was never published, run the workflow by hand with that tag.

## Maven Central

We do not publish there. Since October 2026 its [terms](https://central.sonatype.org/publish/producer-terms/)
count an SDK for a paid service as commercial use, which needs a paid plan. The build is still set up for
it: `./gradlew publishAndReleaseToMavenCentral` works once a verified namespace, a publishing token and
a signing key exist.
