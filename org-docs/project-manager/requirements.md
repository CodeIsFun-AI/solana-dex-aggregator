# Requirements — Solana DEX Aggregator

Status: **Draft.** This holds only what the brief (`00-brief.md`) already decides.
The rest waits for the human's answers in `open-questions.md`.

---

## 1. Vision

A Solana DEX aggregator, modeled on Jupiter. A DEX (decentralized exchange)
is an on-chain program that holds liquidity pools and swaps tokens. An
aggregator reads the pools of many DEXes and finds the best way to do a swap.

* MVP 1 indexes the pools of the most important DEXes that Jupiter uses, and
  aggregates swaps across them. It has no smart contracts of its own.
* Step 2 adds our own contracts (on-chain programs) on a Solana test network.

Who it is for, and what it is not, is still open (PM-Q1).

---

## 2. Business Requirements

| ID   | Requirement                                                                                      |
|------|--------------------------------------------------------------------------------------------------|
| BR-1 | Build a Solana DEX aggregator that copies the most important DEX sources of Jupiter.             |
| BR-2 | Deliver in steps: MVP 1 without contracts, then step 2 with our own contracts on a test network. |

---

## 3. Functional Requirements

| ID   | Requirement                                                        | Step  |
|------|--------------------------------------------------------------------|-------|
| FR-1 | Index the pools of the chosen DEXes (list open: PM-Q3, PM-Q7).     | MVP 1 |
| FR-2 | Aggregate swaps across the indexed pools (meaning open: PM-Q2).    | MVP 1 |
| FR-3 | Write and deploy our own contracts on a Solana test network.       | 2     |

### Not Included

| ID   | Not included                          | Why                    |
|------|---------------------------------------|------------------------|
| FX-1 | Our own on-chain contracts in MVP 1.  | The brief says so.     |

---

## 4. Non-Functional Requirements

Open (PM-Q8, PM-Q9, PM-Q11).

---

## 5. Constraints

| ID   | Constraint                                                                                         | Source |
|------|----------------------------------------------------------------------------------------------------|--------|
| CN-1 | MVP 1 has no smart contracts. It only indexes pools and aggregates swaps.                          | Brief  |
| CN-2 | Step 2 puts our own contracts on a Solana test network.                                            | Brief  |
| CN-3 | The DEX list copies the most important DEX sources of Jupiter.                                     | Brief  |
| CN-4 | Preferred backend: Kotlin and Java 25.                                                             | Brief  |
| CN-5 | Preferred tools, only if needed: PostgreSQL, Elasticsearch, Redis, Kafka. Each needs OK (PM-Q11).  | Brief  |

---

## 6. Assumptions

None yet. We do not assume missing requirements; they are in `open-questions.md`.

---

## 7. Stakeholders

| Stakeholder | Role                                         |
|-------------|----------------------------------------------|
| The owner   | Asks for the product and decides its scope.  |
| End users   | Open (PM-Q1).                                |
