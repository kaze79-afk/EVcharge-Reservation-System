-- Operator-only, read-only backlog snapshot. Timestamps are oldest eligible work.
with today as (
    select (statement_timestamp() at time zone 'Asia/Kolkata')::date as day
), backlog(job, due) as (
    select 'hold expiry', expires_at from ev_mvp.reservation where state='ON_HOLD'
    union all
    select 'elapsed', a.starts_at+interval '30 minutes'
    from ev_mvp.reservation_item i join ev_mvp.availability_interval a on a.id=i.interval_id
    where i.state='BOOKED'
    union all
    select 'payment lookup', next_check_at from ev_mvp.payment_order
    where payment_state in ('PENDING','UNKNOWN','REVIEW')
    union all
    select 'return delivery', greatest(next_run_at,lease_until) from ev_mvp.outbox where done_at is null
    union all
    select 'payment review', next_check_at from ev_mvp.payment_order where payment_state='REVIEW'
    union all
    select 'refund review', next_check_at from ev_mvp.refund where state='REVIEW'
    union all
    select 'gateway review evidence', received_at from ev_mvp.gateway_event where outcome='REVIEW'
    union all
    select 'interruption evidence', interrupted_at from ev_mvp.reservation_item where interrupted_at is not null
    union all
    select 'unused interval', a.local_day::timestamp at time zone 'Asia/Kolkata'
    from ev_mvp.availability_interval a cross join today where a.local_day<today.day
      and not exists (select from ev_mvp.reservation_item i where i.interval_id=a.id)
    union all
    select 'missing grid', today.day::timestamp at time zone 'Asia/Kolkata'
    from ev_mvp.charger c join ev_mvp.station s on s.id=c.station_id cross join today
    left join ev_mvp.availability_interval a on a.charger_id=c.id
        and a.local_day>=today.day and a.local_day<today.day+8
    where c.state='ACTIVE' and s.state='ACTIVE'
    group by c.id,today.day having count(a.id)<384
    union all
    select 'lock wait', query_start from pg_stat_activity
    where datname=current_database() and wait_event_type='Lock'
)
select job, count(*) as due_count, min(due) as oldest_due
from backlog where due<=statement_timestamp() group by job order by job;
