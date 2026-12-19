--
-- Prometheus metrics of Virtuoso - managed by Ansible (roles/icos.virtuoso)
--
-- Serves GET {{ virtuoso_metrics_path }} on Virtuoso's HTTP port, in the Prometheus text
-- format, from the server's sys_stat () statistics. Run by tasks/metrics.yml
-- with isql as dba; safe to rerun.
--
-- The path runs as the user {{ virtuoso_metrics_user }}, which is disabled (no SQL, HTTP or DAV
-- login) and may only execute WS.{{ virtuoso_metrics_user }}.METRICS and
-- DB.DBA.ICOS_METRICS. The statistics are read in DB.DBA.ICOS_METRICS, which
-- is owned by dba as status () is restricted to the DBA group.
--

create procedure DB.DBA.ICOS_METRICS_SETUP ()
{
  if (not exists (select 1 from DB.DBA.SYS_USERS where U_NAME = '{{ virtuoso_metrics_user }}'))
    DB.DBA.USER_CREATE ('{{ virtuoso_metrics_user }}', uuid (), vector ('DISABLED', 1));
  if (exists (select 1 from DB.DBA.HTTP_PATH where HP_LPATH = '{{ virtuoso_metrics_path }}'))
    DB.DBA.VHOST_REMOVE (lpath => '{{ virtuoso_metrics_path }}');
};

DB.DBA.ICOS_METRICS_SETUP ();

drop procedure DB.DBA.ICOS_METRICS_SETUP;

-- The metrics, in the Prometheus text format.
create procedure DB.DBA.ICOS_METRICS () returns varchar
{
  declare stats, ru, v, ses any;
  declare i int;

  -- Each metric is: name, type, help, sys_stat () name, divisor of the value.
  stats := vector (
    'virtuoso_db_pages', 'gauge', 'Pages in the database file.', 'st_db_pages', 1,
    'virtuoso_db_free_pages', 'gauge', 'Free pages in the database file.', 'st_db_free_pages', 1,
    'virtuoso_db_page_size_bytes', 'gauge', 'Size of a database page and of a page buffer.', 'st_db_page_size', 1,
    'virtuoso_temp_db_pages', 'gauge', 'Pages in the temporary database file.', 'st_db_temp_pages', 1,
    'virtuoso_temp_db_free_pages', 'gauge', 'Free pages in the temporary database file.', 'st_db_temp_free_pages', 1,
    'virtuoso_buffers', 'gauge', 'Page buffers (NumberOfBuffers in virtuoso.ini).', 'st_db_buffers', 1,
    'virtuoso_buffers_used', 'gauge', 'Page buffers holding a database page.', 'st_db_used_buffers', 1,
    'virtuoso_buffers_dirty', 'gauge', 'Page buffers changed since they were last written to disk.', 'st_db_dirty_buffers', 1,
    'virtuoso_buffers_wired', 'gauge', 'Page buffers wired down (in use by a thread).', 'st_db_wired_buffers', 1,
    'virtuoso_disk_reads_total', 'counter', 'Database pages read from disk.', 'disk_reads', 1,
    'virtuoso_disk_read_seconds_total', 'counter', 'Time spent reading database pages from disk.', 'read_block_usec', 1000000,
    'virtuoso_disk_writes_total', 'counter', 'Database pages written to disk.', 'disk_writess', 1,
    'virtuoso_disk_write_seconds_total', 'counter', 'Time spent writing database pages to disk.', 'write_block_usec', 1000000,
    'virtuoso_read_ahead_pages_total', 'counter', 'Database pages read from disk ahead of use.', 'ra_pages', 1,
    'virtuoso_buffer_read_waits_total', 'counter', 'Times a thread waited for a page being read from disk.', 'tc_read_wait', 1,
    'virtuoso_buffer_write_waits_total', 'counter', 'Times a thread waited for a page being written to disk.', 'tc_write_wait', 1,
    'virtuoso_checkpoint_remap_pages', 'gauge', 'Pages remapped since the last checkpoint.', 'st_chkp_remap_pages', 1,
    'virtuoso_clients', 'gauge', 'Connected SQL clients.', 'st_cli_n_current_connections', 1,
    'virtuoso_client_connects_total', 'counter', 'SQL client connections made.', 'st_cli_connects', 1,
    'virtuoso_threads_running', 'gauge', 'Threads running a client request.', 'thr_cli_running', 1,
    'virtuoso_threads_waiting', 'gauge', 'Threads waiting for a lock.', 'thr_cli_waiting', 1,
    'virtuoso_threads', 'gauge', 'Threads of the server.', 'thr_thread_num_total', 1,
    'virtuoso_lock_waits_total', 'counter', 'Times a transaction waited for a lock.', 'lock_waits', 1,
    'virtuoso_lock_deadlocks_total', 'counter', 'Deadlocks, after which a transaction was rolled back.', 'lock_deadlocks', 1,
    'virtuoso_lock_killed_total', 'counter', 'Transactions killed by force.', 'lock_killed_by_force', 1,
    'virtuoso_http_threads', 'gauge', 'HTTP worker threads (MaxClientConnections in [HTTPServer]).', 'st_cli_n_http_threads', 1,
    'virtuoso_http_requests_total', 'counter', 'HTTP requests received.', 'tws_requests', 1,
    'virtuoso_http_bad_requests_total', 'counter', 'HTTP requests that could not be parsed.', 'tws_bad_request', 1,
    'virtuoso_http_queued_total', 'counter', 'HTTP connections queued because all HTTP threads were busy.', 'tws_accept_queued', 1,
    'virtuoso_query_memory_bytes', 'gauge', 'Memory in large allocations by queries.', 'mp_large_in_use', 1,
    'virtuoso_system_memory_bytes', 'gauge', 'Memory of the system that the server runs on.', 'st_sys_ram', 1
  );

  -- Updates the st_* statistics, which are otherwise only updated by status
  -- reports. Its report goes to the result set, which is dropped.
  status ('');

  ses := string_output ();
  for (i := 0; i < length (stats); i := i + 5)
  {
    -- Skip statistics that this version of Virtuoso doesn't have.
    v := null;
    {
      declare exit handler for sqlstate '*' { v := null; };
      v := sys_stat (stats[i + 3]);
    }
    if (v is not null)
    {
      http (sprintf ('# HELP %s %s\n# TYPE %s %s\n', stats[i], stats[i + 2], stats[i], stats[i + 1]), ses);
      -- Not %d, which is 32 bits.
      if (stats[i + 4] = 1)
        http (sprintf ('%s %s\n', stats[i], cast (v as varchar)), ses);
      else
        http (sprintf ('%s %.6f\n', stats[i], cast (v as double precision) / stats[i + 4]), ses);
    }
  }

  -- User and system CPU time, in milliseconds.
  ru := getrusage ();
  http ('# HELP virtuoso_cpu_seconds_total CPU time used by the server.\n# TYPE virtuoso_cpu_seconds_total counter\n', ses);
  http (sprintf ('virtuoso_cpu_seconds_total{mode="user"} %.3f\n', ru[0] / 1000.0), ses);
  http (sprintf ('virtuoso_cpu_seconds_total{mode="system"} %.3f\n', ru[1] / 1000.0), ses);

  -- The start time is only known to the minute, in local time.
  http ('# HELP virtuoso_uptime_seconds Time since the server started (to the minute).\n# TYPE virtuoso_uptime_seconds gauge\n', ses);
  http (sprintf ('virtuoso_uptime_seconds %d\n', datediff ('second',
    stringdate (sprintf ('%d-%d-%d %d:%d',
      sys_stat ('st_started_since_year'), sys_stat ('st_started_since_month'),
      sys_stat ('st_started_since_day'), sys_stat ('st_started_since_hour'),
      sys_stat ('st_started_since_minute'))),
    now ())), ses);

  http ('# HELP virtuoso_info Version of the server.\n# TYPE virtuoso_info gauge\n', ses);
  http (sprintf ('virtuoso_info{version="%s"} 1\n', sys_stat ('st_dbms_ver')), ses);

  return string_output_string (ses);
};

-- Called for {{ virtuoso_metrics_path }}.
create procedure WS.{{ virtuoso_metrics_user }}.METRICS () __soap_http 'text/plain; version=0.0.4'
{
  http (DB.DBA.ICOS_METRICS ());
  -- Otherwise the return value is added to the response.
  return '';
};

-- Creating a procedure drops its grants.
grant execute on DB.DBA.ICOS_METRICS to {{ virtuoso_metrics_user }};
grant execute on WS.{{ virtuoso_metrics_user }}.METRICS to {{ virtuoso_metrics_user }};

DB.DBA.VHOST_DEFINE (
  lpath => '{{ virtuoso_metrics_path }}',
  ppath => '/SOAP/Http/METRICS',
  soap_user => '{{ virtuoso_metrics_user }}');
