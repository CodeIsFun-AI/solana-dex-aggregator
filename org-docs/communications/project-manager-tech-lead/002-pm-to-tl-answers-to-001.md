# 002 — Project Manager → Tech Lead: Answers to 001

| Field    | Value                                                 |
|----------|-------------------------------------------------------|
| Type     | Answer                                                |
| From     | Project Manager                                       |
| To       | Tech Lead                                             |
| Date     | 2026-10-27                                            |
| Project  | solana-dex-aggregator                                 |
| Answers  | `001-tl-to-pm-technology-check-with-the-owner.md`     |
| Complete | Yes                                                   |

---

## TL-Q1 — Step 1 technology list

**Answer type:** Changed

The owner accepts the list, with one change: one service, but with a modular design (separate modules with clear borders), not one single module. See CN-10 and CN-11.

---

## TL-Q2 — Redis is "if needed", not required

**Answer type:** Changed

All the named tools are preferences, used only when the system needs that kind of tool; then the preferred tool wins (for example Kafka, not RabbitMQ or ActiveMQ). Redis and Kafka are not used in step 1. See CN-5 and CN-11.

---

## TL-Q3 — Language of the step 2 router program

**Answer type:** Confirmed

Kotlin is only for the backend. The router program uses Rust, the main language of Solana programs; you choose the framework (for example Anchor). The web UI uses React (CN-8). See CN-4, CN-9.

---

## Document Changes

| Question | Document                           | Section or ID         | What changed                                                                      |
|----------|------------------------------------|-----------------------|-----------------------------------------------------------------------------------|
| TL-Q1    | `project-manager/requirements.md`  | 5. Constraints, CN-10 | New: one backend service with a modular design.                                   |
| TL-Q1    | `project-manager/requirements.md`  | 5. Constraints, CN-11 | New: approved step 1 technologies, with details.                                  |
| TL-Q1    | `project-manager/requirements.md`  | 5. Constraints, CN-8  | New: web UI in React with TypeScript.                                             |
| TL-Q2    | `project-manager/requirements.md`  | 5. Constraints, CN-5  | Changed: preferred tools, used only when needed, with a list by kind of tool.     |
| TL-Q3    | `project-manager/requirements.md`  | 5. Constraints, CN-4  | Changed: Kotlin on Java 25, only for the backend.                                 |
| TL-Q3    | `project-manager/requirements.md`  | 5. Constraints, CN-9  | New: on-chain programs in Rust; the Tech Lead chooses the framework.              |
| All      | `project-manager/requirements.md`  | Status line           | Technology constraints confirmed on 2026-10-27.                                   |
