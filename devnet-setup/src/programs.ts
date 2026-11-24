/**
 * The program addresses this tool checks its saved accounts against.
 *
 * Source: `architecture.md` 13.2 (per-network addresses) and 6.1 (common
 * programs), with the devnet values proven in SOLANADEXA-24 3.1.
 */

/** SPL Token, the owner of a test token mint and of a token account. */
export const SPL_TOKEN_PROGRAM = 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA';

/** Metaplex Token Metadata, the owner of a token's metadata account. */
export const METAPLEX_METADATA_PROGRAM = 'metaqbxxUerdq28cj1RbAWkYQm3ybzjb6a8bt518x1s';

/** OpenBook on devnet, the owner of the market of the Raydium AMM v4 pool. */
export const DEVNET_OPENBOOK_PROGRAM = 'EoTcMgcDRTJVZDMZWBoU6rhYHZfkNTVEAfz3uUJRcYGj';

/** The five FR-1 DEXes, with their devnet program addresses (13.2). */
export const DEVNET_DEX_PROGRAMS = {
  'Raydium AMM v4': 'DRaya7Kj3aMWQSy19kSjvmuwq9docCHofyP9kanQGaav',
  'Raydium CPMM': 'DRaycpLY18LhpbydsBWbVJtxpNv9oXPgjRSfpF2bWpYb',
  'Raydium CLMM': 'DRayAUgENGQBKVaX8owNhgzkEDyoHTGVEGHVJT1E9pfH',
  'Orca Whirlpools': 'whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc',
  'Meteora DLMM': 'LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo',
} as const;

/** The display name of a DEX (architecture.md 6.5). */
export type DexName = keyof typeof DEVNET_DEX_PROGRAMS;