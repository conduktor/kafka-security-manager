# Configuration

Defaults and environment mappings are in [reference.conf](../src/main/resources/reference.conf). Typesafe Config loads these defaults, application overrides, an optional `-Dconfig.file=/path/ksm.conf` and JVM system properties. System properties take precedence. Environment mappings are optional substitutions in the defaults; an explicit setting in your configuration file overrides that default mapping.

KSM connects through the Kafka Admin API. Set `ADMIN_CLIENT_BOOTSTRAP_SERVERS` or use:

```hocon
authorizer.admin-client-config {
  "bootstrap.servers" = "broker:9092"
  "security.protocol" = "SASL_SSL"
  "sasl.mechanism" = "SCRAM-SHA-512"
  "sasl.jaas.config" = ${?ADMIN_CLIENT_SASL_JAAS_CONFIG}
  "ssl.truststore.location" = "/config/truststore.p12"
  "ssl.truststore.password" = ${?ADMIN_CLIENT_SSL_TRUSTSTORE_PASSWORD}
  "default.api.timeout.ms" = 15000
  "request.timeout.ms" = 10000
}
```

Quote dotted Kafka property names. Additional public AdminClient properties pass through unchanged. SSL keystore/key/truststore passwords, SASL mechanism, JAAS and security-protocol environment variables retain their `ADMIN_CLIENT_*` names. Kerberos/OAuth or provider-specific handlers can be configured through these properties but are not certified by the local test matrix.

| Setting | Default | Behavior |
| --- | --- | --- |
| `KSM_READONLY` | `true` | Disable synchronization; no source fetch or Kafka connection |
| `KSM_REFRESH_FREQUENCY_MS` | `10000` | Delay after a cycle; zero/negative runs once |
| `KSM_EXTRACT_ENABLE` | `false` | Export observed ACLs |
| `KSM_EXTRACT_FORMAT` | `csv` | `csv`, `yaml` or `yml` |
| `KSM_NUM_FAILED_REFRESHES_BEFORE_NOTIFICATION` | `1` | Consecutive failed cycles before notification; reset after success |
| `KSM_CYCLE_TIMEOUT_MS` | `60000` | Total cycle deadline; exceeding it exits nonzero |
| `ACL_PARSER_CSV_DELIMITER` | `,` | One-character CSV delimiter |
| `SOURCE_CLASS` | `io.conduktor.ksm.source.NoSourceAcl` | NoSource is only useful with synchronization disabled |
| `NOTIFICATION_CLASS` | `io.conduktor.ksm.notification.ConsoleNotification` | Console or Slack |

Use `JAVA_TOOL_OPTIONS=-Dconfig.file=/config/ksm.conf` for JVM options with the ZIP launcher or Docker. The launcher also accepts `-Dproperty=value` arguments, preserving the legacy invocation style. `KSM_DEBUG=true` enables KSM debug counts without enabling Kafka credential/configuration logging.

## Sources

Built-ins retain their `io.conduktor.ksm.source.*` names and environment mappings.

| Class | Prefix | Values |
| --- | --- | --- |
| `FileSourceAcl` | `source.file` | `filename` / `SOURCE_FILE_FILENAME` |
| `HttpSourceAcl` | `source.http` | `url`, `parser`, `method`, `auth.type`; optional `headers` |
| `GitHubSourceAcl` | `source.github` | `user`, `repo`, `filepath`, `branch`, `hostname`; optional `auth.basic` or `auth.token` |
| `GitLabSourceAcl` | `source.gitlab` | `repoid`, `filepath`, `branch`, `hostname`, `accesstoken` |
| `BitbucketServerSourceAcl` | `source.bitbucket-server` | `hostname`, `port`, `protocol`, `project`, `repo`, `filepath`, optional `branch`, `auth.username/password` |
| `BitbucketCloudSourceAcl` | `source.bitbucket-cloud` | `api.url`, `organization`, `repo`, `filepath`, `auth.username/password`; optional `branch`, default master |
| `S3SourceAcl` | `source.s3` | `region`, `bucketname`, `objectkey`; AWS SDK v2 default credential chain |
| `ExecSourceAcl` | `source.exec` | `command` / `SOURCE_EXEC_COMMAND` (JSON array), `parser` / `SOURCE_EXEC_PARSER` (`csv` default, or `yaml`) |

Repository paths and branches are URL-encoded. Redirects are rejected, preventing authentication headers from being forwarded to another destination. ETag/Last-Modified are used when provided; otherwise KSM fetches again and compares ACL sets.

`source.defaults.request.timeout.ms=10000` and `source.defaults.max.bytes=8388608` apply to all sources; override them per source. Maximum configurable source size is 64 MiB. UTF-8 is required. Files are also size-limited.

Publish local policy changes by writing a complete temporary file in the same directory and atomically renaming it over the configured filename. Do not truncate and rewrite the live file: even a syntactically valid partial policy is authoritative. A file mounted individually into a container may remain attached to its old inode after replacement; mount the containing directory when updating files this way.

HTTP authentication supports `NONE` and `googleiam` (also `GOOGLE_IAM`). Google IAM uses `auth.googleiam.target-audience` and optional JSON `service-account-key`; otherwise it uses application default credentials implementing `IdTokenProvider`. The historical `service-account` field does not enable impersonation. Unknown authentication types fail configuration.

`source.http.headers` adds request headers, for example an API key or a bearer token for an endpoint that Google IAM does not cover. Set it as an object in a configuration file, or as a JSON object in `SOURCE_HTTP_HEADERS`:

```sh
SOURCE_HTTP_HEADERS='{"Authorization": "Bearer <token>", "X-Team": "platform"}'
```

KSM rejects invalid or restricted header names, `If-None-Match` and `If-Modified-Since` (it uses them for change detection), and `Authorization` when `auth.type` already provides it. Configuration errors name the header but never print its value.

`ExecSourceAcl` runs a program and reads the policy from its standard output, for a policy kept somewhere KSM has no source for (a database, a directory of files, an internal API) without writing a Java extension:

```sh
SOURCE_CLASS=io.conduktor.ksm.source.ExecSourceAcl
SOURCE_EXEC_COMMAND='["/opt/acls/export", "--env", "prod"]'
```

- KSM starts the program directly with these arguments, never through a shell: no expansion, quoting or `;` is interpreted.
- The program inherits KSM's environment except the variables that carry KSM's own credentials and settings: `ADMIN_CLIENT_*`, `SOURCE_*`, `NOTIFICATION_*`, `KSM_SOURCES`, `JAVA_TOOL_OPTIONS` and `JDK_JAVA_OPTIONS`. Pass its settings under other names. It still runs as the KSM user and can read whatever KSM can read.
- Standard input is closed. Only exit code 0 counts: any other code fails the cycle and nothing is applied. Empty output fails parsing, but output with only a CSV header is an empty policy that removes every ACL.
- The program must finish within `request.timeout.ms` and print at most `max.bytes`. Otherwise, and on shutdown or when the cycle exceeds `KSM_CYCLE_TIMEOUT_MS`, KSM kills it and the processes it started.
- When the program fails, the first 2 KiB of its standard error go to the KSM log, with line breaks folded. Don't print secrets there.
- The program runs at every cycle (`KSM_REFRESH_FREQUENCY_MS`, 10 seconds by default); KSM compares its output with Kafka each time.

The Docker image starts Java as PID 1, and Java does not reap orphaned processes. If the program starts its own child processes, run the container with `docker run --init` (or an equivalent init) so that children KSM kills don't remain as zombies.

S3 uses AWS SDK v2; review credential-provider precedence if multiple credential sources were configured. `source.s3.endpoint` supports a custom endpoint and enables path-style addressing. Provider compatibility beyond the local S3 HTTP contract tests requires separate qualification.

## Several sources

`sources` replaces `SOURCE_CLASS` when ACLs live in more than one place, for example one repository per team. Each entry has a name, a `class` and that source's settings, without the `source.<type>` prefix. Two entries can use the same class:

```hocon
sources {
  platform {
    class = "io.conduktor.ksm.source.GitHubSourceAcl"
    user = "acme"
    repo = "kafka-acls"
    filepath = "platform.csv"
    auth.token = ${?PLATFORM_GITHUB_TOKEN}
  }
  payments {
    class = "io.conduktor.ksm.source.GitHubSourceAcl"
    user = "acme"
    repo = "payments-acls"
    filepath = "acls.yml"
    auth.token = ${?PAYMENTS_GITHUB_TOKEN}
  }
}
```

Without a configuration file, set the same structure as a JSON object in `KSM_SOURCES`. A source's own keys are setting paths there too, so `"auth.token"` sets `auth.token`; keys inside nested objects such as `headers` are kept as written. Setting both `SOURCE_CLASS` and `sources` is a configuration error. Names may contain letters, digits, `-` and `_`.

A named source does not inherit the `SOURCE_*` variables or the example locations of the single-source settings: a forgotten `filename` or `repo` fails at startup instead of reading the example policy. It does get the protocol defaults in `source.named-defaults` (HTTP method, parser and `auth.type`, GitHub and GitLab hostnames and branch, Bitbucket Cloud API URL) and the limits in `source.defaults`.

How sources combine:

- **Union.** KSM applies every ACL listed by at least one source. An ACL listed by two sources stays until both drop it.
- **All or nothing.** If one source can't be read or parsed, the whole cycle fails and nothing is applied. Applying the other sources alone would delete the ACLs of the one that failed. The failure names the source.
- **Unchanged sources.** A source that reports no change since its last validated snapshot keeps its ACLs in the union.
- **No arbitration.** KSM doesn't rank sources or reject overlaps. If one source allows what another denies, both ACLs are applied and Kafka's rule decides: a matching DENY wins over any ALLOW.
- **Trust.** Any source can grant any principal anything. Give each source's write access only to people trusted with the whole cluster.

Sources are read one after another, and `KSM_CYCLE_TIMEOUT_MS` covers all of them.

## Notifications and errors

Slack uses `notification.slack.webhook`, `username`, `icon` and `channel` with their existing environment mappings. `notification.defaults.request.timeout.ms=10000` bounds requests.

Diagnostics go to stderr. Source, parsing and Kafka failures prevent success notifications. Delivery failures do not change the ACL result. Failed requests never become empty desired ACL sets.

On SIGTERM, synchronization stops and the process allows up to seven seconds for resource cleanup. Give the container or service supervisor a longer termination grace period. Custom extensions must keep their own `close()` methods bounded.
