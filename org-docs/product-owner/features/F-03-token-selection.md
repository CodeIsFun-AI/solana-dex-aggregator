# F-03 — Token Selection

| Field        | Value                         |
|--------------|-------------------------------|
| Epic         | E-3 Quotes                    |
| Requirements | FR-17, FR-7, FR-8             |
| Decisions    | PD-10, PD-12, PD-13           |
| Priority     | High                          |
| Depends on   | F-02                          |
| Actors       | The user (the owner or an internal user) |

## Value

The user must name the two tokens of a swap. Many tokens use the same symbol,
so a wrong pick gives a quote for a different token. This feature helps the
user pick the right one.

## Behaviour

1. The user searches for a token by symbol (for example "USDC") or by token
   address (mint).
2. Only tokens with at least one indexed pool can be found.
3. A symbol search shows every matching token, each with its symbol and mint.
   The user picks one. A token matches when its symbol is the same as the
   text, ignoring upper and lower case (PD-12). Example: "usdc" finds "USDC";
   "USD" does not find "USDC". The symbol is the one in the token's chain data.
4. An address search shows exactly one token.
5. The REST API gives the same results as the web UI.

## Error and Edge Cases

* **No token matches the address**, or the token has no indexed pool: the user
  sees a clear "token not found" message.
* **No token matches the symbol:** the user sees an empty result.
* **A token has no symbol in its chain data:** the user finds it only by its
  address. It is shown with its mint and an empty symbol (PD-13).
* **After a restart:** the search works with the tokens known before the
  restart (PD-10).
* **The very first start:** until the first indexing ends, every search finds
  nothing: "token not found" by address, an empty result by symbol (PD-10).
  The Tech Lead states in the architecture how long this takes at most.

## Acceptance Criteria

1. A symbol shared by several tokens with indexed pools returns all of them,
   each with its mint.
2. A token with no indexed pool is never returned, by symbol or by address.
3. The address of a token with an indexed pool returns exactly that token.
4. An unknown address, or the address of a token with no indexed pool, returns
   a clear "token not found" message.
5. The web UI and the REST API return the same tokens for the same search.
6. A symbol search ignores upper and lower case, and finds only the same
   symbol, not a symbol that starts with the text (PD-12).
7. A token with no symbol is found by its address, never by a symbol search,
   and is shown with its mint and an empty symbol (PD-13).
8. Right after a restart, the search finds the same tokens as before the
   restart (PD-10).
9. Automated tests cover cases 1 to 8.
