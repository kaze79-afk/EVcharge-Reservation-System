-- EVCharge verified MVP baseline | PostgreSQL reference schema for an empty development database.
-- Use an isolated database. No existing table is dropped. All money is INR paise.
-- Identity IDs are internal. Authorize every resource even if using opaque public IDs.
BEGIN;
CREATE SCHEMA ev_mvp;
SET LOCAL search_path TO ev_mvp, pg_catalog;

CREATE TABLE app_user (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  email text NOT NULL CHECK (btrim(email) <> ''),
  password_hash text NOT NULL,
  display_name text NOT NULL,
  phone text,
  verified_at timestamptz,
  disabled_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE UNIQUE INDEX normalized_email ON app_user (lower(btrim(email)));
CREATE TABLE user_role (
  user_id bigint REFERENCES app_user,
  role text CHECK (role IN ('DRIVER','STATION_OWNER','ADMIN')),
  PRIMARY KEY (user_id,role)
);
CREATE TABLE refresh_session (
  id uuid PRIMARY KEY,
  user_id bigint NOT NULL REFERENCES app_user,
  family_id uuid NOT NULL, token_hash text UNIQUE NOT NULL,
  expires_at timestamptz NOT NULL, revoked_at timestamptz,
  replaced_by uuid REFERENCES refresh_session
);
CREATE INDEX user_sessions ON refresh_session(user_id);
CREATE INDEX refresh_families ON refresh_session(family_id);
CREATE TABLE email_verification (
  token_hash text PRIMARY KEY, user_id bigint NOT NULL REFERENCES app_user,
  expires_at timestamptz NOT NULL, used_at timestamptz
);
CREATE TABLE station (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  owner_id bigint NOT NULL REFERENCES app_user, name text NOT NULL,
  address text NOT NULL, locality text NOT NULL, city text NOT NULL,
  pin_code text NOT NULL, support_phone text NOT NULL,
  zone text NOT NULL DEFAULT 'Asia/Kolkata' CHECK (zone='Asia/Kolkata'),
  state text NOT NULL DEFAULT 'DRAFT' CHECK (state IN ('DRAFT','ACTIVE','RETIRING','RETIRED')),
  version bigint NOT NULL DEFAULT 0
);
CREATE INDEX station_owner ON station(owner_id);
CREATE INDEX station_search ON station(lower(city),pin_code) WHERE state='ACTIVE';
CREATE TABLE charger (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  station_id bigint NOT NULL REFERENCES station, physical_code text NOT NULL,
  label text NOT NULL, connector text NOT NULL,
  supply text NOT NULL CHECK(supply IN ('AC','DC')),
  max_kw numeric(8,2) NOT NULL CHECK(max_kw>0),
  fee_paise bigint NOT NULL CHECK(fee_paise>0),
  tariff_paise_per_kwh bigint NOT NULL CHECK(tariff_paise_per_kwh>=0),
  state text NOT NULL DEFAULT 'DRAFT' CHECK (state IN ('DRAFT','ACTIVE','RETIRING','RETIRED')),
  version bigint NOT NULL DEFAULT 0,
  UNIQUE(station_id,physical_code), UNIQUE(station_id,id)
);
-- A tick is an offset of 30 minutes from midnight. 47 ends at next midnight.
CREATE TABLE slot_template (tick smallint PRIMARY KEY CHECK(tick BETWEEN 0 AND 47));
INSERT INTO slot_template SELECT generate_series(0,47);
-- One selected daily subset per charger. V1 repeats it every day.
CREATE TABLE charger_hours (
  charger_id bigint REFERENCES charger, tick smallint REFERENCES slot_template,
  PRIMARY KEY(charger_id,tick)
);
-- Generate the full grid. Query charger_hours and restrictions at decision time.
CREATE TABLE availability_interval (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  charger_id bigint NOT NULL REFERENCES charger, local_day date NOT NULL,
  tick smallint NOT NULL REFERENCES slot_template,
  starts_at timestamptz NOT NULL,
  CHECK (starts_at = ((local_day::timestamp + tick * interval '30 min') AT TIME ZONE 'Asia/Kolkata')),
  UNIQUE(charger_id,local_day,tick), UNIQUE(charger_id,starts_at), UNIQUE(id,charger_id)
);
CREATE TABLE restriction (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  station_id bigint NOT NULL REFERENCES station, charger_id bigint,
  FOREIGN KEY(station_id,charger_id) REFERENCES charger(station_id,id),
  kind text NOT NULL CHECK(kind IN ('PAUSE_SALES','MAINTENANCE','OUTAGE')),
  from_at timestamptz NOT NULL, until_at timestamptz,
  reason text NOT NULL, created_by bigint NOT NULL REFERENCES app_user,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(), lifted_at timestamptz,
  version bigint NOT NULL DEFAULT 0,
  CHECK(until_at IS NULL OR from_at<until_at)
);
CREATE INDEX restriction_scope ON restriction(station_id,charger_id,from_at) WHERE lifted_at IS NULL;
CREATE INDEX active_connector ON charger(station_id,connector,max_kw) WHERE state='ACTIVE';
CREATE INDEX calendar_cleanup ON availability_interval(local_day,id);



-- A checkout groups intervals from one charger. The items carry the slot state.
-- Set pay_started_at once, when the single order is committed. Keep it on retries.
CREATE TABLE reservation (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  driver_id bigint NOT NULL REFERENCES app_user,
  charger_id bigint NOT NULL REFERENCES charger,
  held_at timestamptz NOT NULL, first_start timestamptz NOT NULL,
  pay_started_at timestamptz, expires_at timestamptz NOT NULL,
  state text NOT NULL CHECK (state IN ('ON_HOLD','CONVERTED','EXPIRED','CANCELLED')),
  ended_at timestamptz, end_reason text,
  connector text NOT NULL, supply text NOT NULL CHECK(supply IN ('AC','DC')),
  max_kw numeric(8,2) NOT NULL CHECK(max_kw>0),
  tariff_paise_per_kwh bigint NOT NULL CHECK(tariff_paise_per_kwh>=0),
  accepted_version bigint NOT NULL,
  CHECK(first_start>=held_at+interval '5 minutes'),
  CHECK(pay_started_at IS NULL OR (pay_started_at>=held_at AND pay_started_at<held_at+interval '5 minutes')),
  CHECK(expires_at=least(first_start,greatest(held_at+interval '5 minutes',pay_started_at+interval '2 minutes'))),
  CHECK((state='ON_HOLD')=(ended_at IS NULL)),
  CHECK(state<>'CONVERTED' OR pay_started_at IS NOT NULL),
  UNIQUE(id,charger_id), UNIQUE(id,pay_started_at)
);
CREATE INDEX reservation_due ON reservation(expires_at) WHERE state='ON_HOLD';
CREATE INDEX driver_history ON reservation(driver_id,held_at DESC);
CREATE INDEX charger_holds ON reservation(charger_id,state,expires_at);
CREATE TABLE reservation_item (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  reservation_id bigint NOT NULL, interval_id bigint NOT NULL, charger_id bigint NOT NULL,
  FOREIGN KEY(reservation_id,charger_id) REFERENCES reservation(id,charger_id),
  FOREIGN KEY(interval_id,charger_id) REFERENCES availability_interval(id,charger_id),
  fee_paise bigint NOT NULL CHECK(fee_paise>0),
  state text NOT NULL CHECK(state IN ('ON_HOLD','BOOKED','EXPIRED','CANCELLED','ELAPSED')),
  booked_at timestamptz, ended_at timestamptz, end_reason text, interrupted_at timestamptz,
  CHECK((state IN ('ON_HOLD','BOOKED'))=(ended_at IS NULL)),
  CHECK(state NOT IN ('BOOKED','ELAPSED') OR booked_at IS NOT NULL),
  CHECK(state NOT IN ('ON_HOLD','EXPIRED') OR booked_at IS NULL),
  UNIQUE(reservation_id,interval_id), UNIQUE(id,reservation_id,fee_paise)
);
CREATE UNIQUE INDEX one_live_claim ON reservation_item(interval_id)
  WHERE state IN ('ON_HOLD','BOOKED');
CREATE INDEX interval_history ON reservation_item(interval_id);

-- One order and one logical gateway payment per checkout. Use the same merchant_ref
-- to retry a request whose response was lost. A final decline ends this checkout.
CREATE TABLE payment_order (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  reservation_id bigint NOT NULL UNIQUE, created_at timestamptz NOT NULL,
  FOREIGN KEY(reservation_id,created_at) REFERENCES reservation(id,pay_started_at),
  merchant_ref uuid UNIQUE NOT NULL DEFAULT gen_random_uuid(),
  total_paise bigint NOT NULL CHECK(total_paise>0),
  currency text NOT NULL DEFAULT 'INR' CHECK(currency='INR'),
  payment_state text NOT NULL CHECK(payment_state IN ('PENDING','UNKNOWN','FAILED','PAID','REVIEW')),
  gateway_payment_id text UNIQUE, paid_at timestamptz, paid_paise bigint, next_check_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  CHECK((payment_state='PAID')=(paid_at IS NOT NULL)),
  CHECK((payment_state='PAID')=(paid_paise IS NOT NULL)),
  CHECK(payment_state<>'PAID' OR (gateway_payment_id IS NOT NULL AND paid_paise=total_paise)),
  UNIQUE(id,reservation_id)
);
CREATE INDEX orders_due ON payment_order(next_check_at)
  WHERE payment_state IN ('PENDING','UNKNOWN','REVIEW');
CREATE INDEX cash_in ON payment_order(paid_at) WHERE payment_state='PAID';

-- reservation_id on refund proves that the item and order belong together.
-- One refund covers the full quoted fee of one item.
CREATE TABLE refund (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  order_id bigint NOT NULL, item_id bigint NOT NULL, reservation_id bigint NOT NULL,
  amount_paise bigint NOT NULL,
  FOREIGN KEY(order_id,reservation_id) REFERENCES payment_order(id,reservation_id),
  FOREIGN KEY(item_id,reservation_id,amount_paise) REFERENCES reservation_item(id,reservation_id,fee_paise),
  UNIQUE(order_id,item_id), merchant_ref uuid UNIQUE NOT NULL DEFAULT gen_random_uuid(),
  gateway_refund_id text UNIQUE, reason text NOT NULL,
  state text NOT NULL CHECK(state IN ('PENDING','UNKNOWN','SUCCEEDED','REVIEW')),
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(), next_check_at timestamptz NOT NULL DEFAULT clock_timestamp(), succeeded_at timestamptz,
  CHECK((state='SUCCEEDED')=(succeeded_at IS NOT NULL))
);
CREATE INDEX refund_due ON refund(next_check_at) WHERE state<>'SUCCEEDED';
CREATE INDEX refunds_by_item ON refund(item_id);
CREATE INDEX cash_out ON refund(succeeded_at) WHERE state='SUCCEEDED';
-- A refund and its dispatch work are created in the same transaction.
CREATE TABLE outbox (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, refund_id bigint UNIQUE NOT NULL REFERENCES refund,
  next_run_at timestamptz NOT NULL DEFAULT clock_timestamp(), lease_token uuid, lease_until timestamptz,
  CHECK ((lease_token IS NULL)=(lease_until IS NULL)),
  tries integer NOT NULL DEFAULT 0, done_at timestamptz, last_error text
);
CREATE INDEX outbox_due ON outbox(next_run_at,id) WHERE done_at IS NULL;

-- Call inside the cancellation or late-capture transaction after the inventory
-- locks, eligibility decision and payment verification. No external I/O here.
CREATE FUNCTION queue_refund(p_order bigint,p_item bigint,p_reason text)
RETURNS boolean LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $body$
DECLARE o payment_order%ROWTYPE; line reservation_item%ROWTYPE; rid bigint;
BEGIN
  SELECT * INTO STRICT line FROM reservation_item WHERE id=p_item FOR UPDATE;
  SELECT * INTO STRICT o FROM payment_order WHERE id=p_order FOR UPDATE;
  IF o.reservation_id<>line.reservation_id OR o.payment_state<>'PAID'
     OR line.state NOT IN ('CANCELLED','EXPIRED') THEN
    RAISE EXCEPTION 'Expected a cancelled or expired item of this paid order';
  END IF;
  INSERT INTO refund(order_id,item_id,reservation_id,amount_paise,reason,state,next_check_at)
    VALUES(o.id,line.id,line.reservation_id,line.fee_paise,p_reason,'PENDING',clock_timestamp()+interval '10 seconds')
    ON CONFLICT(order_id,item_id) DO NOTHING RETURNING id INTO rid;
  IF rid IS NULL THEN RETURN false; END IF;
  IF (SELECT sum(amount_paise) FROM refund WHERE order_id=o.id)>o.paid_paise THEN
    RAISE EXCEPTION 'Refund amount would exceed the payment';
  END IF;
  -- AFTER INSERT on refund creates exactly one delivery task.
  RETURN true;
END;
$body$;

-- One customer-facing status per order. Count each paid order exactly once.
CREATE VIEW order_status AS
  WITH totals AS (
    SELECT order_id,
      sum(amount_paise) FILTER(WHERE state='SUCCEEDED') AS returned,
      sum(amount_paise) FILTER(WHERE state<>'SUCCEEDED') AS outstanding,
      bool_or(state='REVIEW') AS needs_review
    FROM refund GROUP BY order_id
  )
  SELECT o.id AS order_id,o.reservation_id,o.payment_state,o.total_paise,
    coalesce(t.returned,0) AS refunded_paise,coalesce(t.outstanding,0) AS outstanding_paise,
    CASE WHEN t.needs_review THEN 'REFUND_REVIEW'
         WHEN t.outstanding>0 THEN 'REFUND_PENDING'
         WHEN t.returned=o.total_paise THEN 'REFUNDED'
         WHEN t.returned>0 THEN 'PARTIALLY_REFUNDED'
         ELSE o.payment_state END AS display_state
  FROM payment_order o LEFT JOIN totals t ON t.order_id=o.id;

CREATE TABLE api_request (
  actor_id bigint REFERENCES app_user, operation text, request_key uuid,
  request_hash text NOT NULL, result_type text, result_id bigint, response_code integer,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  PRIMARY KEY(actor_id,operation,request_key)
);
CREATE TABLE gateway_event (
  event_id text PRIMARY KEY, event_type text NOT NULL, object_ref text NOT NULL,
  body_hash text NOT NULL, received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  outcome text NOT NULL CHECK(outcome IN ('APPLIED','DUPLICATE','REVIEW','IGNORED')),
  detail jsonb NOT NULL DEFAULT '{}'
);
CREATE TABLE audit_event (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, actor_id bigint REFERENCES app_user,
  event_type text NOT NULL, resource_type text NOT NULL, resource_id text NOT NULL,
  occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(), detail jsonb NOT NULL DEFAULT '{}'
);
-- Read model for search and the owner calendar. Supply server time only.
-- p_as_of is a decision clock for present rows, not a historical time-travel query.
-- Recheck under locks and retire expired rows before attempting a new allocation.
CREATE FUNCTION interval_options(p_charger bigint, p_as_of timestamptz)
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
    WHERE i.charger_id=p_charger
      AND i.local_day>=(p_as_of AT TIME ZONE 'Asia/Kolkata')::date
      AND i.local_day<(p_as_of AT TIME ZONE 'Asia/Kolkata')::date+7
  )
  SELECT id, starts_at, occ, paused, blocked,
    (station_state='ACTIVE' AND charger_state='ACTIVE' AND selected
     AND NOT paused AND NOT blocked AND occ='FREE' AND starts_at>=p_as_of+interval '5 min')
  FROM inventory
$query$;

-- Keep the contract in the database as a backstop for application writes.
CREATE INDEX audit_history ON audit_event(resource_type,resource_id,occurred_at DESC);
CREATE INDEX event_lookup ON gateway_event(object_ref,received_at);
CREATE INDEX replay_cleanup ON api_request(created_at);
CREATE FUNCTION guard_lifecycle() RETURNS trigger
LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $fn$
DECLARE r reservation%ROWTYPE; dt timestamptz; actual numeric; n bigint;
BEGIN
 IF TG_TABLE_NAME='availability_interval' THEN
   IF NEW IS DISTINCT FROM OLD THEN RAISE EXCEPTION 'Dated slot identity is immutable'; END IF;
 ELSIF TG_TABLE_NAME='reservation' THEN
   IF NEW.first_start >= (((NEW.held_at AT TIME ZONE 'Asia/Kolkata')::date+7)::timestamp AT TIME ZONE 'Asia/Kolkata') THEN
      RAISE EXCEPTION 'Outside public booking dates'; END IF;
   IF TG_OP='INSERT' THEN
     IF NEW.state<>'ON_HOLD' OR NEW.pay_started_at IS NOT NULL THEN RAISE EXCEPTION 'Start with an unpaid hold'; END IF;
   ELSE
     IF (NEW.id,NEW.driver_id,NEW.charger_id,NEW.held_at,NEW.first_start,NEW.connector,NEW.supply,NEW.max_kw,NEW.tariff_paise_per_kwh,NEW.accepted_version)
       IS DISTINCT FROM (OLD.id,OLD.driver_id,OLD.charger_id,OLD.held_at,OLD.first_start,OLD.connector,OLD.supply,OLD.max_kw,OLD.tariff_paise_per_kwh,OLD.accepted_version)
       OR (OLD.pay_started_at IS NOT NULL AND NEW.pay_started_at IS DISTINCT FROM OLD.pay_started_at)
       OR (OLD.state<>'ON_HOLD' AND NEW IS DISTINCT FROM OLD)
       OR (NEW.state='EXPIRED' AND NEW.ended_at<NEW.expires_at)
       OR (NEW.state='CONVERTED' AND NEW.ended_at>=NEW.expires_at)
       THEN RAISE EXCEPTION 'Invalid hold transition or changed quote'; END IF;
   END IF;
 ELSIF TG_TABLE_NAME='reservation_item' THEN
   IF TG_OP='INSERT' THEN
     SELECT * INTO STRICT r FROM reservation WHERE id=NEW.reservation_id FOR UPDATE;
     SELECT starts_at INTO STRICT dt FROM availability_interval WHERE id=NEW.interval_id;
     IF r.state<>'ON_HOLD' OR r.pay_started_at IS NOT NULL OR NEW.state<>'ON_HOLD'
        OR dt<r.first_start OR (dt AT TIME ZONE 'Asia/Kolkata')::date>=(r.held_at AT TIME ZONE 'Asia/Kolkata')::date+7
       THEN RAISE EXCEPTION 'Invalid item for checkout'; END IF;
   ELSE
     IF (NEW.id,NEW.reservation_id,NEW.interval_id,NEW.charger_id,NEW.fee_paise) IS DISTINCT FROM
        (OLD.id,OLD.reservation_id,OLD.interval_id,OLD.charger_id,OLD.fee_paise)
        OR (OLD.booked_at IS NOT NULL AND NEW.booked_at IS DISTINCT FROM OLD.booked_at)
        OR (OLD.state IN ('CANCELLED','EXPIRED','ELAPSED') AND NEW IS DISTINCT FROM OLD)
        OR (OLD.state='BOOKED' AND NEW.state NOT IN ('BOOKED','ELAPSED','CANCELLED'))
        OR (OLD.state='ON_HOLD' AND NEW.state='ELAPSED')
        OR (OLD.state='ON_HOLD' AND NEW.state='CANCELLED' AND NEW.booked_at IS NOT NULL)
       THEN RAISE EXCEPTION 'Invalid slot transition or changed price'; END IF;
     IF OLD.state='ON_HOLD' AND NEW.state='BOOKED' AND NOT EXISTS(
        SELECT FROM reservation h JOIN payment_order o ON o.reservation_id=h.id
        WHERE h.id=NEW.reservation_id AND h.state='CONVERTED' AND o.payment_state='PAID'
          AND NEW.booked_at>=h.pay_started_at AND NEW.booked_at<h.expires_at)
       THEN RAISE EXCEPTION 'Booking requires timely paid conversion'; END IF;
   END IF;
 ELSIF TG_TABLE_NAME='payment_order' THEN
   IF TG_OP='INSERT' THEN
     SELECT * INTO STRICT r FROM reservation WHERE id=NEW.reservation_id FOR UPDATE;
     SELECT sum(i.fee_paise),count(*),min(a.starts_at) INTO actual,n,dt
       FROM reservation_item i JOIN availability_interval a ON a.id=i.interval_id WHERE i.reservation_id=r.id;
     IF r.state<>'ON_HOLD' OR actual IS DISTINCT FROM NEW.total_paise::numeric OR dt IS DISTINCT FROM r.first_start
       OR EXISTS(SELECT FROM reservation_item WHERE reservation_id=r.id AND state<>'ON_HOLD')
       OR (SELECT max(a.starts_at) FROM reservation_item i JOIN availability_interval a ON a.id=i.interval_id
            WHERE i.reservation_id=r.id)<>dt+(n-1)*interval '30 minutes'
       THEN RAISE EXCEPTION 'Order must cover a complete consecutive checkout at the quoted sum'; END IF;
   ELSE
     IF (NEW.id,NEW.reservation_id,NEW.created_at,NEW.merchant_ref,NEW.total_paise,NEW.currency) IS DISTINCT FROM
        (OLD.id,OLD.reservation_id,OLD.created_at,OLD.merchant_ref,OLD.total_paise,OLD.currency)
        OR (OLD.gateway_payment_id IS NOT NULL AND NEW.gateway_payment_id IS DISTINCT FROM OLD.gateway_payment_id)
        OR (OLD.payment_state='PAID' AND NEW IS DISTINCT FROM OLD)
        OR (OLD.payment_state='FAILED' AND NEW.payment_state NOT IN ('FAILED','REVIEW','PAID'))
       THEN RAISE EXCEPTION 'Immutable order or payment evidence'; END IF;
   END IF;
 ELSIF TG_TABLE_NAME='refund' THEN
   IF TG_OP='INSERT' THEN
     PERFORM 1 FROM reservation_item WHERE id=NEW.item_id AND state IN ('CANCELLED','EXPIRED') FOR UPDATE;
     IF NOT FOUND OR NEW.state<>'PENDING' THEN RAISE EXCEPTION 'Invalid refund item or initial state'; END IF;
     PERFORM 1 FROM payment_order WHERE id=NEW.order_id AND payment_state='PAID' FOR UPDATE;
     IF NOT FOUND THEN RAISE EXCEPTION 'Payment has not been collected'; END IF;
   ELSIF (NEW.id,NEW.order_id,NEW.item_id,NEW.reservation_id,NEW.amount_paise,NEW.merchant_ref,NEW.created_at)
       IS DISTINCT FROM (OLD.id,OLD.order_id,OLD.item_id,OLD.reservation_id,OLD.amount_paise,OLD.merchant_ref,OLD.created_at)
       OR (OLD.gateway_refund_id IS NOT NULL AND NEW.gateway_refund_id IS DISTINCT FROM OLD.gateway_refund_id)
       OR (OLD.state='SUCCEEDED' AND NEW IS DISTINCT FROM OLD)
       THEN RAISE EXCEPTION 'Immutable refund identity or outcome'; END IF;
 END IF;
 RETURN NEW;
END;
$fn$;
CREATE TRIGGER guard_calendar BEFORE UPDATE ON availability_interval FOR EACH ROW EXECUTE FUNCTION guard_lifecycle();
CREATE TRIGGER guard_checkout BEFORE INSERT OR UPDATE ON reservation FOR EACH ROW EXECUTE FUNCTION guard_lifecycle();
CREATE TRIGGER guard_item BEFORE INSERT OR UPDATE ON reservation_item FOR EACH ROW EXECUTE FUNCTION guard_lifecycle();
CREATE TRIGGER guard_order BEFORE INSERT OR UPDATE ON payment_order FOR EACH ROW EXECUTE FUNCTION guard_lifecycle();
CREATE TRIGGER guard_return BEFORE INSERT OR UPDATE ON refund FOR EACH ROW EXECUTE FUNCTION guard_lifecycle();

CREATE FUNCTION enqueue_return() RETURNS trigger LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
BEGIN
 INSERT INTO outbox(refund_id) VALUES(NEW.id);
 RETURN NEW;
END;
$f$;
CREATE TRIGGER refund_task AFTER INSERT ON refund FOR EACH ROW EXECUTE FUNCTION enqueue_return();

-- Check the final transaction result. Intermediate states are allowed during conversion.
CREATE FUNCTION check_group() RETURNS trigger LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE r reservation%ROWTYPE; cnt integer; lo timestamptz; hi timestamptz;
BEGIN
 SELECT * INTO r FROM reservation WHERE id=NEW.id;
 IF NOT FOUND THEN RETURN NULL; END IF;
 SELECT count(*),min(a.starts_at),max(a.starts_at) INTO cnt,lo,hi
   FROM reservation_item i JOIN availability_interval a ON a.id=i.interval_id WHERE i.reservation_id=r.id;
 IF cnt=0 OR lo<>r.first_start OR hi<>lo+(cnt-1)*interval '30 minutes'
   OR (r.pay_started_at IS NOT NULL AND NOT EXISTS(SELECT FROM payment_order WHERE reservation_id=r.id))
   OR (r.state='ON_HOLD' AND NOT EXISTS(SELECT FROM reservation_item WHERE reservation_id=r.id AND state='ON_HOLD'))
   OR (r.state<>'ON_HOLD' AND EXISTS(SELECT FROM reservation_item WHERE reservation_id=r.id AND state='ON_HOLD'))
   OR (r.state='CONVERTED' AND NOT EXISTS(SELECT FROM reservation_item WHERE reservation_id=r.id AND booked_at IS NOT NULL))
   THEN RAISE EXCEPTION 'Inconsistent reservation group %',r.id; END IF;
 RETURN NULL;
END;
$f$;
CREATE CONSTRAINT TRIGGER group_commit AFTER INSERT OR UPDATE ON reservation
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_group();

-- Each paid item must have service or a durable refund. Check on capture and cancellation.
CREATE FUNCTION check_money() RETURNS trigger LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE rid bigint := NEW.reservation_id;
BEGIN
 IF EXISTS(SELECT FROM payment_order o JOIN reservation_item i ON i.reservation_id=o.reservation_id
   WHERE o.reservation_id=rid AND o.payment_state='PAID'
   AND (i.state='ON_HOLD' OR (i.state IN ('EXPIRED','CANCELLED') AND NOT EXISTS
        (SELECT FROM refund f WHERE f.order_id=o.id AND f.item_id=i.id)))) THEN
   RAISE EXCEPTION 'Paid order requires booking or refund for every item'; END IF;
 RETURN NULL;
END;
$f$;
CREATE CONSTRAINT TRIGGER paid_result AFTER INSERT OR UPDATE ON payment_order
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.payment_state='PAID') EXECUTE FUNCTION check_money();
CREATE CONSTRAINT TRIGGER cancellation_result AFTER UPDATE ON reservation_item
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.state='CANCELLED') EXECUTE FUNCTION check_money();
-- All command functions run inside the caller's short READ COMMITTED transaction.
-- The service authenticates, authorizes, claims API keys and verifies provider events.
CREATE FUNCTION fill_calendar(p_charger bigint) RETURNS integer
LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE d date; n integer;
BEGIN
 PERFORM 1 FROM station s JOIN charger c ON c.station_id=s.id
  WHERE c.id=p_charger AND s.state IN ('DRAFT','ACTIVE') FOR SHARE OF s;
 IF NOT FOUND THEN RETURN 0; END IF;
 PERFORM 1 FROM charger WHERE id=p_charger AND state IN ('DRAFT','ACTIVE') FOR SHARE;
 IF NOT FOUND THEN RETURN 0; END IF;
 d:=(clock_timestamp() AT TIME ZONE 'Asia/Kolkata')::date;
 INSERT INTO availability_interval(charger_id,local_day,tick,starts_at)
 SELECT p_charger,d+j,tick,((d+j)::timestamp+tick*interval '30 minutes') AT TIME ZONE 'Asia/Kolkata'
 FROM generate_series(0,7) j CROSS JOIN slot_template ORDER BY j,tick
 ON CONFLICT(charger_id,local_day,tick) DO NOTHING;
 GET DIAGNOSTICS n=ROW_COUNT;
 RETURN n;
END;
$f$;

CREATE FUNCTION lock_checkout(p_id bigint) RETURNS void
LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE cid bigint; sid bigint;
BEGIN
 SELECT r.charger_id,c.station_id INTO STRICT cid,sid FROM reservation r JOIN charger c ON c.id=r.charger_id WHERE r.id=p_id;
 PERFORM 1 FROM station WHERE id=sid FOR SHARE;
 PERFORM 1 FROM charger WHERE id=cid FOR SHARE;
 PERFORM 1 FROM availability_interval a JOIN reservation_item i ON i.interval_id=a.id
  WHERE i.reservation_id=p_id ORDER BY a.id FOR UPDATE OF a;
 PERFORM 1 FROM reservation WHERE id=p_id FOR UPDATE;
 PERFORM 1 FROM reservation_item WHERE reservation_id=p_id ORDER BY id FOR UPDATE;
 PERFORM 1 FROM payment_order WHERE reservation_id=p_id FOR UPDATE;
END;
$f$;

CREATE FUNCTION expire_hold(p_id bigint) RETURNS boolean
LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE t timestamptz;
BEGIN
 PERFORM lock_checkout(p_id);
 t:=clock_timestamp();
 UPDATE reservation SET state='EXPIRED',ended_at=t,end_reason='TIMEOUT'
 WHERE id=p_id AND state='ON_HOLD' AND expires_at<=t;
 IF NOT FOUND THEN RETURN false; END IF;
 UPDATE reservation_item SET state='EXPIRED',ended_at=t,end_reason='TIMEOUT'
 WHERE reservation_id=p_id AND state='ON_HOLD';
 RETURN true;
END;
$f$;

CREATE FUNCTION hold_slots(p_driver bigint,p_charger bigint,p_slots bigint[],p_version bigint) RETURNS bigint
LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE ch charger%ROWTYPE; sid bigint; n integer; lo timestamptz; hi timestamptz; t timestamptz;
 rid bigint; other bigint; locked bigint[];
BEGIN
 PERFORM check_access(p_driver,'DRIVER');
 IF coalesce(cardinality(p_slots),0) NOT BETWEEN 1 AND 336 OR cardinality(p_slots)<>(SELECT count(DISTINCT v) FROM unnest(p_slots) v)
    THEN RAISE EXCEPTION 'Select distinct slots'; END IF;
 SELECT station_id INTO STRICT sid FROM charger WHERE id=p_charger;
 PERFORM 1 FROM station WHERE id=sid AND state='ACTIVE' FOR SHARE;
 IF NOT FOUND THEN RAISE EXCEPTION 'Station closed'; END IF;
 SELECT * INTO STRICT ch FROM charger WHERE id=p_charger AND station_id=sid AND state='ACTIVE' FOR SHARE;
 IF ch.version IS DISTINCT FROM p_version THEN RAISE EXCEPTION 'Quote changed'; END IF;
 -- Acquire all sibling positions of overlapping holds, even when only one was requested.
 SELECT array_agg(DISTINCT v) INTO locked FROM (
   SELECT unnest(p_slots) AS v UNION ALL
   SELECT b.interval_id FROM reservation_item a JOIN reservation_item b USING(reservation_id)
   WHERE a.interval_id=ANY(p_slots) AND a.state='ON_HOLD') x;
 PERFORM 1 FROM availability_interval WHERE charger_id=p_charger AND id=ANY(locked) ORDER BY id FOR UPDATE;
 IF EXISTS(SELECT FROM reservation_item a JOIN reservation_item b USING(reservation_id)
     WHERE a.interval_id=ANY(p_slots) AND a.state='ON_HOLD' AND NOT (b.interval_id=ANY(locked)))
    THEN RAISE EXCEPTION 'Overlapping group changed, retry whole transaction' USING ERRCODE='40001'; END IF;
 FOR other IN SELECT DISTINCT reservation_id FROM reservation_item
    WHERE interval_id=ANY(p_slots) AND state='ON_HOLD' ORDER BY reservation_id LOOP
    PERFORM expire_hold(other);
 END LOOP;
 t:=clock_timestamp();
 SELECT count(*),min(starts_at),max(starts_at) INTO n,lo,hi
  FROM interval_options(p_charger,t) WHERE interval_id=ANY(p_slots) AND can_hold;
 IF n<>cardinality(p_slots) OR hi<>lo+(n-1)*interval '30 min'
   OR EXISTS(SELECT FROM reservation_item WHERE interval_id=ANY(p_slots) AND state IN ('ON_HOLD','BOOKED'))
   THEN RAISE EXCEPTION 'Unavailable or nonconsecutive group'; END IF;
 INSERT INTO reservation(driver_id,charger_id,held_at,first_start,expires_at,state,connector,supply,max_kw,tariff_paise_per_kwh,accepted_version)
 VALUES(p_driver,p_charger,t,lo,t+interval '5 minutes','ON_HOLD',ch.connector,ch.supply,ch.max_kw,ch.tariff_paise_per_kwh,ch.version)
 RETURNING id INTO rid;
 INSERT INTO reservation_item(reservation_id,interval_id,charger_id,fee_paise,state)
 SELECT rid,v,p_charger,ch.fee_paise,'ON_HOLD' FROM unnest(p_slots) v ORDER BY v;
 RETURN rid;
END;
$f$;

-- A pause still permits payment on an existing hold.
CREATE FUNCTION eligible_items(p_id bigint,p_time timestamptz) RETURNS SETOF bigint
LANGUAGE sql STABLE SET search_path=ev_mvp,pg_catalog AS $f$
 SELECT i.id FROM reservation r JOIN reservation_item i ON i.reservation_id=r.id
 JOIN charger c ON c.id=r.charger_id JOIN station s ON s.id=c.station_id
 JOIN availability_interval a ON a.id=i.interval_id
 WHERE r.id=p_id AND r.state='ON_HOLD' AND r.expires_at>p_time AND i.state='ON_HOLD'
   AND c.state IN ('ACTIVE','RETIRING') AND s.state IN ('ACTIVE','RETIRING')
   AND (c.connector,c.supply,c.max_kw)=(r.connector,r.supply,r.max_kw)
   AND a.starts_at>p_time AND a.local_day<(p_time AT TIME ZONE 'Asia/Kolkata')::date+7
   AND NOT EXISTS(SELECT FROM restriction b WHERE b.station_id=s.id AND (b.charger_id IS NULL OR b.charger_id=c.id)
    AND b.lifted_at IS NULL AND b.kind<>'PAUSE_SALES' AND b.from_at<a.starts_at+interval '30 minutes'
    AND (b.until_at IS NULL OR b.until_at>a.starts_at))
$f$;

CREATE FUNCTION start_payment(p_driver bigint,p_id bigint) RETURNS bigint
LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE r reservation%ROWTYPE; t timestamptz; oid bigint;
BEGIN
 PERFORM check_access(p_driver,'DRIVER');
 PERFORM lock_checkout(p_id);
 SELECT * INTO STRICT r FROM reservation WHERE id=p_id AND driver_id=p_driver;
 SELECT id INTO oid FROM payment_order WHERE reservation_id=p_id;
 IF FOUND THEN RETURN oid; END IF;
 t:=clock_timestamp();
 IF r.state<>'ON_HOLD' OR t>=r.expires_at OR r.pay_started_at IS NOT NULL
   OR EXISTS(SELECT FROM reservation_item WHERE reservation_id=p_id AND id NOT IN (SELECT * FROM eligible_items(p_id,t)))
   THEN RAISE EXCEPTION 'Checkout no longer eligible'; END IF;
 UPDATE reservation SET pay_started_at=t,expires_at=least(first_start,greatest(expires_at,t+interval '2 minutes')) WHERE id=p_id;
 INSERT INTO payment_order(reservation_id,created_at,total_paise,payment_state,next_check_at)
 SELECT p_id,t,sum(fee_paise),'PENDING',t+interval '10 seconds' FROM reservation_item WHERE reservation_id=p_id
 RETURNING id INTO oid;
 RETURN oid;
END;
$f$;

-- Only call for authenticated successful captures. Persist REVIEW evidence separately
-- in gateway_event, including conflicting observations for already funded orders.
CREATE FUNCTION apply_capture(p_ref uuid,p_payment text,p_amount bigint,p_currency text,p_paid_at timestamptz)
RETURNS text LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE rid bigint; o payment_order%ROWTYPE; r reservation%ROWTYPE; t timestamptz; ids bigint[]; x bigint;
BEGIN
 SELECT reservation_id INTO STRICT rid FROM payment_order WHERE merchant_ref=p_ref;
 PERFORM lock_checkout(rid);
 SELECT * INTO STRICT o FROM payment_order WHERE reservation_id=rid;
 IF p_amount IS DISTINCT FROM o.total_paise OR p_currency IS DISTINCT FROM o.currency
   OR p_paid_at IS NULL OR coalesce(trim(p_payment),'')=''
   OR (o.gateway_payment_id IS NOT NULL AND o.gateway_payment_id<>p_payment)
   OR EXISTS(SELECT FROM payment_order WHERE gateway_payment_id=p_payment AND id<>o.id) THEN
   UPDATE payment_order SET payment_state='REVIEW' WHERE id=o.id AND payment_state<>'PAID';
   RETURN 'REVIEW';
 END IF;
 IF o.payment_state='PAID' THEN RETURN 'DUPLICATE'; END IF;
 SELECT * INTO STRICT r FROM reservation WHERE id=rid;
 t:=clock_timestamp();
 UPDATE payment_order SET payment_state='PAID',gateway_payment_id=p_payment,paid_at=p_paid_at,paid_paise=p_amount WHERE id=o.id;
 SELECT array_agg(v) INTO ids FROM eligible_items(rid,t) v;
 IF ids IS NOT NULL THEN
   UPDATE reservation SET state='CONVERTED',ended_at=t WHERE id=rid;
   UPDATE reservation_item SET state='BOOKED',booked_at=t WHERE id=ANY(ids);
 ELSIF r.state='ON_HOLD' THEN
   UPDATE reservation SET state=CASE WHEN expires_at<=t THEN 'EXPIRED' ELSE 'CANCELLED' END,ended_at=t,end_reason='NO_ELIGIBLE_ITEMS' WHERE id=rid;
 END IF;
 UPDATE reservation_item SET state=CASE WHEN r.expires_at<=t THEN 'EXPIRED' ELSE 'CANCELLED' END,ended_at=t,end_reason='NO_SERVICE'
 WHERE reservation_id=rid AND state='ON_HOLD';
 FOR x IN SELECT id FROM reservation_item WHERE reservation_id=rid AND state IN ('CANCELLED','EXPIRED') ORDER BY id LOOP
   PERFORM queue_refund(o.id,x,'UNFULFILLED');
 END LOOP;
 RETURN (SELECT display_state FROM order_status WHERE order_id=o.id);
END;
$f$;

-- Caller supplies an already authorised scope. Null range cancels all future items.
CREATE FUNCTION cancel_items(p_id bigint,p_reason text,p_from timestamptz DEFAULT NULL,p_until timestamptz DEFAULT NULL)
RETURNS integer LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE t timestamptz; o payment_order%ROWTYPE; r reservation%ROWTYPE; line record; n integer:=0;
BEGIN
 PERFORM lock_checkout(p_id);
 SELECT * INTO STRICT r FROM reservation WHERE id=p_id;
 SELECT * INTO o FROM payment_order WHERE reservation_id=p_id;
 t:=clock_timestamp();
 IF r.state='ON_HOLD' AND r.expires_at<=t THEN PERFORM expire_hold(p_id); RETURN 0; END IF;
 IF r.pay_started_at IS NULL THEN p_from:=NULL; p_until:=NULL; END IF;
 FOR line IN SELECT i.id FROM reservation_item i JOIN availability_interval a ON a.id=i.interval_id
   WHERE i.reservation_id=p_id AND i.state IN ('ON_HOLD','BOOKED') AND a.starts_at>t
    AND (p_from IS NULL OR a.starts_at+interval '30 minutes'>p_from) AND (p_until IS NULL OR a.starts_at<p_until)
    ORDER BY i.id LOOP
   UPDATE reservation_item SET state='CANCELLED',ended_at=t,end_reason=p_reason WHERE id=line.id;
   IF o.payment_state='PAID' THEN PERFORM queue_refund(o.id,line.id,p_reason); END IF;
   n:=n+1;
 END LOOP;
 UPDATE reservation SET state='CANCELLED',ended_at=t,end_reason=p_reason WHERE id=p_id AND state='ON_HOLD'
   AND NOT EXISTS(SELECT FROM reservation_item WHERE reservation_id=p_id AND state='ON_HOLD');
 RETURN n;
END;
$f$;

CREATE FUNCTION restrict_service(p_owner bigint,p_station bigint,p_charger bigint,p_kind text,p_start timestamptz,p_end timestamptz,p_reason text)
RETURNS bigint LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE rid bigint; bid bigint; t timestamptz;
BEGIN
 PERFORM check_access(p_owner,'STATION_OWNER');
 IF p_charger IS NULL THEN
   PERFORM 1 FROM station WHERE id=p_station AND owner_id=p_owner FOR UPDATE;
 ELSE
   PERFORM 1 FROM station WHERE id=p_station AND owner_id=p_owner FOR SHARE;
 END IF;
 IF NOT FOUND THEN RAISE EXCEPTION 'Station ownership required'; END IF;
 PERFORM 1 FROM charger WHERE station_id=p_station AND (p_charger IS NULL OR id=p_charger) ORDER BY id FOR UPDATE;
 IF p_charger IS NOT NULL AND NOT FOUND THEN RAISE EXCEPTION 'Unknown charger'; END IF;
 INSERT INTO restriction(station_id,charger_id,kind,from_at,until_at,reason,created_by)
 VALUES(p_station,p_charger,p_kind,p_start,p_end,p_reason,p_owner) RETURNING id INTO bid;
 IF p_kind='PAUSE_SALES' THEN RETURN bid; END IF;
 t:=clock_timestamp();
 FOR rid IN SELECT DISTINCT i.reservation_id FROM charger c JOIN availability_interval a ON a.charger_id=c.id
   JOIN reservation_item i ON i.interval_id=a.id WHERE c.station_id=p_station AND (p_charger IS NULL OR c.id=p_charger)
   AND i.state IN ('ON_HOLD','BOOKED') AND a.starts_at+interval '30 minutes'>greatest(t,p_start)
   AND (p_end IS NULL OR (p_end>a.starts_at AND p_end>t)) ORDER BY i.reservation_id LOOP
   PERFORM cancel_items(rid,p_reason,p_start,p_end);
   UPDATE reservation_item i SET interrupted_at=clock_timestamp() FROM availability_interval a
    WHERE i.interval_id=a.id AND i.reservation_id=rid AND i.state='BOOKED' AND a.starts_at<=clock_timestamp()
    AND a.starts_at+interval '30 minutes'>greatest(t,p_start) AND (p_end IS NULL OR p_end>a.starts_at);
 END LOOP;
 RETURN bid;
END;
$f$;

CREATE FUNCTION claim_returns(p_limit integer) RETURNS SETOF outbox
LANGUAGE sql SET search_path=ev_mvp,pg_catalog AS $f$
 WITH batch AS (
   SELECT id FROM outbox WHERE done_at IS NULL AND next_run_at<=statement_timestamp()
     AND (lease_until IS NULL OR lease_until<=statement_timestamp())
   ORDER BY next_run_at,id LIMIT greatest(0,least(coalesce(p_limit,0),100)) FOR UPDATE SKIP LOCKED
 )
 UPDATE outbox w SET lease_token=gen_random_uuid(),lease_until=clock_timestamp()+interval '30 seconds',tries=tries+1
 FROM batch b WHERE w.id=b.id RETURNING w.*
$f$;

CREATE FUNCTION finish_return(p_task bigint,p_token uuid,p_gateway_id text) RETURNS boolean
LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE rid bigint;
BEGIN
 IF coalesce(trim(p_gateway_id),'')='' THEN RAISE EXCEPTION 'Verified refund ID required'; END IF;
 UPDATE outbox SET done_at=clock_timestamp(),lease_token=NULL,lease_until=NULL
 WHERE id=p_task AND lease_token=p_token AND lease_until>clock_timestamp() AND done_at IS NULL RETURNING refund_id INTO rid;
 IF NOT FOUND THEN RETURN false; END IF;
 UPDATE refund SET state='SUCCEEDED',gateway_refund_id=p_gateway_id,succeeded_at=clock_timestamp()
 WHERE id=rid AND state<>'SUCCEEDED';
 IF NOT FOUND AND NOT EXISTS(SELECT FROM refund WHERE id=rid AND gateway_refund_id=p_gateway_id)
   THEN RAISE EXCEPTION 'Conflicting refund evidence'; END IF;
 RETURN true;
END;
$f$;

-- A timeout cannot prove a decline. Only use FAILED after definitive verification.
CREATE FUNCTION record_nonpayment(p_ref uuid,p_state text) RETURNS text
LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE rid bigint; oldstate text;
BEGIN
 IF p_state IS NULL OR p_state NOT IN ('FAILED','UNKNOWN') THEN RAISE EXCEPTION 'Invalid outcome'; END IF;
 SELECT reservation_id INTO STRICT rid FROM payment_order WHERE merchant_ref=p_ref;
 PERFORM lock_checkout(rid);
 SELECT payment_state INTO STRICT oldstate FROM payment_order WHERE reservation_id=rid;
 IF oldstate IN ('PAID','FAILED','REVIEW') THEN RETURN oldstate; END IF;
 UPDATE payment_order SET payment_state=p_state,next_check_at=clock_timestamp()+interval '10 seconds' WHERE reservation_id=rid;
 IF p_state='FAILED' THEN PERFORM cancel_items(rid,'DECLINED'); END IF;
 RETURN p_state;
END;
$f$;

-- Batch maintenance, explicitly invoked by the scheduler. Keep all referenced dates.
CREATE FUNCTION prune_unused_intervals(p_before date,p_limit integer DEFAULT 1000)
RETURNS integer LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE n integer;
BEGIN
 IF p_before IS NULL OR p_before>(clock_timestamp() AT TIME ZONE 'Asia/Kolkata')::date
    OR p_limit IS NULL OR p_limit NOT BETWEEN 1 AND 5000 THEN
    RAISE EXCEPTION 'Specify a past cutoff and bounded batch'; END IF;
 WITH batch AS (
   SELECT a.id FROM availability_interval a WHERE a.local_day<p_before
     AND NOT EXISTS(SELECT FROM reservation_item i WHERE i.interval_id=a.id)
   ORDER BY a.local_day,a.id LIMIT p_limit FOR UPDATE OF a SKIP LOCKED
 )
 DELETE FROM availability_interval a USING batch b WHERE a.id=b.id;
 GET DIAGNOSTICS n=ROW_COUNT;
 RETURN n;
END;
$f$;
CREATE FUNCTION check_access(p_user bigint,p_role text) RETURNS void
LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
BEGIN
 PERFORM 1 FROM app_user WHERE id=p_user AND verified_at IS NOT NULL AND disabled_at IS NULL FOR SHARE;
 IF NOT FOUND THEN RAISE EXCEPTION 'Active verified user required'; END IF;
 PERFORM 1 FROM user_role WHERE user_id=p_user AND role=p_role FOR SHARE;
 IF NOT FOUND THEN RAISE EXCEPTION 'Role required'; END IF;
END;
$f$;
CREATE FUNCTION withdraw_checkout(p_driver bigint,p_id bigint) RETURNS integer
LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
BEGIN
 PERFORM check_access(p_driver,'DRIVER');
 PERFORM lock_checkout(p_id);
 PERFORM 1 FROM reservation WHERE id=p_id AND driver_id=p_driver AND state='ON_HOLD';
 IF NOT FOUND THEN RETURN 0; END IF;
 RETURN cancel_items(p_id,'WITHDRAWN');
END;
$f$;
CREATE FUNCTION cancel_remaining(p_driver bigint,p_id bigint) RETURNS integer
LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
BEGIN
 PERFORM check_access(p_driver,'DRIVER');
 PERFORM lock_checkout(p_id);
 PERFORM 1 FROM reservation WHERE id=p_id AND driver_id=p_driver AND state='CONVERTED';
 IF NOT FOUND THEN RETURN 0; END IF;
 RETURN cancel_items(p_id,'DRIVER');
END;
$f$;

-- Run periodically in small batches. Use the usual lock order for each group.
CREATE INDEX booked_by_interval ON reservation_item(interval_id,reservation_id) WHERE state='BOOKED';
CREATE INDEX interval_by_start ON availability_interval(starts_at,id);
CREATE FUNCTION finish_elapsed(p_id bigint) RETURNS integer
LANGUAGE plpgsql SET search_path=ev_mvp,pg_catalog AS $f$
DECLARE t timestamptz; n integer;
BEGIN
 PERFORM lock_checkout(p_id);
 t:=clock_timestamp();
 UPDATE reservation_item i SET state='ELAPSED',ended_at=t,end_reason='INTERVAL_ENDED'
 FROM availability_interval a WHERE i.interval_id=a.id AND i.reservation_id=p_id
   AND i.state='BOOKED' AND a.starts_at+interval '30 minutes'<=t;
 GET DIAGNOSTICS n=ROW_COUNT;
 RETURN n;
END;
$f$;

COMMIT;
