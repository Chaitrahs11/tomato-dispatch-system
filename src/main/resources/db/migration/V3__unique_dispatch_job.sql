ALTER TABLE dispatch_jobs
    ADD CONSTRAINT dispatch_jobs_order_unique UNIQUE (order_id);
