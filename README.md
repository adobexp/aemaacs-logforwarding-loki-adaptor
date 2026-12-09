# AEMaaCS Log Forwarding → Loki Adaptor

A small standalone service that receives logs from **AEM as a Cloud Service Log Forwarding**
(HTTPS destination) and pushes them to **Grafana Loki**.

AEMaaCS can forward its AEM, Apache/Dispatcher and CDN logs to an HTTPS endpoint, but it posts
its own JSON format, which Loki does not accept. This adaptor sits in between: it checks the
shared token, turns each entry into a Loki line with a few low-cardinality labels, batches
them and pushes them to Loki.

```
AEMaaCS (author, publish, preview)
  │  HTTPS POST, JSON array of log entries
  │  X-Log-Forwarding-Token: <secret>          (header name is configurable)
  ▼
Apache reverse proxy  logs.example.com  (TLS, only the adaptor paths, no Basic Auth)
  ▼
aemaacs-loki-adaptor  127.0.0.1:8687  (token check, mapping, queue, batching, retries)
  ▼
Loki  127.0.0.1:3100/loki/api/v1/push
```

## What ends up in Loki

| Label | Value |
|---|---|
| `source` | `aemaacs` |
| `service_name` | `aemaacs` |
| `log` | AEMaaCS log type as Adobe sends it: `aemerror`, `aemrequest`, `aemaccess`, `aemdispatcher`, `httpdaccess`, `httpderror`, `aemcdn` |
| `level` | `ERROR`, `WARN`, `INFO`, `DEBUG` or `TRACE` (see below) |
| `tier` | `author`, `publish`, `golden-publish` or `preview` |
| `env_type` | `dev`, `stage` or `prod` |
| `program_id`, `env_id` | Cloud Manager program and environment ids |
| `host` | Pod name, e.g. `cm-p1-e2-aem-publish-69b5688445-ph6j9` |

`level` and `host` match the labels the in-AEM Loki appender uses, so Grafana colours,
filters and groups forwarded logs the same way. The level comes from, in order:

1. the entry's `level` field. Apache error levels collapse onto the AEM ones: `emerg`, `alert`, `crit` and `error` become `ERROR`; `warn` becomes `WARN`; `notice` and `info` become `INFO`; `debug` becomes `DEBUG`; `trace1` to `trace8` become `TRACE`. A module prefix such as `ssl:` is ignored.
2. the `*LEVEL*` marker in an AEM log line.
3. the HTTP status, for access, request and dispatcher logs: 5xx is `ERROR`, 4xx is `WARN`, and anything else is `INFO`.
4. `level.default`, which is `INFO`.

The log line (`line.reformat=true`, the default):

| Log | Line in Loki |
|---|---|
| `aemerror` | `[thread] logger message`. The leading timestamp, pod name and `*LEVEL*` marker are dropped; Loki already shows them as the entry time and the `host` and `level` labels. |
| `httpderror` | `[ssl] [pid 1:tid 1] [client 1.2.3.4] message`. Adobe sends the module, pid and client as separate fields; they are put back in front of the message. The level is in the `level` label. |
| `aemaccess`, `aemrequest`, `aemdispatcher`, `httpdaccess`, `aemcdn` | The structured entry as compact JSON, minus the fields that became labels. Use `\| json` to query it. |

The entry time is Adobe's `date` field (epoch seconds, kept to the microsecond), else parsed
from the line, else the receive time. Adobe's connectivity check (`{"ping": "..."}`) is
accepted but not forwarded.

Example queries:

```logql
{source="aemaacs", log="aemerror", env_type="prod", level=~"ERROR|WARN"}
{source="aemaacs", log="httpdaccess", tier="publish"} | json | code >= 500
{source="aemaacs", log="aemdispatcher"} | json | cache="miss"
sum by (level) (count_over_time({source="aemaacs", log="aemerror"}[5m]))
```

## Endpoints

| Method and path | Purpose | Auth |
|---|---|---|
| `POST /aemaacs/logs` (and sub-paths) | Log Forwarding payloads (plain or gzip) | header `auth.headerName` (default `X-Log-Forwarding-Token`) |
| `GET /.well-known/fastly/logging/challenge` | Returns `*`. Adobe requires it before sending CDN logs. | none |
| `GET /health` | Status, queue depth, version | none |
| `GET /metrics` | Prometheus counters. Keep it off the public virtual host. | none (localhost only) |

### Responses to the sender

| Code | Meaning |
|---|---|
| `200` | Accepted and queued |
| `400` | Body is not valid JSON, or not readable |
| `401` | Token missing or wrong |
| `413` | Body larger than `server.maxBodyBytes` |
| `503` | Queue full; the sender should retry (`Retry-After: 10`) |

## Delivery behaviour

- The service listens on `127.0.0.1` only. A reverse proxy is the public entry point.
- Accepted entries go into a bounded in-memory queue (`loki.queueCapacity`).
- When a request does not fit in the queue, nothing from it is queued and the response is `503`, so data is not silently lost.
- Pushes to Loki are gzipped and batched by entries, bytes and time.
- Network errors, `429` and `5xx` responses are retried with exponential backoff.
- Other `4xx` responses mean Loki rejected the content; that batch is logged and dropped.
- On stop (`SIGTERM`) the service stops taking requests and drains the queue for up to 20 seconds.
- Entries still in memory when the process stops or crashes are lost. There is no disk buffer.

## Configuration

Two files are read from `/etc/aemaacs-loki-adaptor/`:

- **`adaptor.properties`**: all settings. See [`packaging/config/adaptor.properties`](packaging/config/adaptor.properties) for every option with comments. It is created on the first install and never overwritten afterwards; the shipped default is kept next to it as `adaptor.properties.default`.
- **`adaptor.env`**: secrets, loaded by systemd. Mode `640`, owner `root:aemaacs-loki`.
  ```
  AEMAACS_LOKI_AUTH_TOKENS=<token>[,<second token while rotating>]
  ```

Any property can be overridden with an environment variable named `AEMAACS_LOKI_` followed by
the property name in upper case with dots replaced by underscores. For example, `loki.url`
becomes `AEMAACS_LOKI_LOKI_URL`.

**Payload capture:** the shipped config saves the first 20 requests to
`/var/lib/aemaacs-loki-adaptor/capture/`, with the token redacted, so the real Adobe payload
format can be checked. Set `capture.maxPayloads=0` once the mapping is confirmed.

## Installation

`install.sh` targets Amazon Linux 2023 (systemd, `dnf`, Apache `httpd`). It is idempotent. It:

1. installs Amazon Corretto 21 when no Java 11+ is present;
2. creates the `aemaacs-loki` service user and the directories;
3. installs the release and switches the `current` symlink to it;
4. installs and restarts the systemd service;
5. waits for `/health` to report the new version, and switches back to the previous release if it does not;
6. optionally renders and installs the Apache virtual host.

```bash
tar xzf aemaacs-logforwarding-loki-adaptor-<version>-dist.tar.gz

# First install: provide the token on stdin and render the Apache vhost
printf '%s\n' "<token>" | sudo \
    AUTH_TOKEN_FROM_STDIN=true \
    INSTALL_APACHE_VHOST=true \
    APACHE_SERVER_NAME=logs.example.com \
    APACHE_SSL_CERT_FILE=/etc/pki/tls/certs/logs.example.com.crt \
    APACHE_SSL_KEY_FILE=/etc/pki/tls/private/logs.example.com.key \
    aemaacs-loki-adaptor-<version>/install.sh

# Upgrades
sudo aemaacs-loki-adaptor-<version>/install.sh
```

| Variable | Purpose |
|---|---|
| `AUTH_TOKEN_FROM_STDIN=true` | Read the shared token from stdin into `adaptor.env`. Required on the first install; replaces the stored token on later installs. |
| `INSTALL_APACHE_VHOST=true` | Render [`packaging/apache/loki-adaptor-vhost.conf.template`](packaging/apache/loki-adaptor-vhost.conf.template). The result is config-tested, and the change is reverted if the test fails. |
| `APACHE_SERVER_NAME`, `APACHE_SSL_CERT_FILE`, `APACHE_SSL_KEY_FILE` | Required with `INSTALL_APACHE_VHOST=true` |
| `APACHE_VHOST_FILE` | Target file, default `/etc/httpd/conf.d/zz-aemaacs-loki-adaptor.conf`. Choose a name that sorts after your existing vhosts. |
| `HEALTH_TIMEOUT_SECONDS` | Health-check wait, default 60 |

The rendered virtual host proxies only `/aemaacs/logs`, `/health` and the Fastly challenge
path to the adaptor. Every other path gets `403`, so Loki is never exposed through it.

### Layout on the server

| Path | Content |
|---|---|
| `/opt/aemaacs-loki-adaptor/releases/<version>/` | Jar and `VERSION`. The last 5 releases are kept. |
| `/opt/aemaacs-loki-adaptor/current` | Symlink to the active release |
| `/etc/aemaacs-loki-adaptor/` | `adaptor.properties`, `adaptor.env` |
| `/var/lib/aemaacs-loki-adaptor/capture/` | Payload captures |
| `/etc/systemd/system/aemaacs-loki-adaptor.service` | Service unit; runs as user `aemaacs-loki` with hardening |

Useful commands:

```bash
sudo systemctl status aemaacs-loki-adaptor
sudo journalctl -u aemaacs-loki-adaptor -f
curl -s 127.0.0.1:8687/health
curl -s 127.0.0.1:8687/metrics
```

## Build

Requires JDK 11 or later and Maven 3.9.

```bash
mvn clean verify
```

This produces:

- `target/aemaacs-logforwarding-loki-adaptor-<version>.jar`: runnable jar (`java -jar … [config]`)
- `target/aemaacs-logforwarding-loki-adaptor-<version>-dist.tar.gz`: deployable bundle containing the jar, `install.sh`, default config, systemd unit and Apache vhost template

## Release

[`ci/Jenkinsfile.release`](ci/Jenkinsfile.release) is a Jenkins pipeline with three parameters:
`RELEASE_BUILD`, `RELEASE_VERSION` and `NEXT_DEV_VERSION`.

- **`RELEASE_BUILD=false`:** builds and tests the current SNAPSHOT only.
- **`RELEASE_BUILD=true`:**
  1. checks the versions, that the tag is free, and that the token can push;
  2. sets the POM to the release version, builds and tests it;
  3. commits `[release] Release X.Y.Z`, tags `vX.Y.Z` on that commit and pushes both;
  4. runs [`ci/github-release.sh`](ci/github-release.sh), which publishes a **GitHub Release** with the tarball, the jar and `SHA256SUMS`;
  5. bumps the POM to `NEXT_DEV_VERSION` and pushes `ci: bump version to … [skip ci]`.

The release notes list the full message of every commit since the previous tag, except the
release bookkeeping commits. Write commit messages with that in mind.

| Jenkins requirement | Purpose |
|---|---|
| Credential `github-sharadtech-token` (secret text) | GitHub token with contents:write: push the release commit and tag, create the release |
| Tools `JDK-17`, `MAVEN-3.9.11` | Build |
| Managed file `CentralMavenGlobalSettings` | Maven mirror settings |

Deployment to a server is environment-specific and is not part of this repository. Any
deployment job only needs to download the release tarball, verify it against `SHA256SUMS`
and run `install.sh` as shown above.

## AEMaaCS side

Log Forwarding is configured in a `logForwarding.yaml` deployed with a Cloud Manager **config
pipeline**. The URL must point at the public virtual host, and `authHeaderName` must equal the
adaptor's `auth.headerName`:

```yaml
kind: "LogForwarding"
version: "1"
data:
  https:
    default:
      enabled: true
      url: "https://logs.example.com/aemaacs/logs"
      authHeaderName: "X-Log-Forwarding-Token"
      authHeaderValue: "${{LOG_FORWARDING_TOKEN}}"
```

The token value is stored as a Cloud Manager secret pipeline variable or environment variable,
never in Git.

## Rotating the token

1. Add the new token next to the old one on the server: `AEMAACS_LOKI_AUTH_TOKENS=<old>,<new>`, then restart the service.
2. Change the Cloud Manager secret and re-run the config pipeline.
3. Remove the old token from the server.
