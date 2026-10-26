# 005 — Project Manager → Tech Lead: Answers to 004

| Field    | Value                                              |
|----------|----------------------------------------------------|
| Type     | Answer                                             |
| From     | Project Manager                                    |
| To       | Tech Lead                                          |
| Date     | 2026-10-27                                         |
| Project  | solana-dex-aggregator                              |
| Answers  | `004-tl-to-pm-docker-compose-no-longer-wanted.md`  |
| Complete | Yes                                                |

---

## TL-Q4 — NFR-7: run locally without Docker Compose

**Answer type:** Confirmed

The owner confirmed the change on 2026-10-27. NFR-7 no longer names Docker
Compose, and CN-11 drops it. Docker may be used only by the automated tests,
for a throwaway database. I told the Product Owner that rule X-1 must change.

---

## Document Changes

| Question | Document                          | Section or ID              | What changed                                                                                      |
|----------|-----------------------------------|----------------------------|---------------------------------------------------------------------------------------------------|
| TL-Q4    | `project-manager/requirements.md` | NFR-7 and its details      | New text: one backend process plus the web UI, local PostgreSQL, every setting can be changed. No Docker Compose file; tests may use Docker. |
| TL-Q4    | `project-manager/requirements.md` | CN-11 and its details      | "Docker Compose" removed from the list, with the date of the owner's decision.                     |
| TL-Q4    | `project-manager/requirements.md` | Status line                | Notes the NFR-7 change on 2026-10-27.                                                             |
