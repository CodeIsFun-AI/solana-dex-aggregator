# 001 — Product Owner → Project Manager: Requirements not ready for product planning

| Field       | Value                                                                                         |
|-------------|-----------------------------------------------------------------------------------------------|
| Type        | Request                                                                                       |
| From        | Product Owner                                                                                 |
| To          | Project Manager                                                                               |
| Date        | 2026-10-24                                                                                    |
| Project     | solana-dex-aggregator                                                                         |
| Follows     | —                                                                                             |
| Inputs read | `project-manager/00-brief.md`, `project-manager/requirements.md`, `project-manager/open-questions.md` |
| Blocks      | All product planning: scope, delivery order, epics, features, acceptance criteria, backlog    |

## Why This Request Exists

`requirements.md` is still a Draft. FR-1 and FR-2 have no defined behaviour, and
there are no non-functional requirements yet. I cannot plan on top of them
without inventing requirements. Most gaps are already in your list
`open-questions.md`, so I only point to them (PO-Q1). PO-Q2 to PO-Q5 are gaps
I found that are not in that list.

---

## PO-Q1 — Answers to PM-Q1 to PM-Q14

**About:** Vision, BR-1, FR-1, FR-2, CN-2, CN-5, all NFRs, Stakeholders
**Why the asking role cannot answer:** These are the owner's decisions. They are already open in `open-questions.md`.
**Affects:** Everything in the product plan. Most of all: PM-Q2 (what "aggregate" means), PM-Q3 and PM-Q7 (which DEXes and pools), PM-Q5 (quote only or a swap transaction), PM-Q8 (freshness and speed, needed for testable criteria), PM-Q10 (interfaces).
**Proposed answer:** Your proposed answers in `open-questions.md`, once the owner confirms them and they are written into `requirements.md`.

---

## PO-Q2 — What "best route" means

**About:** FR-2, PM-Q2
**Why the asking role cannot answer:** "Best" is the main product promise and has no definition. It decides how the owner judges if a quote is correct.
**Affects:** Acceptance criteria of the quote and routing features.
**Proposed answer:** Best route = the route that gives the user the most output tokens for an exact input amount, after all pool fees. Network fees are not counted in MVP 1. MVP 1 supports only "exact input" swaps (the user says how much they pay), not "exact output".

---

## PO-Q3 — Which Jupiter features are copied, beyond the DEX list

**About:** BR-1, CN-3
**Why the asking role cannot answer:** "Copy Jupiter" can mean only its DEX sources, or also its other products. This decides what is out of scope.
**Affects:** Scope (in, out, future).
**Proposed answer:** Only the DEX sources and the swap quote and route. Out of scope for MVP 1 and step 2: limit orders, DCA (buying in small parts over time), perpetuals, token lists and token prices as a product, and a swap web UI (unless PM-Q10 says otherwise).

---

## PO-Q4 — What the step 2 contracts must do

**About:** FR-3, CN-2, BR-2
**Why the asking role cannot answer:** FR-3 says "our own contracts" but not what they do. They could be a router program (one program that runs the whole route and checks the final minimum output), or our own pools and DEX.
**Affects:** Delivery order, step 2 epics, and how MVP 1 must prepare for step 2.
**Proposed answer:** A router program that runs a whole multi-hop route in one transaction and checks the final minimum output. No own DEX or pools.

---

## PO-Q5 — Which pools the step 2 contract swaps through on the test network

**About:** FR-3, CN-2, PM-Q6
**Why the asking role cannot answer:** If MVP 1 indexes mainnet (proposal of PM-Q6) and the step 2 contract runs on devnet, the mainnet pools do not exist on devnet. Devnet has few or no real pools of these DEXes. So it is not defined what the step 2 contract routes through, and how the owner sees that it works.
**Affects:** Step 2 scope and its acceptance criteria; whether MVP 1 must also index a test network.
**Proposed answer:** In step 2, we create our own test pools on devnet with the chosen DEX programs where they exist on devnet. The indexer also reads devnet for those pools. The owner accepts step 2 when a multi-hop swap through our router succeeds on devnet. The Tech Lead checks if this is possible before it is final.
