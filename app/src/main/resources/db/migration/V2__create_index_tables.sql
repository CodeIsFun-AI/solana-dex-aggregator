CREATE TABLE IF NOT EXISTS dexagg.pool (
    address         text PRIMARY KEY,
    dex             text NOT NULL,
    mint_a          text NOT NULL,
    mint_b          text NOT NULL,
    vault_a         text NOT NULL,
    vault_b         text NOT NULL,
    amount_a        numeric(20, 0) NULL,
    amount_b        numeric(20, 0) NULL,
    amounts_read_at timestamptz NULL,
    indexed         boolean NOT NULL DEFAULT false
);

CREATE TABLE IF NOT EXISTS dexagg.token (
    mint          text PRIMARY KEY,
    token_program text NOT NULL,
    decimals      smallint NOT NULL,
    symbol        text NOT NULL,
    read_at       timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS dexagg.index_state (
    key   text PRIMARY KEY,
    value text NOT NULL
);
