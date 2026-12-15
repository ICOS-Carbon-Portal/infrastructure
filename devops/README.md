# DevOps

This directory contains our framework to automatically provision (setup /
install software) on our different servers.

The framework is based around Ansible for provisioning and Vagrant/VirtualBox
for testing.

## Core service monitoring

Core services are monitored with the victoriametrics/Grafana stack on cdb (see
`docs/prometheus.md`). On a core host with `core_vmagent_enable: true`
(currently test-fs4), vmagent scrapes cpmeta's `/metrics` endpoint every 15
seconds on `cpmeta_metrics_port` (loopback only, separate from the public
`cpmeta_port`) and remote-writes the metrics to <https://prom.icos-cp.eu>.
Each such deployment must also set `metrics_env` (e.g. `production`,
`staging`, `test-fs4`), in `all.vars` so that both the core host and the core
server see it. It has no default, and becomes the `env` label on every
service's metrics and the `env` field of the logs that vector sends, which
tells the deployments apart in the dashboards.
Run the playbook from `devops/`:

```sh
ansible-playbook -i test-fs4.inventory -t vmagent,cpmeta_vmagent core.yml
```

The "Recent queries" and "Recent uploads" tables come from the Caddy access
log instead. On a core server with `core_vector_enable: true` (currently
fsicos4 for test-fs4), vector (`roles/icos.vector`) reads the logs listed in
`vector_caddy_logs` and sends the time, method, URI, status, duration, size and
request ID of each request to VictoriaLogs on cdb, which keeps them for 14
days. Client IPs and headers are not sent. Each inventory writes its own
`/etc/vector/<core_caddy_name>.yaml`, as several inventories share the Caddy
on fsicos4:

```sh
ansible-playbook -i test-fs4.inventory -t core_vector core.yml
```

On a core host with `core_vector_app_enable: true` (currently test-fs4),
vector also sends the journal of the systemd units in `vector_journald_units`
(cpmeta's log, as `service="cpmeta-app"`) line by line to VictoriaLogs, to
`/etc/vector/core-app-<metrics_env>.yaml`. Level, logger and request ID
are taken from the logback lines when present. The "cpmeta log" panel at the
bottom of the cpmeta requests dashboard shows it, filtered by the "Search
cpmeta log" box (LogsQL filters, e.g. `level:=ERROR`). Clicking a request ID in
the recent-request tables opens that panel for the request, or for the time
around it. Explore with the "Core services logs" datasource takes full LogsQL,
e.g. `{service="cpmeta-app", env="test-fs4"} level:=ERROR`:

```sh
ansible-playbook -i test-fs4.inventory -t core_vector_app core.yml
```

The cpmeta dashboards are provisioned from
`roles/icos.victoriametrics/files/grafana/dashboards/core-services/` into the
"Core services" folder of <https://graf.icos-cp.eu>, using the "Core services"
and "Core services logs" datasources. An "Environment" selector at the top of
each dashboard picks the deployment by its `env` label. Install them,
VictoriaLogs and the Caddy routes on cdb with:

```sh
ansible-playbook -i production.inventory -t prom,caddy prom-victoriametrics.yml
```

The Caddy on cdb only accepts metrics (`/api/*`) and logs (`/vlogs/insert/*`)
from the IPs in its `icosip` snippet in `prom-victoriametrics.yml`, with the
vmagent basic auth. victoriametrics doesn't store exemplars, so the latency
graphs don't link to request IDs, use the recent-request tables for that.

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
