-- Run as a superuser on every apply (Kubernetes: the banking-service-db-bootstrap job).
-- Creates the user, accounts, transactions and knowledge login roles and their schemas, and
-- (re)sets each role's password from banking-db-credentials, so rotating a password in the
-- Secret (or Vault, with the external-secrets overlay) takes effect on an existing volume once
-- the job re-runs. Each role gets rights on its own schema only. Idempotent.
\set ON_ERROR_STOP on

SELECT format('CREATE ROLE user_service_user LOGIN PASSWORD %L', :'user_password')
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'user_service_user') \gexec
SELECT format('ALTER ROLE user_service_user LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L', :'user_password') \gexec

SELECT format('CREATE ROLE accounts_service_user LOGIN PASSWORD %L', :'accounts_password')
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'accounts_service_user') \gexec
SELECT format('ALTER ROLE accounts_service_user LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L', :'accounts_password') \gexec

SELECT format('CREATE ROLE transactions_service_user LOGIN PASSWORD %L', :'transactions_password')
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'transactions_service_user') \gexec
SELECT format('ALTER ROLE transactions_service_user LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L', :'transactions_password') \gexec

SELECT format('CREATE ROLE knowledge_service_user LOGIN PASSWORD %L', :'knowledge_password')
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'knowledge_service_user') \gexec
SELECT format('ALTER ROLE knowledge_service_user LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L', :'knowledge_password') \gexec

CREATE SCHEMA IF NOT EXISTS user_service;
CREATE SCHEMA IF NOT EXISTS accounts_service;
CREATE SCHEMA IF NOT EXISTS transactions_service;
CREATE SCHEMA IF NOT EXISTS knowledge_service;

GRANT ALL PRIVILEGES ON SCHEMA user_service TO user_service_user;
GRANT ALL PRIVILEGES ON SCHEMA accounts_service TO accounts_service_user;
GRANT ALL PRIVILEGES ON SCHEMA transactions_service TO transactions_service_user;
GRANT ALL PRIVILEGES ON SCHEMA knowledge_service TO knowledge_service_user;

GRANT USAGE ON SCHEMA public TO user_service_user, accounts_service_user, transactions_service_user, knowledge_service_user;

ALTER DEFAULT PRIVILEGES IN SCHEMA user_service GRANT ALL ON TABLES TO user_service_user;
ALTER DEFAULT PRIVILEGES IN SCHEMA accounts_service GRANT ALL ON TABLES TO accounts_service_user;
ALTER DEFAULT PRIVILEGES IN SCHEMA transactions_service GRANT ALL ON TABLES TO transactions_service_user;
ALTER DEFAULT PRIVILEGES IN SCHEMA knowledge_service GRANT ALL ON TABLES TO knowledge_service_user;

ALTER DEFAULT PRIVILEGES IN SCHEMA user_service GRANT ALL ON SEQUENCES TO user_service_user;
ALTER DEFAULT PRIVILEGES IN SCHEMA accounts_service GRANT ALL ON SEQUENCES TO accounts_service_user;
ALTER DEFAULT PRIVILEGES IN SCHEMA transactions_service GRANT ALL ON SEQUENCES TO transactions_service_user;
ALTER DEFAULT PRIVILEGES IN SCHEMA knowledge_service GRANT ALL ON SEQUENCES TO knowledge_service_user;
