# DevOps

This directory contains our framework to automatically provision (setup /
install software) on our different servers.

The framework is based around Ansible for provisioning and Vagrant/VirtualBox
for testing.

## Core service monitoring

Core services are monitored with the victoriametrics/Grafana stack on cdb (see
`docs/prometheus.md`). On a core host with `cpmeta_jmx_exporter_enable: true`
(test-fs4 and production), vmagent scrapes the
[JMX exporter](https://github.com/prometheus/jmx_exporter) Java agent every 15
seconds, on loopback only. The agent is loaded into cpmeta via `-javaagent` in
its systemd unit and serves JVM and process metrics (job `cpmeta-jvm`, label
`service="cpmeta-app"`) on `cpmeta_jmx_exporter_port`, for the "JVM" dashboard. cpmeta's own
`/metrics` endpoint is not used. The JMX agent defaults to on where
`core_vmagent_enable: true` makes `core.yml` install vmagent (test-fs4).
Production's fsicos2 already gets vmagent from `prom-vmagent.yml`, so it leaves
`core_vmagent_enable` off and sets `cpmeta_jmx_exporter_enable: true`
instead; the `cpmeta_vmagent` tag then only adds the scrape config.

cpdata works the same way with the `cpdata_*` equivalents
(`cpdata_jmx_exporter_enable`, port `cpdata_jmx_exporter_port` (9098), job
`cpdata-jvm`, label `service="cpdata-app"`, tags `cpdata_setup`,
`cpdata_restart` and `cpdata_vmagent`). Both use `roles/icos.jmx_exporter`,
which installs one agent jar in `/opt/jmx_exporter` with a config per
service, and adds a service's scrape job to vmagent. To add another Java
service, import it in the service's role the way `icos.cpdata` does (setup,
systemd unit and vmagent tasks), with its own port.

vmagent remote-writes the metrics to <https://prom.icos-cp.eu>.
Each such deployment must also set `metrics_env` (e.g. `production`,
`staging`, `test-fs4`), in `all.vars` so that both the core host and the core
server see it. It has no default, and becomes the `env` label on every
service's metrics and the `env` field of the logs that vector sends, which
tells the deployments apart in the dashboards.
Run the playbook from `devops/`:

```sh
ansible-playbook -i test-fs4.inventory -t vmagent,cpmeta_vmagent core.yml
```

Adding or changing the JMX agent changes cpmeta's systemd unit, so it also
needs the setup and restart tags:

```sh
ansible-playbook -i test-fs4.inventory -t vmagent,cpmeta_setup,cpmeta_restart,cpmeta_vmagent core.yml
```

In production (no `vmagent` tag, see above), check first that nothing listens
on `cpmeta_jmx_exporter_port` (9097) on fsicos2: if the agent can't bind it,
cpmeta doesn't start. `cpmeta_setup` alone only installs the new unit, the
agent is loaded at the next cpmeta restart, which `cpmeta_restart` does
(through readonly mode):

```sh
ansible-playbook -i production.inventory -t cpmeta_setup,cpmeta_restart,cpmeta_vmagent core.yml
```

For cpdata, check port 9098 the same way. `cpdata_restart` restarts cpdata
directly (no readonly mode), so cpdata is briefly unavailable:

```sh
ansible-playbook -i test-fs4.inventory -t cpdata_setup,cpdata_restart,cpdata_vmagent core.yml
ansible-playbook -i production.inventory -t cpdata_setup,cpdata_restart,cpdata_vmagent core.yml
```

rdfStore (`icos.cpmeta_rdfstore`, where `cpmeta_rdfstore_enable` is true)
works the same way too: `cpmeta_rdfstore_jmx_exporter_enable`, port
`cpmeta_rdfstore_jmx_exporter_port` (9099), job `cpmeta_rdfstore-jvm`, label
`service="cpmeta-rdfstore-app"`, tags `cpmeta_rdfstore_setup`,
`cpmeta_rdfstore_restart` and `cpmeta_rdfstore_vmagent`. Restarting rdfStore
doesn't need a cpmeta restart, but SPARQL queries fail until it is up again:

```sh
ansible-playbook -i test-fs4.inventory -t cpmeta_rdfstore_setup,cpmeta_rdfstore_restart,cpmeta_rdfstore_vmagent core.yml
```

Removing rdfStore (`cpmeta_rdfstore_enable: false`) also removes its scrape
config from vmagent.

The JMX exporters read no MBeans, except those a service lists in
`jmx_exporter_mbeans` (the agent's `includeObjectNames` and `rules`, see
`roles/icos.jmx_exporter/defaults/main.yml`). cpmeta lists
`cpmeta_jmx_exporter_mbeans`: the stats of its SPARQL clients to rdfStore
(`SparqlClientStats` in meta's `src/main/scala/rdfstore`, MBeans
`se.lu.nateko.cp.meta:type=RdfStoreSparqlClient,name=sparql|vanillaSparql|metaflow`).
They become `cpmeta_rdfstore_client_requests_total`,
`cpmeta_rdfstore_client_failed_requests_total` (status 400 or more, or no
response), `cpmeta_rdfstore_client_request_seconds_total`,
`cpmeta_rdfstore_client_active_requests` and
`cpmeta_rdfstore_client_max_request_seconds` (since cpmeta started) in the
`cpmeta-jvm` job, with an `endpoint` label (`sparql` for `/internal/sparql`,
`vanillaSparql` for `/internal/vanilla/sparql`, `metaflow` for the same
endpoint used by the metaflows, which sync the station metadata from the
thematic centres). Times are until rdfStore's
response headers arrive, without streaming the result. The "cpmeta →
rdfStore" dashboard shows them, with the CPU, heap and GC of both services.
cpmeta's other calls to rdfStore (derived metadata, DOI cache, read-only
mode) are not counted. A cpmeta built without the MBean exports none of
these. The same counts by purpose are
`cpmeta_rdfstore_client_purpose_requests_total`,
`cpmeta_rdfstore_client_purpose_failed_requests_total` and
`cpmeta_rdfstore_client_purpose_request_seconds_total`, with `endpoint` and
`purpose` labels (MBeans `type=RdfStoreSparqlPurpose,client=<endpoint>,purpose=<purpose>`),
shown in the dashboard's "Requests by purpose" row. meta guesses the purpose
from the classes of the code on the calling thread's stack (`PurposeRules` in
`SparqlClientStats`: `metaflow`, `landingPage`, `upload`, `doi`, `labeling`,
`metadataEntry`, `sitemap`, `static`, `admin`, `ingestion`), and counts the
rest as `other`; a big `other` means more rules are needed there. Each metaflow run also logs, at its end, how long it took and how many
requests to rdfStore it made, e.g. `Calculated and applied ETC
station-metadata diff (127 RDF changes) in 638.2 s with 1130045 rdfStore
requests (0 failed) for ICOS`, also when runs overlap. The agent rereads its config when it changes, so applying a change
needs no restart:

```sh
ansible-playbook -i test-fs4.inventory -t cpmeta_setup core.yml
```

The dashboard's "Metaflow runs" row and the run markers on its graphs (the
"Metaflow runs" and "Failed metaflow runs" annotations, and "Metaflow run
starts", off by default) come from the lines that `StateDiffApplier` in meta
logs to cpmeta's log in VictoriaLogs (`service="cpmeta-app"`), parsed when
queried, so they need no vector change:

- `Calculating <source> station-metadata diff for <flow>` when a run starts
- `Error(s) calculating RDF diff (got <n> updates) for <source> metadata:`
  with the problems in the source's metadata, before the run ends
- one line when it ends, each followed by `in <s> s with <n> rdfStore requests
  (<n> failed) for <flow>`: `Calculated and applied <source> station-metadata
  diff (<n> RDF changes)`, or for a failed run `Problem applying ...` (the
  changes could not be applied), `Could not calculate ...` or `Failed
  calculating ...` (the diff could not be calculated)

Older meta builds log no start line, no run statistics and only `Problem
applying <source> station-metadata diff` as failure; those cells show "–". If
meta changes the wording of these lines, update the queries in
`rdfstore-client.json` (search for `station-metadata diff`). The CPU, heap and
GC panels are in the dashboard's "JVM" row.

The dashboard's "Logged rdfStore errors" list has the lines in cpmeta's log
about failed requests to rdfStore, with their kind and root cause: Apache
HttpClient's `RetryExec` lines for connections to rdfStore's port (a hidden
constant, `rdfstore_port`, 9095 as `cpmeta_rdfstore_port`; change both
together) that failed and were retried, ERROR and WARN lines with RDF4J's
`QueryEvaluationException`, `RepositoryException` or
`QueryResultParseException`, and meta's `RDF store request to ... failed`.
"invalid response" errors (rdfStore answered, but the result could not be
parsed) are not in the request metrics' failure counts. Not every failed
request is logged, so the metrics are the complete count.

Blue and yellow markers on the graphs show when cpmeta and rdfStore (re)started
(the "cpmeta restarts" and "rdfStore restarts" annotations): each start time
from `process_start_time_seconds` of the JMX exporters, so they reach back as
far as those metrics. The "Since last cpmeta restart" and "All time" links at
the top set the time range from cpmeta's last start or from the first sample
of the request metrics (hidden variables `cpmeta_start` and `first_data`). The
metaflow runs only go back as far as cpmeta's log (14 days).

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
(cpmeta's, cpdata's and, on test-fs4, rdfStore's logs, as
`service="cpmeta-app"`, `service="cpdata-app"` and
`service="cpmeta-rdfstore-app"`) to VictoriaLogs, to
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
minute by status class, and heap and CPU of both. Click a number or a graph
for the dashboard with the details. Those that open "Requests" set its filters
to match: the 5xx share and a status class in the request graphs set
"Status", SPARQL, landing pages, uploads and downloads set "Endpoint group"
(and "Status" to 2xx where the number only counts 2xx).

Removing a dashboard's file removes it from cdb (the "Remove obsolete core
services dashboards" task, add the file there), but as the provider has
`disableDeletion: true`, Grafana only stops provisioning it: delete the
dashboard once in the Grafana UI.

The Caddy on cdb only accepts metrics (`/api/*`) and logs (`/vlogs/insert/*`)
from the IPs in its `icosip` snippet in `prom-victoriametrics.yml`, with the
vmagent basic auth. The latency graphs don't link to the log, use the
recent-request tables for that.

## rdfStore (the RDF store of meta)

The RDF4J store, its files and the SPARQL protocol endpoints are a service of their own,
separate from `cpmeta` (the `rdfStore` sbt project in the `meta` repository). It is
deployed by role `icos.cpmeta_rdfstore`, which `core.yml` runs on `core_host` just before
`icos.cpmeta`, and by `rdfstore.yml` for jar deployment.

This branch deploys the split codebase only: `cpmeta` always talks to a remote store and no
longer has an embedded one, so it needs a `meta` built from the split codebase.

**Deployment of meta is therefore restricted to `test-fs4` for now**, by
`meta_permitted_inventory` in `group_vars/all/core.yml`. Moving another deployment over means
migrating its RDF store first, and changing that setting. `cpmeta.yml` and `rdfstore.yml`
refuse to run against a non-permitted inventory; `core.yml` skips the two meta roles and the
meta proxy there, so the rest of core (postgis, rdflog, restheart, cpdata, cpauth, doi) can
still be deployed as usual.

rdfStore is off by default (`cpmeta_rdfstore_enable: false` in `group_vars/all/core.yml`) and
enabled explicitly for `test-fs4` in its `group_vars/core/` (group of `core_host` and `core_server`)
(not in the inventory file's `all: vars:`, which the playbook-level `group_vars/all` overrides).
With it off, `core.yml` removes it from the host - service, unit
file, user and home including the store files - and `/sparql` is proxied to `cpmeta` again.
`cpmeta` then gets its own embedded RDF store back (`cpmeta_rdfstorage_path`, restored from
the `rdflog` database on first start), which needs a `meta` built from before the split:

```sh
ansible-playbook -i test-fs4.inventory -t cpmeta_rdfstore,cpmeta_setup,cpmeta_restart,core_caddy_proxy core.yml
```

```sh
ansible-playbook -i test-fs4.inventory -t cpmeta_rdfstore_deploy -e cpmeta_rdfstore_jar_file=... rdfstore.yml
```

meta's `rdfStore` sbt project deploys through the same playbook
(`cpDeployTarget := "cpmeta_rdfstore"`, `cpDeployPlaybook := "rdfstore.yml"`), so
`sbt "project rdfStore" "cpDeploy to <inventory>"` does the same for the inventories listed in
its own `cpDeployPermittedInventories`; use the ansible command above for the others.

Points to keep in mind:

- rdfStore owns the RDF storage directory (`cpmeta_rdfstore_rdfstorage_path`) and runs as its
  own user; `cpmeta` has no access to it and does not create it.
- `cpmeta` reaches rdfStore over HTTP at `cpmeta.rdfStore` (`cpmeta_rdfstore_bind_addr` and
  `cpmeta_rdfstore_port` in `group_vars/all/core.yml`), the same address rdfStore binds to.
  cpmeta queries rdfStore while starting up, so `cpmeta.service` is ordered after
  `cpmeta_rdfstore.service`.
- The public `<meta host>/sparql` is proxied straight to rdfStore, with the client address in
  `X-Forwarded-For`, by the core Caddy site (`core_caddy_conf` in `test-fs4.inventory/core.yml`)
  or by the nginx site (`roles/icos.cpmeta/templates/cpmeta.conf`). Everything else rdfStore
  exposes - `/internal/sparql`, `/internal/vanilla/sparql`, `/internal/derived/*`,
  `/admin/read-only` - is unauthenticated and must never be reachable from outside the host.
- rdfStore's `application.conf` is built from `cpmeta_rdfstore_config_files`, like cpmeta's from
  `cpmeta_config_files`. Its own template,
  `roles/icos.cpmeta_rdfstore/templates/application_rdfstore.conf`, holds the paths it alone
  uses (`cpmeta.rdfStorage.path`, `cpmeta.citations.eagerWarmUp`) and includes
  `roles/icos.rdf_common/templates/application_shared.conf`, which holds the values it shares
  with `cpmeta` - its address, the `rdflog` database, the DataCite credential and the ENVRI
  hosts. Both services include that same template, so their views cannot drift. Neither service
  includes templates from the other's role.
- Which RDF logs get restored into which named graph, and any partial replay offsets, are derived
  from `cpmeta.instanceServers`. An inventory that amends cpmeta's instance servers must amend
  rdfStore's the same way: test-fs4 and staging list
  `roles/icos.rdf_common/templates/application_staging_amendment.conf` in both config lists.
- On a fresh (empty) storage directory, rdfStore replays every configured RDF log from the
  `rdflog` database and then stays **read-only** on purpose. Verify the restore and run
  `ansible-playbook -i <inv> -t cpmeta_rdfstore_restart rdfstore.yml` to get a writable,
  indexed store.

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
