# ADR-007 — Settings

| Field                | Value                                   |
|----------------------|-----------------------------------------|
| Status               | Accepted                                |
| Date                 | 2026-10-27                              |
| Related requirements | NFR-5, NFR-7, PD-9, FR-10               |
| Related tasks        | T-006                                   |

## Context

The owner changes the providers and limits with no code change and no new
build; the change applies after a restart (PD-9). Provider addresses contain
secret keys. The human asked for the local secrets to be in a file named
`application-test.yml`, next to `application.yaml`, and kept out of git.
Production must be able to set every value, also the database connection
(NFR-7).

## Decision

* All settings are Spring Boot configuration under the prefix `dexagg`, plus
  the usual `spring.datasource` values. The list is in `architecture.md` 3.
* `app/src/main/resources/application.yaml` holds the defaults. It holds no
  secret.
* `app/src/main/resources/application-test.yml` holds the owner's local values
  and secrets. It is listed in `.gitignore`. It is used when the Spring profile
  `test` is active. A committed file `application-test.example.yml` shows its
  form, with no secret.
* Because the profile name `test` belongs to the owner's local run, the
  automated tests never use the profile `test`.
* Production sets values with environment variables or its own file, by the
  normal Spring Boot rules.
* The service checks all settings at start. A wrong value stops the start with
  a message that names the setting.
* Settings are read once at start. A change needs a restart (PD-9).

## Options Considered

| Option                                      | For                                   | Against                              |
|---------------------------------------------|---------------------------------------|--------------------------------------|
| Spring files + git-ignored local file (chosen) | Asked by the human; standard Spring  | The profile name `test` is unusual   |
| `.env` file with environment variables      | Common outside Spring                 | The human refused it                 |
| Settings stored in the database             | Change while running                  | Not needed (PD-9); more code         |

## Consequences

* Changing a provider resets the statistics, because it needs a restart
  (PD-9, FR-11).
