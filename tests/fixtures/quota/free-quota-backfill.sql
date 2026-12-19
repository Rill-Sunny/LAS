-- One-time maintenance after the compatible publisher is deployed, with FREE writers paused.
-- Preserve every existing counter, including inconsistent counters requiring manual review.
INSERT INTO free_session_quota(session_id, capacity, remaining)
SELECT s.activity_session_id, s.capacity, s.capacity
FROM activity_session s
JOIN activity a ON a.activity_id = s.activity_id
LEFT JOIN free_session_quota q ON q.session_id = s.activity_session_id
WHERE a.type = 'FREE' AND a.status = 'PUBLISHED' AND s.status = 'SCHEDULED' AND s.capacity > 0
  AND q.session_id IS NULL
  AND NOT EXISTS (SELECT 1 FROM free_reservation r
                  WHERE r.session_id = s.activity_session_id AND r.status = 'ACTIVE')
ORDER BY s.activity_session_id;
