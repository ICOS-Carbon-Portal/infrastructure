# DevOps

This directory contains our framework to automatically provision (setup /
install software) on our different servers.

The framework is based around Ansible for provisioning and Vagrant/VirtualBox
for testing.

## Core service monitoring

cpmeta and cpdata expose JVM metrics through the
[JMX exporter](https://github.com/prometheus/jmx_exporter) agent. vmagent
scrapes them and sends them to <https://prom.icos-cp.eu> for the "JVM"
dashboard. Set `metrics_env` in the inventory's `all.vars` to label the
deployment in Grafana.

For `core_host`, set `core_vmagent_enable: true` to install vmagent from
`core.yml` and `core_jmx_exporter_enable: true` to enable the exporter in
cpmeta and cpdata. Provide `vmagent_remote` and `vmagent_auth` through the
inventory. Hosts in `vmagent_hosts` can share these settings with
`prom-vmagent.yml` for host monitoring.

From `devops/`, set `inventory` to the inventory directory for the target
deployment and run the playbook.

Example deployment for `cpmeta` and `cpdata`
```sh
ansible-playbook -i <inventory> -t vmagent,cpmeta_setup,cpmeta_restart,cpmeta_vmagent core.yml
ansible-playbook -i <inventory> -t cpdata_setup,cpdata_restart,cpdata_vmagent core.yml
```

The "SPARQL" and "Data uploads" dashboards (counts,
error shares, rates by status class, latency percentiles and
the "Recent queries" and "Recent ... uploads" tables) come from the proxy's access log
instead, so their numbers are the proxy's
(latency includes the proxy hop) and only cover the last 14 days. On a core
server with `core_vector_enable: true` (fsicos4 for test-fs4, fsicos2 for
production), vector (`roles/icos.vector`) reads the logs listed in
`vector_caddy_logs` and sends the time, method, URI, status, duration, size
and request ID of each request to VictoriaLogs on cdb, which keeps them for 14
days. Client IPs and headers are not sent. These are Caddy's JSON access logs,
or with `format: nginx` the JSON log that the cpmeta and cpdata nginx sites
write when `cpmeta_nginx_vector_log`/`cpdata_nginx_vector_log` is true
(production). Each inventory writes its own
`/etc/vector/<core_caddy_name>.yaml` (`core-proxy-<metrics_env>.yaml` without
Caddy), as several inventories share the Caddy on fsicos4:

```sh
ansible-playbook -i test-fs4.inventory -t core_vector core.yml
# production: add the nginx logs first, then ship them
ansible-playbook -i production.inventory -t cpmeta_proxy,cpdata_proxy core.yml
ansible-playbook -i production.inventory -t core_vector core.yml
```

For `/sparql` requests vector also sends the SPARQL query, as
`sparql_query` (cut to `vector_sparql_query_max_chars`, 65536, with
`sparql_query_truncated` set): the `query` parameter of a GET, or the body of
a POST, which the proxy logs only for `/sparql`. nginx logs it with the
`_vector_sparql` log_format in `roles/icos.cpmeta/templates/cpmeta.conf`;
Caddy with `log_append <sparql_body {http.request.body}` in the cpmeta site
of `core_caddy_conf` (test-fs4, SITES), which needs Caddy 2.11 or later
(older versions log an empty `<sparql_body` field). The "SPARQL log"
dashboard shows the queries, filtered by request ID or by text in the query,
with cpmeta's log lines for the request; clicking a request ID in the "Recent
queries" table on the "SPARQL" dashboard opens it for that request.
Apply it with `-t cpmeta_proxy,core_vector` (production) or
`-t core_caddy_proxy,core_vector` (test-fs4).

For `POST /upload` vector sends the object's id, as `object_id` (the id in
its landing page URL `/objects/<id>`, from the `hashSum` of the uploaded
metadata JSON), but not the metadata itself. The proxy logs the body the
same way as for `/sparql` (`_vector_upload` log_format in nginx,
`log_append <upload_body {http.request.body}` in Caddy). cpdata's
`PUT`/`POST /objects/<hash>` get the same `object_id` (from the path).

The "Data uploads" dashboard starts with "Recent metadata uploads" (cpmeta's
`POST /upload`) and "Recent object uploads" (cpdata's `PUT`/`POST
/objects/<id>`) side by side, each with its requests per minute by status
class underneath, flanked on the outer side by the count, 5xx share and p95
over the selected range, then "Recent ETC uploads". The "Object" column of
the two tables at the top links to the landing page and can filter both
tables to that object (the "Object id" variable at the top). "Recent object uploads"
shows, per `PUT`/`POST /objects/<id>`, whether cpmeta got metadata for that
object in the selected range. ETC uploads (`PUT /upload/etc/<md5>/<file>`)
are listed separately, by station and file name: cpdata creates their
metadata itself, without a `POST /upload` through the proxy, and the request
carries the MD5 rather than the SHA-256, so they have no object id.

The "Requests" dashboard shows the requests of a service (pick cpmeta or
cpdata at the top) by kind of endpoint: count, 5xx share, median/p95/max duration and bytes received per
group, requests per minute, p95 duration, bytes received, request size and
receive throughput over time, and the slowest and most recent requests (with
bytes sent and received). Vector puts each
request into an `endpoint_group` field by method and path, following
`vector_endpoint_groups` in `roles/icos.vector`: for cpdata downloads,
tabular, previews, ingestion, download_stats, session, operations, web_apps;
for cpmeta sparql, upload, landing_pages, metadata, labeling, curation,
sitemaps, session, operations, web_apps; `other` for the rest. Update the
rules there when the services get new routes. A service shows up on the
dashboard once it has rules and its access log is shipped; give a new group
a colour in the dashboard's per-group overrides. The "Status" variable at
the top limits all panels to the selected status classes (e.g. only 4xx and
5xx to look at failing requests). Durations are the proxy's, until
the last byte is sent, so downloads and uploads include the transfer. The
bytes received (`request_size`) are nginx's `$request_length` in production
(including the request line and headers) and Caddy's `bytes_read` (the body)
on test-fs4; both count what actually arrived, also for chunked or aborted
uploads. On
test-fs4 the cpdata site in `core_caddy_conf` writes the log, apply it with
`-t core_caddy_proxy,core_vector`. Check the grouping with e.g.
`{service="cpdata", env="test-fs4"} | stats by (endpoint_group, method) count()`
in Explore.

On a core host with `core_vector_app_enable: true` (test-fs4 and production),
vector also sends the journal of the systemd units in `vector_journald_units`
(cpmeta's and cpdata's logs, as `service="cpmeta-app"` and
`service="cpdata-app"`) to VictoriaLogs, to
`/etc/vector/core-app-<metrics_env>.yaml`. Level, logger and request ID
are taken from the logback lines when present. Within a journal stream and
service invocation, unprefixed lines following a logback header are appended
to its entry, including stack traces. Records without a stream ID are sent
individually. The "Logs" dashboard (pick the service at the top)
shows them, filtered by the "Search" box (LogsQL filters, e.g. `level:=ERROR`).
Clicking a time in the recent-request tables of the cpmeta SPARQL and
metadata upload dashboards opens cpmeta's log from 30 s before the request to
30 s after it (cpmeta doesn't log request IDs). Explore with
the "Core services logs" datasource takes full LogsQL,
e.g. `{service="cpmeta-app", env="test-fs4"} level:=ERROR`:

```sh
ansible-playbook -i test-fs4.inventory -t core_vector_app core.yml
ansible-playbook -i production.inventory -t core_vector_app core.yml
```

The cpmeta and cpdata dashboards are provisioned from
`roles/icos.victoriametrics/files/grafana/dashboards/core-services/` into the
"Core services" folder of <https://graf.icos-cp.eu>, using the "Core services"
and "Core services logs" datasources. An "Environment" selector at the top of
each dashboard picks the deployment by its `env` label or field. Install them,
VictoriaLogs and the Caddy routes on cdb with:

```sh
ansible-playbook -i production.inventory -t prom,caddy prom-victoriametrics.yml
```

The "Overview" dashboard is Grafana's home page (`default_home_dashboard_path`
in `grafana.ini`, unless a home dashboard is picked in the preferences). It
has the most important numbers of cpmeta and cpdata for the selected range:
uptime ("Down" when vmagent can't scrape the JMX exporter), requests, 5xx
share and ERROR lines in the application log of each, cpmeta's SPARQL
queries and their p95, the p95 of the landing pages and the metadata uploads,
cpdata's downloads, data sent, object uploads and data received, requests per
minute by status class, and heap and CPU of both. The "RDF log" row has the
uptime of cpmeta's PostgreSQL, the share of connections used, the oldest open
transaction, disconnected replicas, commits, the rollback share, rows written,
the database size and transactions per minute (see the "RDF log" dashboard
below). Click a number or a graph
for the dashboard with the details. Those that open "Requests" set its filters
to match: the 5xx share and a status class in the request graphs set
"Status", SPARQL, landing pages, uploads and downloads set "Endpoint group"
(and "Status" to 2xx where the number only counts 2xx).

The "Virtuoso" dashboard shows the Virtuoso triple store (`roles/icos.virtuoso`,
on test-fs4): uptime, HTTP requests and how many had to queue for one of the
HTTP threads (`MaxClientConnections`), threads, CPU, page buffers, database
file size, disk reads and writes, locks and deadlocks. Virtuoso has no
Prometheus exporter, so with `virtuoso_metrics_enable: true` the role installs
one in Virtuoso itself (`templates/metrics.sql`, run with `isql` in the
container): a stored procedure that formats its `sys_stat()` statistics, served
on `/metrics` of Virtuoso's HTTP port. It runs as the user `METRICS`, which is
disabled and may only call that procedure. The core proxy only forwards
`/sparql`, so `/metrics` stays private. The local vmagent (`core_vmagent_enable`)
scrapes it every 15 s, labelled with `metrics_env` and `service="virtuoso"`. The
procedure and the path are stored in the database: the role reinstalls them
when `metrics.sql` changes or `/metrics` doesn't respond (e.g. a new database).
Virtuoso doesn't report its resident memory to SQL, so the dashboard shows the
page buffers and query memory instead:

```sh
ansible-playbook -i test-fs4.inventory -t virtuoso_metrics core.yml
```

The "RDF log" dashboard shows the PostgreSQL database where cpmeta logs its RDF
updates (`roles/icos.rdflog`, test-fs4 and production): uptime, connections by
state, user and application, the oldest open transaction, waiting queries and
locks, commits, rollbacks and the rollback share, rows written, reads and the
cache hit ratio, deadlocks, checkpoints, the database and WAL size, whether
each replica (replication slot) is streaming and how much WAL the primary
keeps for it, and the lines in cpmeta's log that mention PostgreSQL, SQL
exceptions or the RDF log. With `rdflog_metrics_enable: true`, `core.yml`
creates a login role `rdflog_metrics` with `pg_monitor` (statistics only, no
data; it reaches the replicas through replication) and runs
[postgres_exporter](https://github.com/prometheus-community/postgres_exporter)
in the container `rdflog-exporter`, on the host network and listening on
`127.0.0.1:9187` (`rdflog_metrics_port`). The local vmagent scrapes it every
15 s, labelled with `metrics_env` and `service="rdflog"`. The exporter
connects to the `postgres` database rather than `rdflog`, so that its own
queries (some 25 transactions per scrape) don't show up as commits of
`rdflog`; the statistics are of the whole server, but this leaves out the
per-table ones. Its version is pinned in `rdflog_metrics_image` and was tested
against PostgreSQL 10 and 18. Set `vault_rdflog_metrics_pass` in the vault
first:

```sh
ansible-playbook -i test-fs4.inventory -t rdflog_metrics core.yml
ansible-playbook -i production.inventory -t rdflog_metrics core.yml
```

PostgreSQL counts transactions and rows per database, not per client: commits
of `rdflog` include the backup's `pg_dump` and cpmeta's reads when it rebuilds
its RDF store, and rows inserted include those of transactions that were
rolled back. A write that PostgreSQL rejects counts as a rollback (also a
single failing statement outside an explicit transaction); one that doesn't
reach it, e.g. while it is down, only shows up as an error from the PostgreSQL
driver in cpmeta's log.

Removing a dashboard's file removes it from cdb (the "Remove obsolete core
services dashboards" task, add the file there), but as the provider has
`disableDeletion: true`, Grafana only stops provisioning it: delete the
dashboard once in the Grafana UI.

The Caddy on cdb only accepts metrics (`/api/*`) and logs (`/vlogs/insert/*`)
from the IPs in its `icosip` snippet in `prom-victoriametrics.yml`, with the
vmagent basic auth. The latency graphs don't link to the log, use the
recent-request tables for that.

## Deploying Drupal websites

The Drupal playbook requires a `website` parameter. It can be one website short name, a list of short names, or `all`.

Deploy one website:

```sh
icos play drupal -e "website=ac" -t drupal -DC
```

Equivalent Ansible command:

```sh
ansible-playbook -i production.inventory -t drupal -e "website=ac" drupal.yml
```

Deploy several websites:

```sh
ansible-playbook -i production.inventory -t drupal -e '{"website":["fi","nl"]}' drupal.yml
```

Deploy all websites from `roles/icos.drupal/defaults/main.yml`:

```sh
ansible-playbook -i production.inventory -t drupal -e website=all drupal.yml
```

### Updating Drupal

Deployment defaults to `update=false`: it pulls/recreates containers and clears caches,
but skips maintenance mode, Composer updates, and database updates.

For a full ACTRIS update using the installed justfile shim:

```sh
icos play drupal -t drupal -e website=ac -e update=true
```

To update all configured websites:

```sh
icos play drupal -t drupal -e website=all -e update=true
```

Without the shim, from the repository root:

```sh
just --unstable --justfile devops/justfile play drupal -t drupal -e website=all -e update=true
```

These commands target production. Ensure a current backup exists before updating.
Drupal's database access is checked after container recreation, before running
Drupal commands, and the homepage check retries transient failures. If an update
fails after enabling maintenance mode, resolve the failure and rerun; maintenance
mode may remain enabled.

### Persistent application files

Drupal's `web/` directory (including core) and `vendor/` use separate named Docker
volumes, so container recreation preserves the installed application version.
The whole `web/` parent is mounted because Composer must be able to replace the
`core/` directory during updates. Existing bind mounts for uploaded files, themes,
modules, and libraries remain in place.

`composer.lock` is stored at `{{ project_dir }}/composer/composer.lock` on the
host and mounted into the container. Before the first recreation, the playbook
copies the existing container's lock file if the host file is absent. For a new
site it reads the image's initial lock file instead. Existing host locks are never
overwritten by this migration; Composer maintains them during updates.

All configured sites have migrated to persistent core. ACTRIS was verified after
container recreation without a core repair; normal deployments no longer perform
the migration-only sync step. Docker seeds new volumes from the image, so do not
pair a newly created `web` volume with an existing `vendor` volume without first
reconciling their core versions.

The nightly Borg backup covers the project directory, including
`composer/composer.json` and `composer/composer.lock`, but not the `web` and
`vendor` named volumes. To restore a site, restore the project directory, remove
both volumes so Docker reseeds them from the image, start the containers, and run
`composer install` in the Drupal container to rebuild core and dependencies from
the restored lock file. Then run `drush updb -y` and `drush cr`. Never remove only
one of the two volumes. Do not remove the volumes when recreating containers.
Changing only the image no longer updates persistent core: use `update=true` for
Drupal updates.

Nginx and backup tasks are opt-in only:

```sh
ansible-playbook -i production.inventory -t drupal_nginx -e website=all drupal.yml
ansible-playbook -i production.inventory -t drupal_backup drupal.yml
```
