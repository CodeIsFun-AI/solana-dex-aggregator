# Task Plan — Step 1

Two tables only. Dependencies are in each task's `Depends on` field, and
statuses in each task's `Status`.

Some criteria need the pool indexer or the Jupiter client. Those tasks are
written after research: SOLANADEXA-1 and SOLANADEXA-2 for indexing (AS-2),
SOLANADEXA-23 for Jupiter (AS-3). The table names this as "after research".

---

## 1. Acceptance Criteria → Tasks

| Acceptance criterion | Covered by                                                                                   |
|----------------------|----------------------------------------------------------------------------------------------|
| SOLANADEXA-10 AC 1   | SOLANADEXA-27, SOLANADEXA-33                                                                 |
| SOLANADEXA-10 AC 2   | SOLANADEXA-33                                                                                |
| SOLANADEXA-10 AC 3   | SOLANADEXA-33 (RPC level); indexing tasks after research SOLANADEXA-1, 2 (quotes level)      |
| SOLANADEXA-10 AC 4   | SOLANADEXA-33 (RPC level); indexing tasks after research SOLANADEXA-1, 2 (quotes level)      |
| SOLANADEXA-10 AC 5   | SOLANADEXA-33                                                                                |
| SOLANADEXA-10 AC 6   | SOLANADEXA-33 (RPC level); indexing tasks after research SOLANADEXA-1, 2 (quotes level)      |
| SOLANADEXA-10 AC 7   | SOLANADEXA-30, SOLANADEXA-33                                                                 |
| SOLANADEXA-11 AC 1   | SOLANADEXA-47, 48, 49, 50, 51, 52, 53, 54 (adapters); indexing tasks after research          |
| SOLANADEXA-11 AC 2   | Indexing tasks after research SOLANADEXA-1, 2                                                |
| SOLANADEXA-11 AC 3   | SOLANADEXA-27 (settings); indexing tasks after research (effect)                             |
| SOLANADEXA-11 AC 4   | Indexing tasks after research SOLANADEXA-1, 2                                                |
| SOLANADEXA-11 AC 5   | Indexing tasks after research SOLANADEXA-1, 2                                                |
| SOLANADEXA-11 AC 6   | SOLANADEXA-39, SOLANADEXA-43 (no price field); indexing tasks after research                 |
| SOLANADEXA-11 AC 7   | Indexing tasks after research SOLANADEXA-1, 2                                                |
| SOLANADEXA-11 AC 8   | Indexing tasks after research SOLANADEXA-1, 2                                                |
| SOLANADEXA-12 AC 1   | SOLANADEXA-38, SOLANADEXA-39                                                                 |
| SOLANADEXA-12 AC 2   | SOLANADEXA-38, SOLANADEXA-39                                                                 |
| SOLANADEXA-12 AC 3   | SOLANADEXA-37, SOLANADEXA-38, SOLANADEXA-39                                                  |
| SOLANADEXA-12 AC 4   | SOLANADEXA-37, SOLANADEXA-38, SOLANADEXA-39                                                  |
| SOLANADEXA-12 AC 5   | SOLANADEXA-39, SOLANADEXA-40                                                                 |
| SOLANADEXA-12 AC 6   | SOLANADEXA-38, SOLANADEXA-39, SOLANADEXA-45                                                  |
| SOLANADEXA-12 AC 7   | SOLANADEXA-38, SOLANADEXA-39, SOLANADEXA-40, SOLANADEXA-45                                   |
| SOLANADEXA-12 AC 8   | Indexing tasks after research SOLANADEXA-1 (saved tokens)                                    |
| SOLANADEXA-12 AC 9   | SOLANADEXA-38, SOLANADEXA-39; indexing tasks after research (AC 8)                           |
| SOLANADEXA-13 AC 1   | SOLANADEXA-41; SOLANADEXA-47, 48, 50, 52, 54 (pool math)                                     |
| SOLANADEXA-13 AC 2   | SOLANADEXA-41                                                                                |
| SOLANADEXA-13 AC 3   | SOLANADEXA-27, SOLANADEXA-41, SOLANADEXA-43                                                  |
| SOLANADEXA-13 AC 4   | SOLANADEXA-41                                                                                |
| SOLANADEXA-13 AC 5   | SOLANADEXA-35, SOLANADEXA-41, SOLANADEXA-43                                                  |
| SOLANADEXA-13 AC 6   | SOLANADEXA-28, SOLANADEXA-42, SOLANADEXA-43                                                  |
| SOLANADEXA-13 AC 7   | SOLANADEXA-42, SOLANADEXA-43                                                                 |
| SOLANADEXA-13 AC 8   | SOLANADEXA-41, SOLANADEXA-45, SOLANADEXA-46; SOLANADEXA-47, 48, 50, 52, 54                   |
| SOLANADEXA-13 AC 9   | SOLANADEXA-41, SOLANADEXA-42; SOLANADEXA-50, 52, 54                                          |
| SOLANADEXA-13 AC 10  | SOLANADEXA-41 (search budget); load test task after research SOLANADEXA-1                    |
| SOLANADEXA-13 AC 11  | SOLANADEXA-26 (border check), SOLANADEXA-46 (adapter registry); Tech Lead and Reviewer check |
| SOLANADEXA-13 AC 12  | SOLANADEXA-41, SOLANADEXA-42, SOLANADEXA-43                                                  |
| SOLANADEXA-14 AC 1   | SOLANADEXA-40, SOLANADEXA-44                                                                 |
| SOLANADEXA-14 AC 2   | SOLANADEXA-44                                                                                |
| SOLANADEXA-14 AC 3   | SOLANADEXA-44                                                                                |
| SOLANADEXA-14 AC 4   | SOLANADEXA-44                                                                                |
| SOLANADEXA-14 AC 5   | SOLANADEXA-44                                                                                |
| SOLANADEXA-14 AC 6   | SOLANADEXA-44                                                                                |
| SOLANADEXA-15 AC 1-8 | Tasks after research SOLANADEXA-23 (AS-3)                                                    |
| SOLANADEXA-16 AC 1   | SOLANADEXA-32, SOLANADEXA-34, SOLANADEXA-36                                                  |
| SOLANADEXA-16 AC 2   | SOLANADEXA-32                                                                                |
| SOLANADEXA-16 AC 3   | SOLANADEXA-32, SOLANADEXA-34                                                                 |
| SOLANADEXA-16 AC 4   | SOLANADEXA-32, SOLANADEXA-34                                                                 |
| SOLANADEXA-16 AC 5   | SOLANADEXA-36                                                                                |
| SOLANADEXA-16 AC 6   | SOLANADEXA-32, SOLANADEXA-34, SOLANADEXA-36                                                  |
| SOLANADEXA-16 AC 7   | SOLANADEXA-32, SOLANADEXA-34, SOLANADEXA-36                                                  |
| SOLANADEXA-16 AC 8   | SOLANADEXA-30, SOLANADEXA-32, SOLANADEXA-34, SOLANADEXA-36                                   |

---

## 2. Non-Functional and Technical Quality Requirements

| Requirement | Where the design meets it                                       | Proven by                                                                  |
|-------------|-----------------------------------------------------------------|----------------------------------------------------------------------------|
| NFR-1       | `architecture.md` 2.3, 5.3, 5.6 (memory snapshot, search budget) | SOLANADEXA-35, SOLANADEXA-41 (budgets); load test task after research      |
| NFR-2       | `architecture.md` 5.4, 7                                        | SOLANADEXA-35, SOLANADEXA-41 (freshness rule); indexing tasks after research SOLANADEXA-2 |
| NFR-3       | `architecture.md` 2.2, 5, 6.4; ADR-003                           | SOLANADEXA-26 (border check), SOLANADEXA-46 (adapter registry); review     |
| NFR-4       | `architecture.md` 12                                            | No signing code in step 1; Reviewer check on every task                    |
| NFR-5       | `architecture.md` 3; ADR-007                                    | SOLANADEXA-27, SOLANADEXA-33, SOLANADEXA-43                                |
| NFR-6       | `architecture.md` 4.2, 11; ADR-004                              | SOLANADEXA-33                                                              |
| NFR-7       | ADR-001, ADR-006, ADR-007; `technical-standards.md` 7, 11       | SOLANADEXA-26, SOLANADEXA-27, SOLANADEXA-29                                |
| CN-10       | `architecture.md` 2; ADR-001                                    | SOLANADEXA-26                                                              |
| FX-5        | `architecture.md` 8.1                                           | SOLANADEXA-39, SOLANADEXA-43                                               |
