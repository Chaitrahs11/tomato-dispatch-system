ALTER TABLE dispatch_offers
    ADD COLUMN dispatch_round INTEGER NOT NULL DEFAULT 1
    CHECK (dispatch_round > 0);

ALTER TABLE dispatch_offers
    ADD CONSTRAINT dispatch_offers_order_round_rider_unique
    UNIQUE (order_id, dispatch_round, rider_id);
