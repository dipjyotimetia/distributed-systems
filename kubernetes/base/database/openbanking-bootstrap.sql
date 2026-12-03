-- Run as a superuser once per startup (Compose: the openbanking-schema service;
-- Kubernetes: the banking-service-db-bootstrap job). Creates the openbanking_service_user login role and makes
-- it the owner of the openbanking schema and everything in it. The role is not a
-- superuser, cannot create databases or roles, and has no grants on any other
-- service's schema. The service creates its own tables at startup as that role.
\set ON_ERROR_STOP on
SELECT format('CREATE ROLE openbanking_service_user LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L', :'openbanking_password')
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'openbanking_service_user') \gexec
SELECT format('ALTER ROLE openbanking_service_user LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L', :'openbanking_password') \gexec

CREATE SCHEMA IF NOT EXISTS openbanking AUTHORIZATION openbanking_service_user;
ALTER SCHEMA openbanking OWNER TO openbanking_service_user;

-- Volumes created before this role existed hold tables owned by postgres.
DO $$
DECLARE r record;
BEGIN
  FOR r IN SELECT c.oid::regclass AS obj, c.relkind FROM pg_class c
           JOIN pg_namespace n ON n.oid = c.relnamespace
           WHERE n.nspname = 'openbanking' AND c.relkind IN ('r', 'p', 'S', 'v', 'm')
  LOOP
    IF r.relkind = 'S' THEN
      EXECUTE format('ALTER SEQUENCE %s OWNER TO openbanking_service_user', r.obj);
    ELSE
      EXECUTE format('ALTER TABLE %s OWNER TO openbanking_service_user', r.obj);
    END IF;
  END LOOP;
END
$$;
