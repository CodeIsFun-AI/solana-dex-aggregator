ALTER TABLE dexagg.pool
    ADD COLUMN IF NOT EXISTS spot_price_num numeric NULL,
    ADD COLUMN IF NOT EXISTS spot_price_den numeric NULL;
