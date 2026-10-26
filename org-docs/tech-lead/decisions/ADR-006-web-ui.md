# ADR-006 — Web UI Built With React, TypeScript, and Vite, Served by the Backend

| Field                | Value                          |
|----------------------|--------------------------------|
| Status               | Accepted                       |
| Date                 | 2026-10-27                     |
| Related requirements | CN-8, FR-8, FR-9, FR-11, FR-15, NFR-7 |
| Related tasks        | T-007, T-027, T-028, T-029     |

## Context

The owner chose React with TypeScript (CN-8). Step 2 adds a wallet connection
(FR-15), and the Solana wallet tools are made for React. NFR-7: one backend
process and the web UI, with no Docker Compose.

## Decision

* The web UI is an npm project in the folder `web/`: React, TypeScript in
  strict mode, Vite for building, Vitest with React Testing Library for tests.
* For a release, the Gradle build runs the web build and puts the files into
  the backend jar. The backend serves them. So one process gives the API and
  the pages, on the same address, with no CORS setup.
* For development, the Vite dev server sends `/api` calls to the backend.
* The UI calls only the REST API (`architecture.md` 8). It has no logic that
  the API does not have, except turning token units into the smallest unit and
  back (PD-4).

## Options Considered

| Option                                    | For                                    | Against                                         |
|-------------------------------------------|----------------------------------------|-------------------------------------------------|
| Vite build served by the backend (chosen) | One process; no CORS; simple to start  | The backend build needs Node.js                 |
| Separate web server for the UI            | UI and backend released alone          | Two processes; CORS or a proxy to set up        |
| Server pages (Thymeleaf) instead of React | No Node.js                             | Against CN-8; wallet tools in step 2 are harder |

## Consequences

* The backend jar build needs Node.js (a Machine Prerequisite).
* The step 2 wallet connection can be added with the usual Solana React tools.
