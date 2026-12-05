-- How far a starting VM has got, shown on the workspace's loading page; null once it is ready.
ALTER TABLE vm ADD COLUMN startup_step TEXT;
