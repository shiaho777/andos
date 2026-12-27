CREATE PERFETTO TABLE panel_gaps AS
WITH source(swipe, start_ns, end_ns, swap_ns) AS (VALUES {rows}),
clocks AS (
  SELECT ts - clock_value AS delta FROM clock_snapshot WHERE clock_name = 'MONOTONIC'
  ORDER BY ts LIMIT 1
)
SELECT start_ns + delta AS ts, end_ns - start_ns AS dur, swipe, start_ns, end_ns,
       MAX(start_ns, swap_ns) + delta AS queued_ts
FROM source CROSS JOIN clocks
WHERE start_ns + delta >= trace_start() AND end_ns + delta <= trace_end()
ORDER BY ts;

CREATE PERFETTO TABLE frame_states AS
SELECT s.ts, s.dur, s.utid, s.state, t.tid, t.name AS thread
FROM thread_state s JOIN thread t USING (utid)
WHERE s.dur > 0 AND (t.tid IN ({tids}) OR t.name GLOB 'kswapd*' OR
      t.name IN ('iosurface-reap', 'display-swap', 'm2v-submit', 'm2v-complete', 'gpu-service', 'reims-vgpu.wind'))
ORDER BY s.utid, s.ts;

CREATE VIRTUAL TABLE gap_states USING SPAN_JOIN(panel_gaps, frame_states PARTITIONED utid);

WITH clipped AS (
  SELECT *, MAX(0, ts + dur - MAX(ts, queued_ts)) AS after_swap FROM gap_states
)
SELECT swipe, start_ns, end_ns, thread, tid, ROUND((end_ns - start_ns) / 1e6, 3) AS gap_ms,
       ROUND(SUM(CASE WHEN state = 'Running' THEN dur ELSE 0 END) / 1e6, 3) AS ran_ms,
       ROUND(SUM(CASE WHEN state IN ('R', 'R+') THEN dur ELSE 0 END) / 1e6, 3) AS runnable_ms,
       ROUND(MAX(CASE WHEN state IN ('R', 'R+') THEN dur ELSE 0 END) / 1e6, 3) AS max_ready_ms,
       ROUND(SUM(CASE WHEN state = 'S' THEN dur ELSE 0 END) / 1e6, 3) AS sleep_ms,
       ROUND(SUM(CASE WHEN state GLOB 'D*' THEN dur ELSE 0 END) / 1e6, 3) AS uninterruptible_ms,
       ROUND(SUM(dur) / 1e6, 3) AS covered_ms,
       ROUND(SUM(after_swap) / 1e6, 3) AS after_swap_covered_ms,
       ROUND(SUM(after_swap * (state IN ('R', 'R+'))) / 1e6, 3) AS after_swap_runnable_ms,
       ROUND(MAX(after_swap * (state = 'R+')) / 1e6, 3) AS after_swap_max_preempted_ms,
       ROUND(MAX(after_swap * (state = 'R')) / 1e6, 3) AS after_swap_max_runnable_ms,
       ROUND(SUM(after_swap * (state = 'Running')) / 1e6, 3) AS after_swap_running_ms
FROM clipped
GROUP BY start_ns, utid
ORDER BY start_ns, tid;
