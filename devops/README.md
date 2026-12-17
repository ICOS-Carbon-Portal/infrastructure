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

On a core server with `core_vector_enable: true` (fsicos4 for test-fs4, fsicos2 for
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
(older versions log an empty `<sparql_body` field).
Apply it with `-t cpmeta_proxy,core_vector` (production) or
`-t core_caddy_proxy,core_vector` (test-fs4).

For `POST /upload` vector sends the object's id, as `object_id` (the id in
its landing page URL `/objects/<id>`, from the `hashSum` of the uploaded
metadata JSON), but not the metadata itself. The proxy logs the body the
same way as for `/sparql` (`_vector_upload` log_format in nginx,
`log_append <upload_body {http.request.body}` in Caddy). cpdata's
`PUT`/`POST /objects/<hash>` get the same `object_id` (from the path).

Vector puts each
request into an `endpoint_group` field by method and path, following
`vector_endpoint_groups` in `roles/icos.vector`: for cpdata downloads,
tabular, previews, ingestion, download_stats, session, operations, web_apps;
for cpmeta sparql, upload, landing_pages, metadata, labeling, curation,
sitemaps, session, operations, web_apps; `other` for the rest. Update the
rules there when the services get new routes. Durations are the proxy's, until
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
individually. Explore with
the "Core services logs" datasource takes full LogsQL,
e.g. `{service="cpmeta-app", env="test-fs4"} level:=ERROR`:

```sh
ansible-playbook -i test-fs4.inventory -t core_vector_app core.yml
ansible-playbook -i production.inventory -t core_vector_app core.yml
```

Install VictoriaLogs, the "Core services" and "Core services logs" Grafana
datasources and the Caddy routes on cdb with:

```sh
ansible-playbook -i production.inventory -t prom,caddy prom-victoriametrics.yml
```

The Caddy on cdb only accepts metrics (`/api/*`) and logs (`/vlogs/insert/*`)
from the IPs in its `icosip` snippet in `prom-victoriametrics.yml`, with the
vmagent basic auth.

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
