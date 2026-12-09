# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](http://keepachangelog.com/en/1.0.1/)
and this project adheres to [Semantic Versioning](http://semver.org/spec/v2.0.0.html).

## [2.1.0] - 2026-12-09

- Add `source.http.headers` (`SOURCE_HTTP_HEADERS`) to send extra headers, such as
  an API key, with HTTP source requests (#133).
- Read ACLs from several named sources with `sources` (`KSM_SOURCES`) and apply
  their union. A source that fails fails the whole cycle, so its ACLs are never
  deleted. `SOURCE_CLASS` keeps working unchanged (#101).
- Add `ExecSourceAcl` to read the policy from a program's standard output. The
  program runs without a shell, without KSM's credential variables, under a
  timeout and an output limit; a nonzero exit fails the cycle (#125).
- Run KSM under tini in the Docker image. It forwards signals to Java and reaps
  the processes the exec source kills, so `--init` is no longer needed.
- Rebuild the Docker image on the `eclipse-temurin:25-jre-noble` index of
  2026-12-02, whose `ca-certificates` no longer trusts the emSign roots, and
  upgrade `ca-certificates` at build time (#138).
- Remove eMudhra's emSign Root CA - G1 from the image's Java truststore. Java
  does not use Ubuntu's store, and the JRE still trusted this root.
- Update `google-auth-library-oauth2-http` to 1.59.0, which brings Guava 33.7.2
  (CVE-2026-102554). The Docker image also upgrades glibc, OpenSSL, expat, zstd
  and util-linux to their Ubuntu security releases at build time.

## [2.0.0] - 2026-10-12

- Rewrite KSM in Java 25 using only the public Kafka Admin API. Remove direct
  ZooKeeper access and broker/Scala runtime dependencies.
- Preserve built-in CSV/YAML sources, console/Slack notifications, Kafka client
  properties and execution modes. The Java extension SPI replaces the Scala SPI.
- Reject malformed or unavailable sources before reconciliation. Fix conditional
  fetch caching, file changes, URL encoding, request deadlines and resource cleanup.
- Correct YAML Produce to grant only topic permissions. Make CSV/YAML exports
  round-trip safely; unsupported YAML representations fail before output.
- Add a real dry-run, nonzero failure exit codes and a continuous loop that
  recovers from source/Kafka failures without overlapping cycles.
- Qualify exact Kafka releases with real brokers, authentication, authorization,
  client operations, failure injection and executable distribution tests.

See [migration](docs/migration.md) for intentional changes, including the removed
ZooKeeper configuration and custom extension migration. See [testing](docs/testing.md)
for the supported-version matrix and reproducible qualification commands.

## [1.1.0-SNAPSHOT]

- TODO

## [1.0.1] - 06/02/2022

- Fixed log4j dependency
- Added Google IAM

## [0.11.0] - 31/06/2021

- Renamed packages to `io.conduktor`
- Prepared release to sonatype and Maven
- Renamed `ksm.extract` config to `ksm.extract.enable` (breaking change)

## [0.10.2] - 12/05/2021

- Removed gRPC
- Implemented support for additional parsers (#74)
- Implemented YAML parser (#74)
- Added config to control how often notifications on ACL Source refreshes are sent
- Fixed (#87) by ensuring that content from S3 buckets is read from the stream completely before the bucket is closed
- Fixed (#88) S3SourceAcl from BufferedReader bug

## [0.9] - 08/07/2020

- Upgrade to Kafka 2.5.0
- Added Bitbucket Cloud as an ACL source
- Added Branch parameter for Bitbucket Server ACL Source
- Added GitLab as an ACL source
- Massive refactor to better handle refresh and parsing exceptions

## [0.8] - 10/01/2020

- Added possibility to run AclSynchronizer just once and then stop KSM (Issue #56)
- Updated to Kafka 2.3.1

## [0.7] - 24/07/2019

- Kafka 2.1.1
- No-zookeeper ACL managing via admin client
- Scala 2.12.8, sbt 1.2.8
- Fix fox basic auth (Issue #51)

## [0.6] - 28/01/2019

- Added Bitbucket Server as an ACL source
- Added sample ACL rules for a schema registry user
- Important stability fixes in case of source refresh issue

## [0.5] - 12/12/2018

- New custom delimiter option for CsvAclParser
- Refactoring to allow new AclParser formats

## [0.4] - 09/09/2018

- Added S3 Acl Source (#27)
- Upgraded to Kafka 2.0
- New format to ACLs that allows Patterns (like prefixes)
- Upgrades to Docker Compose file
- Improvements to Docker Compose file
- Using OpenJDK-8 slim as the base image for Docker releases

## [0.3] - 13/06/2018

- Added gRPC endpoint to perform API calls on KSM (the goal is to build a UI on top of KSM)
- Feature flag for gRPC server (off by default)
- Added gRPC reflection service
- updated to `1.1.0-kafka1.1.0-nosr`
- Added gRPC gateway service (REST)
- Fixed a nasty stability issue (#20).
- using ScalaFMT instead of Scalariform
- Added Read-Only mode (enabled by default) to make KSM more safe for new users (setting is `KSM_READONLY` and should be explicitly set to `false` for production)
- Renamed a few environment variables in KSM (breaking)
- `NoAclSource` is now the default AclSource (to be used with `KSM_READONLY=true`)
- Artifacts are now deployed to Sonatype / Maven Central

## [0.2] - 05/05/2018

- Kafka 1.1.0
- Updated Embedded Kafka to v1.1.0-kafka1.1.0 (test dependency)

## [0.1] - 08/03/2018

- Kafka 1.0.1
- Initial Release
- Travis CI automation
- Docker Hub release
- Parsers: CsvAclParser
- Source: GitHub & File
- Notification: Console & Slack
- Extract ACLs from Kafka.
- Tests including with Kafka running
- GitHub Enterprise Support
- GitHub Authentication Support
- Slack Notification Support
