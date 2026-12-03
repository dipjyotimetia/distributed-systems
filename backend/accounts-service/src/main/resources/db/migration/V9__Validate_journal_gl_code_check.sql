-- Validates the journal_line_gl_code CHECK that V8 added NOT VALID. VALIDATE CONSTRAINT scans journal_lines
-- under a lock that does not block reads or writes, but keeping it out of V8's transaction means the exclusive
-- lock V8 takes for the DDL is released before the scan starts (the same split as transactions V12/V13).
ALTER TABLE accounts_service.journal_lines VALIDATE CONSTRAINT journal_line_gl_code;
