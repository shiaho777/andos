SELECT t.name AS thread, t.tid, s.state, COUNT(*) AS samples,
       ROUND(AVG(s.dur) / 1e3, 1) AS mean_us,
       ROUND(PERCENTILE(s.dur, 95) / 1e3, 1) AS p95_us,
       ROUND(PERCENTILE(s.dur, 99) / 1e3, 1) AS p99_us,
       ROUND(MAX(s.dur) / 1e3, 1) AS max_us,
       SUM(s.dur >= 1000000) AS over_1ms,
       SUM(s.dur >= 4000000) AS over_4ms
FROM thread_state s JOIN thread t USING (utid) JOIN process p USING (upid)
WHERE s.dur > 0 AND s.state IN ('R', 'R+', 'Running')
  AND (t.name IN ('m2v-submit', 'm2v-complete', 'gpu-service', 'reims-vgpu.wind', 'display-link-rx',
                  'SpringBoard', 'backboardd', 'iosurface-reap', 'display-swap') OR (t.name = 'surfaceflinger' AND t.tid = p.pid))
GROUP BY s.utid, s.state
ORDER BY thread, tid, s.state;

SELECT t.name AS thread, t.tid, p.pid, s.priority, COUNT(*) AS slices,
       ROUND(SUM(s.dur) / 1e6, 3) AS run_ms,
       ROUND(MAX(s.dur) / 1e6, 3) AS longest_run_ms
FROM sched s JOIN thread t USING (utid) JOIN process p USING (upid)
WHERE s.dur > 0 AND ((t.name = 'SpringBoard' AND t.tid = p.pid)
                 OR t.name IN ('backboardd', 'm2v-submit', 'm2v-complete', 'gpu-service', 'iosurface-reap', 'display-swap'))
GROUP BY s.utid, s.priority
ORDER BY run_ms DESC;

WITH yields AS (
  SELECT s.utid, s.cpu, s.ts + s.dur AS ts
  FROM sched s JOIN thread t USING (utid)
  WHERE t.name = 'm2v-submit' AND s.end_state = 'R+' AND s.dur > 0
)
SELECT next_thread.name AS ran_next, next.priority, COUNT(*) AS switches,
       ROUND(PERCENTILE(wait.dur, 95) / 1e3, 1) AS submit_p95_us,
       SUM(wait.dur >= 4000000) AS submit_over_4ms
FROM yields y
JOIN sched next ON next.cpu = y.cpu AND next.ts = y.ts
JOIN thread next_thread ON next_thread.utid = next.utid
JOIN thread_state wait ON wait.utid = y.utid AND wait.ts = y.ts
WHERE wait.state = 'R+' AND wait.dur > 0
GROUP BY next_thread.name, next.priority
ORDER BY switches DESC LIMIT 12;

SELECT layer_name, present_type, jank_type, COUNT(*) AS frames
FROM actual_frame_timeline_slice
WHERE layer_name GLOB '*iDroid panel*' AND dur > 0
GROUP BY layer_name, present_type, jank_type
ORDER BY frames DESC;

SELECT a.present_type, a.jank_type, COUNT(*) AS display_frames
FROM actual_frame_timeline_slice a JOIN process p USING (upid)
WHERE a.layer_name IS NULL AND a.dur > 0 AND p.name = '/system/bin/surfaceflinger'
GROUP BY a.present_type, a.jank_type
ORDER BY display_frames DESC;

WITH waits AS (
  SELECT w.id, t.name AS thread, t.tid, w.ts, w.dur, w.state,
         ROW_NUMBER() OVER (PARTITION BY t.name, w.state ORDER BY w.dur DESC) AS rank
  FROM thread_state w JOIN thread t USING (utid) JOIN process p USING (upid)
  WHERE w.state IN ('R', 'R+') AND w.dur >= 4000000 AND
        (t.name IN ('m2v-submit', 'm2v-complete', 'gpu-service', 'reims-vgpu.wind') OR
         (t.name = 'SpringBoard' AND t.tid = p.pid))
), activity AS MATERIALIZED (
  SELECT s.ts, s.ts + s.dur AS end_ts, t.name
  FROM sched s JOIN thread t USING (utid)
  WHERE s.dur > 0 AND (t.name GLOB 'kswapd*' OR t.name GLOB 'rvg-lane-*' OR t.name IN ('yes', 'iosurface-reap'))
), overlap AS (
  SELECT w.id, a.name, MIN(w.ts + w.dur, a.end_ts) - MAX(w.ts, a.ts) AS ns
  FROM waits w JOIN activity a ON a.ts < w.ts + w.dur AND a.end_ts > w.ts
  WHERE w.rank <= 3
)
SELECT w.thread, w.tid, w.state, w.ts, ROUND(w.dur / 1e6, 3) AS wait_ms,
       ROUND(SUM(CASE WHEN o.name GLOB 'kswapd*' THEN ns ELSE 0 END) / 1e6, 3) AS reclaim_cpu_ms,
       ROUND(SUM(CASE WHEN o.name = 'iosurface-reap' THEN ns ELSE 0 END) / 1e6, 3) AS surface_cpu_ms,
       ROUND(SUM(CASE WHEN o.name GLOB 'rvg-lane-*' THEN ns ELSE 0 END) / 1e6, 3) AS decode_cpu_ms,
       ROUND(SUM(CASE WHEN o.name = 'yes' THEN ns ELSE 0 END) / 1e6, 3) AS stress_cpu_ms
FROM waits w LEFT JOIN overlap o ON o.id = w.id WHERE w.rank <= 3
GROUP BY w.id ORDER BY wait_ms DESC;

SELECT name, SUM(value) AS lost
FROM stats
WHERE severity = 'data_loss' AND value > 0
GROUP BY name;
