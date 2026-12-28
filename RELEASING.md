# Releasing

`.github/workflows/release.yml` builds a release from its version tag and publishes it as
`com.trustedrouter:trusted-router` in our Maven repository, https://maven.trustedrouter.com.

## Where the repository lives

- The branch `maven-repository` holds the files, in the usual Maven layout. A ruleset forbids deleting
  the branch and rewriting its history.
- GitHub Pages serves the folder `com` of the branch, plus the front page `maven-repository/index.html`.
  `.github/workflows/maven-site.yml` deploys them. The Pages source is "GitHub Actions", and the
  environment `github-pages` accepts `main` and tags `v*`.
- The DNS record is `maven.trustedrouter.com`, a CNAME to `lore-hex.github.io`, in `infra/` of
  Lore-Hex/quill-router.

It needs no account, password or signing key. GitHub's build attestations record that the release workflow
made the jars, their descriptions and the list of versions; the README shows the check. For a release that
was started by hand, the attestation names the commit of `main` that ran the workflow, and the log names
the tag that was built.

## Release procedure

1. Update together: `TrustedRouter.VERSION`, `CHANGELOG.md`, the install lines and the download and
   attestation commands in the README, the default `VERSION_NAME`, and the version in
   `scripts/extract_examples.py`, `scripts/consumer_check.py` and `scripts/consumer_mutation_check.py`.
2. Run `./gradlew clean check javadoc generatePomFileForMavenPublication`.
3. Inspect the generated POM and release diff.
4. Create and push an annotated tag such as `v0.5.2` from a green `main` commit.
5. Confirm that the release workflow succeeds. It compares every public jar with the published one.
6. Resolve `com.trustedrouter:trusted-router:<version>` from clean Java and Android samples before
   announcing the release.

A published version never changes. `scripts/add_release.py` stops a release that would touch the files of
an older one, and `scripts/unchanged_files.sh` stops every release and deployment if a commit on the
branch ever changed or removed one. A deployment also needs every version to be complete, and the list of
versions and every jar and description to have the release workflow's attestation. Nothing else on the
branch reaches the site.

If the site did not deploy, use "Re-run failed jobs" on the workflow run, or fix the cause on `main` and
run the workflow "Maven site" from there. That workflow makes no release page, so add it with
`gh release create <tag> --verify-tag --generate-notes`.

If a tag from v0.5.1 on was never published, run the workflow "Release" by hand from `main` with that tag.

## Maven Central

We do not publish there. Since October 2026 its [terms](https://central.sonatype.org/publish/producer-terms/)
count an SDK for a paid service as commercial use, which needs a paid plan. The build is still set up for
it: `./gradlew publishAndReleaseToMavenCentral` works once a verified namespace, a publishing token and
a signing key exist.
