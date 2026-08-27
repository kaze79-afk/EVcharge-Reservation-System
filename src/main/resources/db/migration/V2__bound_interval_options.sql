-- Limit the input rows before testing occupancy and restrictions. The public horizon
-- remains mandatory even if the supplied range is wider.
CREATE FUNCTION ev_mvp.interval_options(p_charger bigint, p_as_of timestamptz,
                                         p_from timestamptz, p_until timestamptz)
RETURNS TABLE(interval_id bigint, starts_at timestamptz, occupancy text,
              sales_paused boolean, service_blocked boolean, can_hold boolean)
LANGUAGE sql STABLE SET search_path = ev_mvp, pg_catalog AS $query$
  WITH inventory AS (
    SELECT i.id, i.starts_at, s.state AS station_state, c.state AS charger_state,
      h.tick IS NOT NULL AS selected, b.paused, b.blocked,
      CASE WHEN a.state='BOOKED' THEN 'BOOKED'
           WHEN a.state='ON_HOLD' AND r.state='ON_HOLD' AND r.expires_at>p_as_of THEN 'ON_HOLD'
           ELSE 'FREE' END AS occ
    FROM availability_interval i
    JOIN charger c ON c.id=i.charger_id
    JOIN station s ON s.id=c.station_id
    LEFT JOIN charger_hours h ON h.charger_id=c.id AND h.tick=i.tick
    LEFT JOIN reservation_item a ON a.interval_id=i.id AND a.state IN ('ON_HOLD','BOOKED')
    LEFT JOIN reservation r ON r.id=a.reservation_id
    CROSS JOIN LATERAL (
      SELECT coalesce(bool_or(x.kind='PAUSE_SALES'),false) AS paused,
             coalesce(bool_or(x.kind IN ('MAINTENANCE','OUTAGE')),false) AS blocked
      FROM restriction x
      WHERE x.station_id=s.id AND (x.charger_id IS NULL OR x.charger_id=c.id)
        AND x.lifted_at IS NULL AND x.from_at<i.starts_at+interval '30 min'
        AND (x.until_at IS NULL OR x.until_at>i.starts_at)
    ) b
    WHERE i.charger_id=p_charger AND i.starts_at>=p_from AND i.starts_at<p_until
      AND i.local_day>=(p_as_of AT TIME ZONE 'Asia/Kolkata')::date
      AND i.local_day<(p_as_of AT TIME ZONE 'Asia/Kolkata')::date+7
  )
  SELECT id, starts_at, occ, paused, blocked,
    (station_state='ACTIVE' AND charger_state='ACTIVE' AND selected
     AND NOT paused AND NOT blocked AND occ='FREE' AND starts_at>=p_as_of+interval '5 min')
  FROM inventory
$query$;

-- Keep the original signature for hold_slots and existing callers.
CREATE OR REPLACE FUNCTION ev_mvp.interval_options(p_charger bigint, p_as_of timestamptz)
RETURNS TABLE(interval_id bigint, starts_at timestamptz, occupancy text,
              sales_paused boolean, service_blocked boolean, can_hold boolean)
LANGUAGE sql STABLE SET search_path = ev_mvp, pg_catalog AS $query$
  SELECT * FROM ev_mvp.interval_options(p_charger, p_as_of, '-infinity', 'infinity')
$query$;
