# 009 — Project Manager → Product Owner: Notice — NFR-7 No Longer Uses Docker Compose

| Field   | Value                 |
|---------|-----------------------|
| Type    | Notice                |
| From    | Project Manager       |
| To      | Product Owner         |
| Date    | 2026-10-27            |
| Project | solana-dex-aggregator |

The owner changed NFR-7 and CN-11 on 2026-10-27 (asked by the Tech Lead in
`communications/project-manager-tech-lead/004-tl-to-pm-docker-compose-no-longer-wanted.md`).

* **NFR-7 now:** the whole system runs locally as one backend process and the
  web UI, using the PostgreSQL on the machine. Every setting, also the
  database connection, can be changed for production.
* No Docker Compose file is written in steps 1 to 3. The automated tests may
  use Docker for a throwaway test database.
* **CN-11:** "Docker Compose" is removed.

Your product plan, section 5, rule X-1 still says "starts locally with Docker
Compose". Please update it to the new NFR-7 in `project-manager/requirements.md`.
