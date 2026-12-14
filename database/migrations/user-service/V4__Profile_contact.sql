-- Contact details on the customer profile. Existing rows stay null until the customer sets them.
SET search_path TO user_service;

ALTER TABLE users ADD COLUMN IF NOT EXISTS legal_name VARCHAR(80);
ALTER TABLE users ADD COLUMN IF NOT EXISTS phone VARCHAR(16);
ALTER TABLE users ADD COLUMN IF NOT EXISTS address_line1 VARCHAR(100);
ALTER TABLE users ADD COLUMN IF NOT EXISTS locality VARCHAR(80);
ALTER TABLE users ADD COLUMN IF NOT EXISTS region VARCHAR(40);
ALTER TABLE users ADD COLUMN IF NOT EXISTS postal_code VARCHAR(10);
ALTER TABLE users ADD COLUMN IF NOT EXISTS country CHAR(2);
