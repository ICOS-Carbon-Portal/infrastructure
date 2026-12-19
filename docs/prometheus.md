# Monitoring stack
Provision our monitoring stack, which is a Prometheus stack consisting of:

* victoriametrics - drop-in replacement for Prometheus itself. Acts as database
  and remote-write destination for vmagent
* vmagent - one on each host. Scrapes the local targets for metrics and
  remote-writes them to victoriametrics
* victorialogs - log database from the same project. Stores the access logs of
  the core services, sent by vector
* vector - reads Caddy access logs on a core server and sends them to
  victorialogs
* grafana - frontend visualizer and alertmanager.

## victoriametrics
Victoriametrics is  started out as a replacement for Prometheus builtin database
(called tsdb). It then grew more features and can now be used as a faster,
leaner and more competent Prometheus replacement.

We have it configured to accept remote-writes from vmagent, acting as a "push"
destination.

It runs as a docker-compose project on cdb.

## vmagent
Part of the Victoriametrics project. We have one running on each host. It's
responsible for scraping targets on the host and then forwarding the metrics to
victoriametrics.

## victorialogs and vector
Victorialogs stores the Caddy access logs of the core services for 14 days, so
that Grafana can list recent requests with their request IDs. It runs in the
same docker-compose stack on cdb and accepts writes through
`https://prom.icos-cp.eu/vlogs/insert/`. Vector runs on the core server
(fsicos4), reads the logs and sends a few fields of each request. See
`devops/README.md`.

## grafana
Used for visualizations of the metrics. It also has alert capability by way of
a built in alertmanager (from the Prometheus project). It runs in the same
docker-compose stack as the victoriametrics database.


# Flowchart of monitoring stack

```mermaid
flowchart LR

subgraph host1[fsicos3]
   vmagent1[vmagent]
   node_exporter
   textfiles{{textfiles directory}}
   lxdvm1{{lxdvm1}}
   lxdvm2{{lxdvm2}}
   lxdcron[cron job]
end

vmagent1 -- scrapes --> node_exporter
node_exporter -- reads --> textfiles
lxdcron -- scrapes --> lxdvm1 & lxdvm2
lxdcron -- writes --> textfiles

subgraph host2[fsicos2]
  vmagent2[vmagent]
  fileshare[/fileshare container/]
  nextcloud[/metrics sidecar/]
end

vmagent2 -- scrapes --> nextcloud
vmagent2 -- writes --> victoriametrics
nextcloud <--> fileshare

subgraph promhost[cdb]
  victoriametrics[/victoriametrics/]
  grafana[/grafana/]
  victorialogs[/victorialogs/]
end

subgraph corehost[fsicos4]
  caddy[/caddy access log/]
  vector
end

vector -- reads --> caddy
vector -- writes --> victorialogs
grafana -- reads --> victorialogs

grafana -- reads --> victoriametrics
vmagent1 -- writes --> victoriametrics
grafana -- alerts --> slack & email

slack((slack))
email((email))
user((User))
user -- browses --> grafana
```
