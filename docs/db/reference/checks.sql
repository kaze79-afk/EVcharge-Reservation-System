-- Run after EVCharge-Final.sql in a fresh disposable development database.
-- This fixture rolls back its rows. PostgreSQL sequences still advance.
-- These checks exercise constraints and sample writes in one session.
BEGIN;
SET LOCAL search_path TO ev_mvp, pg_catalog;
DO $checks$
DECLARE
  owner_user bigint; u1 bigint; u2 bigint; st bigint; c bigint; r1 bigint; r2 bigint;
  ia bigint; ib bigint; ic bigint; xa bigint; xb bigint; xc bigint; y bigint;
  o1 bigint; o2 bigint; attempt_time timestamptz;
  t timestamptz := '2026-12-18 10:00:00+05:30'; n integer;
BEGIN
  INSERT INTO app_user(email,password_hash,display_name) VALUES('a@example.test','fixture','Owner') RETURNING id INTO owner_user;
  INSERT INTO app_user(email,password_hash,display_name) VALUES('b@example.test','fixture','U1') RETURNING id INTO u1;
  INSERT INTO app_user(email,password_hash,display_name) VALUES('c@example.test','fixture','U2') RETURNING id INTO u2;
  INSERT INTO user_role VALUES(owner_user,'STATION_OWNER'),(u1,'DRIVER'),(u2,'DRIVER');
  INSERT INTO station(owner_id,name,address,locality,city,pin_code,support_phone,state)
    VALUES(owner_user,'Test','Test','Test','Test','000000','fixture','ACTIVE') RETURNING id INTO st;
  INSERT INTO charger(station_id,physical_code,label,connector,supply,max_kw,fee_paise,tariff_paise_per_kwh,state)
    VALUES(st,'C1','Bay 1','CCS2','DC',60,5000,1800,'ACTIVE') RETURNING id INTO c;
  INSERT INTO charger_hours SELECT c,tick FROM slot_template;
  FOR i IN 1..2 LOOP
    INSERT INTO availability_interval(charger_id,local_day,tick,starts_at)
    SELECT c,d,tick,(d::timestamp+tick*interval '30 min') AT TIME ZONE 'Asia/Kolkata'
    FROM slot_template CROSS JOIN (SELECT date '2026-12-18'+j AS d FROM generate_series(0,7) j) days
    ON CONFLICT(charger_id,local_day,tick) DO NOTHING;
  END LOOP;
  IF (SELECT count(*) FROM availability_interval WHERE charger_id=c)<>384 OR
     (SELECT count(*) FROM availability_interval WHERE charger_id=c AND local_day<date '2026-12-25')<>336
    THEN RAISE EXCEPTION 'grid duplication or horizon error'; END IF;
  IF (SELECT count(*) FROM interval_options(c,t))<>336 THEN RAISE EXCEPTION 'buffer date leaked'; END IF;
  SELECT id INTO ia FROM availability_interval WHERE charger_id=c AND starts_at=t+interval '2 hours';
  SELECT id INTO ib FROM availability_interval WHERE charger_id=c AND starts_at=t+interval '150 minutes';
  SELECT id INTO ic FROM availability_interval WHERE charger_id=c AND starts_at=t+interval '3 hours';
  -- Checkout at 10:00. Payment starts at 10:04:50. A retry cannot move the deadline.
  INSERT INTO reservation(driver_id,charger_id,state,held_at,expires_at,first_start,connector,supply,max_kw,tariff_paise_per_kwh,accepted_version)
    VALUES(u1,c,'ON_HOLD',t,t+interval '5 min',t+interval '2 hours','CCS2','DC',60,1800,0) RETURNING id INTO r1;
  INSERT INTO reservation_item(reservation_id,interval_id,charger_id,fee_paise,state)
    VALUES(r1,ia,c,5000,'ON_HOLD'),(r1,ib,c,5000,'ON_HOLD'),(r1,ic,c,5000,'ON_HOLD');
  SELECT id INTO xa FROM reservation_item WHERE reservation_id=r1 AND interval_id=ia;
  SELECT id INTO xb FROM reservation_item WHERE reservation_id=r1 AND interval_id=ib;
  SELECT id INTO xc FROM reservation_item WHERE reservation_id=r1 AND interval_id=ic;
  attempt_time:=t+interval '290 sec';
  UPDATE reservation SET pay_started_at=attempt_time,expires_at=least(first_start,greatest(expires_at,attempt_time+interval '2 min'))
    WHERE id=r1 AND state='ON_HOLD' AND pay_started_at IS NULL AND expires_at>attempt_time;
  INSERT INTO payment_order(reservation_id,created_at,total_paise,payment_state)
    SELECT r1,attempt_time,sum(fee_paise),'PENDING' FROM reservation_item WHERE reservation_id=r1 RETURNING id INTO o1;
  UPDATE reservation SET pay_started_at=t+interval '299 sec' WHERE id=r1 AND pay_started_at IS NULL;
  GET DIAGNOSTICS n=ROW_COUNT;
  IF n<>0 OR (SELECT expires_at FROM reservation WHERE id=r1)<>t+interval '410 sec' THEN RAISE EXCEPTION 'extended twice'; END IF;
  IF (SELECT can_hold FROM interval_options(c,t+interval '409 sec') WHERE interval_id=ib) IS DISTINCT FROM false
    OR (SELECT can_hold FROM interval_options(c,t+interval '410 sec') WHERE interval_id=ib) IS DISTINCT FROM true
    THEN RAISE EXCEPTION 'wrong deadline'; END IF;
  BEGIN
    UPDATE payment_order SET payment_state='PAID',gateway_payment_id='bad',paid_at=t,paid_paise=15001 WHERE id=o1;
    RAISE EXCEPTION 'overpayment accepted';
  EXCEPTION WHEN check_violation THEN NULL; END;
  BEGIN
    UPDATE payment_order SET payment_state='PAID',gateway_payment_id='bad',paid_at=t,paid_paise=14999 WHERE id=o1;
    RAISE EXCEPTION 'underpayment accepted';
  EXCEPTION WHEN check_violation THEN NULL; END;
  -- Inline expiry is required before a new live row can fit in the unique index.
  INSERT INTO reservation(driver_id,charger_id,state,held_at,expires_at,first_start,connector,supply,max_kw,tariff_paise_per_kwh,accepted_version)
    VALUES(u2,c,'ON_HOLD',t+interval '411 sec',t+interval '711 sec',t+interval '2 hours','CCS2','DC',60,1800,0) RETURNING id INTO r2;
  BEGIN
    INSERT INTO reservation_item(reservation_id,interval_id,charger_id,fee_paise,state) VALUES(r2,ib,c,5000,'ON_HOLD');
    RAISE EXCEPTION 'second live claim allowed';
  EXCEPTION WHEN unique_violation THEN NULL; END;
  WITH expired AS (
    UPDATE reservation SET state='EXPIRED',ended_at=t+interval '411 sec'
    WHERE id=r1 AND state='ON_HOLD' AND expires_at<=t+interval '411 sec' RETURNING id
  ) UPDATE reservation_item ri SET state='EXPIRED',ended_at=t+interval '411 sec'
    FROM expired e WHERE ri.reservation_id=e.id AND ri.state='ON_HOLD';
  INSERT INTO reservation_item(reservation_id,interval_id,charger_id,fee_paise,state)
    VALUES(r2,ia,c,5000,'ON_HOLD'),(r2,ib,c,5000,'ON_HOLD'),(r2,ic,c,5000,'ON_HOLD');
  UPDATE reservation_item SET state='EXPIRED',ended_at=t+interval '412 sec' WHERE reservation_id=r1 AND state='ON_HOLD';
  GET DIAGNOSTICS n=ROW_COUNT;
  IF n<>0 OR (SELECT count(*) FROM reservation_item WHERE reservation_id=r2 AND state='ON_HOLD')<>3 THEN RAISE EXCEPTION 'stale expiry'; END IF;
  -- U1's capture arrives after release. Return every line, preserving U2.
  UPDATE payment_order SET payment_state='PAID',gateway_payment_id='p1',paid_at=t+interval '409 sec',paid_paise=15000 WHERE id=o1;
  PERFORM queue_refund(o1,id,'late confirmation') FROM reservation_item WHERE reservation_id=r1 ORDER BY id;
  IF (SELECT outstanding_paise FROM order_status WHERE order_id=o1)<>15000 THEN RAISE EXCEPTION 'wrong late return'; END IF;
  -- U2 presses Pay early. Their five-minute limit cannot be shortened.
  attempt_time:=t+interval '430 sec';
  UPDATE reservation SET pay_started_at=attempt_time,expires_at=least(first_start,greatest(expires_at,attempt_time+interval '2 min'))
    WHERE id=r2 AND state='ON_HOLD' AND pay_started_at IS NULL AND expires_at>attempt_time;
  INSERT INTO payment_order(reservation_id,created_at,total_paise,payment_state,gateway_payment_id,paid_at,paid_paise)
    VALUES(r2,attempt_time,15000,'PAID','p2',t+interval '450 sec',15000) RETURNING id INTO o2;
  UPDATE reservation SET state='CONVERTED',ended_at=t+interval '450 sec' WHERE id=r2;
  UPDATE reservation_item SET state='BOOKED',booked_at=t+interval '450 sec' WHERE reservation_id=r2;
  SELECT id INTO y FROM reservation_item WHERE reservation_id=r2 AND interval_id=ib;
  INSERT INTO restriction(station_id,charger_id,kind,from_at,until_at,reason,created_by)
    VALUES(st,c,'PAUSE_SALES',t,t+interval '4 hours','pause',owner_user);
  IF NOT EXISTS(SELECT FROM interval_options(c,t+interval '8 min') WHERE interval_id=ib AND occupancy='BOOKED' AND sales_paused)
    OR NOT EXISTS(SELECT FROM interval_options(c,t+interval '8 min') WHERE starts_at=t+interval '1 hour' AND occupancy='FREE' AND sales_paused AND NOT can_hold)
    THEN RAISE EXCEPTION 'sales pause'; END IF;
  UPDATE reservation_item SET state='CANCELLED',ended_at=t+interval '9 min' WHERE id=y;
  IF NOT queue_refund(o2,y,'owner cancelled') THEN RAISE EXCEPTION 'missing obligation'; END IF;
  IF queue_refund(o2,y,'duplicate') THEN RAISE EXCEPTION 'duplicate refund'; END IF;
  UPDATE refund SET state='SUCCEEDED',succeeded_at=t+interval '10 min' WHERE order_id=o2;
  IF (SELECT display_state FROM order_status WHERE order_id=o2)<>'PARTIALLY_REFUNDED' THEN RAISE EXCEPTION 'partial'; END IF;
  UPDATE reservation_item SET state='CANCELLED',ended_at=t+interval '11 min' WHERE reservation_id=r2 AND state='BOOKED';
  PERFORM queue_refund(o2,id,'all remaining') FROM reservation_item WHERE reservation_id=r2 ORDER BY id;
  IF NOT EXISTS(SELECT FROM order_status WHERE order_id=o2 AND refunded_paise=5000 AND outstanding_paise=10000 AND display_state='REFUND_PENDING')
    OR (SELECT count(*) FROM outbox w JOIN refund f ON f.id=w.refund_id WHERE f.order_id=o2)<>3
    THEN RAISE EXCEPTION 'wrong refund balance'; END IF;
  UPDATE refund SET state='SUCCEEDED',succeeded_at=t+interval '12 min' WHERE order_id=o2 AND state='PENDING';
  IF (SELECT display_state FROM order_status WHERE order_id=o2)<>'REFUNDED' THEN RAISE EXCEPTION 'full'; END IF;
  SET CONSTRAINTS ALL IMMEDIATE;
  RAISE NOTICE 'MVP checks passed';
END;
$checks$;

ROLLBACK;
