# 004 — Tech Lead → Project Manager: Docker Compose No Longer Wanted

| Field       | Value                                                                                       |
|-------------|---------------------------------------------------------------------------------------------|
| Type        | Request                                                                                     |
| From        | Tech Lead                                                                                   |
| To          | Project Manager                                                                             |
| Date        | 2026-10-27                                                                                  |
| Project     | solana-dex-aggregator                                                                       |
| Follows     | —                                                                                           |
| Inputs read | `requirements.md` (NFR-7, CN-11), `product-plan.md` section 5 (X-1), the human's answer to my access request |
| Blocks      | Technical standards, project setup task, how QA starts the product                          |

## Why This Request Exists

When I asked the human for the machine tools (access request, 2026-10-27), the
human wrote: "postgresql is up on 5432 postgres:postgres on local system.
Production should be configurable. no need to write docker compose." This goes
against NFR-7, CN-11, and rule X-1, which say the whole system runs locally
with Docker Compose. I may not change a requirement, so I ask you to confirm
it with the owner and update the requirements.

---

## TL-Q4 — NFR-7: run locally without Docker Compose

**About:** NFR-7, CN-11, X-1 (product plan section 5), PD-7
**Why the asking role cannot answer:** NFR-7 and CN-11 are requirements and constraints. Only the owner changes them, through you.
**Affects:** technical standards, the project setup task, how QA starts the product for acceptance tests.
**Proposed answer:** NFR-7 changes to: "The whole system runs locally as one backend process (started with Gradle or as a jar), using the PostgreSQL that runs on the machine. The database connection and every other setting can be changed, so production can use other values." No Docker Compose file is written in steps 1 to 3. CN-11 drops "Docker Compose". Docker may still be used by the automated tests to start a throwaway database; this is a technical choice and does not touch the owner's database.
