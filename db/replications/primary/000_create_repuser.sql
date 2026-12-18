DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'repuser') THEN
        CREATE ROLE repuser WITH LOGIN REPLICATION PASSWORD 'rep_pass';
    END IF;
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO repuser', current_database());
END
$$;
