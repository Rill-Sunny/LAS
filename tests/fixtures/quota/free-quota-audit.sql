-- Read in one consistent statement. No row is repaired by this audit.
SELECT s.activity_session_id, a.status AS activity_status, s.status AS session_status,
       s.capacity AS capacity, q.capacity AS quota_capacity, q.remaining,
       COALESCE(r.active_count,0) AS active_count, COALESCE(r.cancelled_count,0) AS cancelled_count,
       CASE
         WHEN q.session_id IS NOT NULL THEN
           IF(q.capacity=s.capacity AND q.remaining=s.capacity-COALESCE(r.active_count,0), 'OK','ISOLATE_MISMATCH')
         WHEN COALESCE(r.active_count,0)>0 THEN 'ISOLATE_ACTIVE'
         WHEN a.status='PUBLISHED' AND s.status='SCHEDULED' AND s.capacity>0 THEN 'SAFE_MISSING'
         ELSE 'INACTIVE'
       END AS classification
FROM activity_session s JOIN activity a ON a.activity_id=s.activity_id
LEFT JOIN free_session_quota q ON q.session_id=s.activity_session_id
LEFT JOIN (
  SELECT session_id, SUM(status='ACTIVE') AS active_count, SUM(status='CANCELLED') AS cancelled_count
  FROM free_reservation GROUP BY session_id
) r ON r.session_id=s.activity_session_id
WHERE a.type='FREE'
ORDER BY s.activity_session_id;
