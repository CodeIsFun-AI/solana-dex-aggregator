# Product Decisions

One entry per decision. New entries are added at the end.

| ID   | Decision                                                                                                                       | Reason                                                                                         | Date       |
|------|--------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------|------------|
| PD-1 | Only step 1 features get full feature files now. Step 2 and 3 features stay as backlog rows until step 1 is under way.          | Step 2 depends on AS-1, which the Tech Lead checks first. Detail written too early goes out of date. | 2026-10-26 |
| PD-2 | If no route at all connects the two tokens, the quote is refused with a clear "no route found" message. It is a different message from "data too old" (FR-6). | The user must know if waiting can help (old data) or not (no route).                           | 2026-10-26 |
| PD-3 | A quote request is refused with a clear message when the amount is zero, below zero, or not a number, or when the input and output token are the same. | A quote for these inputs has no meaning. A clear message tells the user what to fix.           | 2026-10-26 |
| PD-4 | In the web UI, amounts are shown and typed in token units as people write them (for example 1.5 SOL), not in the smallest unit. The REST API format is the Tech Lead's choice. | The owner reads amounts as people write them. The API format is a technical decision.          | 2026-10-26 |
| PD-5 | If Jupiter does not answer or gives an error, the comparison still shows our quote and says that Jupiter's quote is not available. The tool also says which limits (FR-1 DEXes only, no split routes) Jupiter applied. | The owner can judge only what the tool says it compared (FR-9, BR-4).                          | 2026-10-26 |
| PD-6 | When a failed RPC provider works again, the service may use it again without a restart.                                        | Otherwise one short failure of a free provider moves all work to the paid backup until a restart. | 2026-10-26 |
| PD-7 | NFR-4, NFR-5, NFR-7 and automated tests are rules for every feature (product plan, section 5), not separate features.          | They apply to all features. Writing them once avoids repeating them.                           | 2026-10-26 |
| PD-8 | Step 1 is delivered in the order 1a to 1d of the product plan, section 4.                                                     | Each stage needs the one before it. The reasons are in the plan.                               | 2026-10-26 |
