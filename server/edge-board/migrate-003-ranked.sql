-- Ranks edges in the index itself, so the pool query reads a few hundred rows
-- instead of every edge of the protocol (which spent D1's daily read limit).
ALTER TABLE edges ADD COLUMN score REAL GENERATED ALWAYS AS
  (rtt + 976562.0 / MAX(kbps, 1) + (CASE WHEN up > 0 THEN 244140.0 / up ELSE 500 END)) VIRTUAL;
CREATE INDEX IF NOT EXISTS edges_best ON edges (proto, fam, score);
CREATE INDEX IF NOT EXISTS configs_best ON configs (kbps DESC, delay);
-- Every index is another row written by each report; the old ones are unused,
-- and the daily cleanup scans the table instead.
DROP INDEX IF EXISTS edges_pool;
DROP INDEX IF EXISTS edges_rank;
DROP INDEX IF EXISTS configs_rank;
