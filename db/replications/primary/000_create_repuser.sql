\set QUIET on
BEGIN;
SELECT set_config('app.rep_user', :'rep_user', true),
       set_config('app.rep_password', :'rep_password', true);

DO $$
DECLARE
    v_user text := current_setting('app.rep_user', true);
    v_pass text := current_setting('app.rep_password', true);
BEGIN
    IF v_user IS NULL OR btrim(v_user) = '' THEN
        RAISE EXCEPTION 'REPLICATION_USER must not be empty';
    END IF;
    IF v_pass IS NULL OR btrim(v_pass) = '' THEN
        RAISE EXCEPTION 'REPLICATION_PASSWORD must not be empty';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = v_user) THEN
        EXECUTE format('CREATE ROLE %I WITH LOGIN REPLICATION PASSWORD %L', v_user, v_pass);
    ELSE
        EXECUTE format('ALTER ROLE %I WITH LOGIN REPLICATION PASSWORD %L', v_user, v_pass);
    END IF;

    EXECUTE format('REVOKE CONNECT ON DATABASE %I FROM PUBLIC', current_database());
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO %I', current_database(), current_user);
END
$$;
COMMIT;
\set QUIET off
