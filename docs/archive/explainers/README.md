# HTML Explainer Archive

This directory contains reference HTML documentation that explains key concepts, design decisions, and feature changes in parallel-in-scope 0.6.0 and earlier.

## Purpose

These documents are preserved as **reference documentation** for understanding:
- Design rationale behind specific features
- How certain mechanisms work
- What changed in major PRs and their implications
- Contract-first assurance findings and testing approaches

## Documents

### Cooperative Cancellation (2026-11-30)

| Document | Purpose | Status | Date |
|----------|---------|--------|------|
| `cooperative-cancellation-hook/confined-interrupt-explained.html` | Explains the confined interrupt delivery mechanism for cancellation signals | ✅ Valid | 2026-11-30 |
| `cooperative-cancellation-hook/confined-interrupt-explained.zh.html` | Chinese translation of confined interrupt explanation | ✅ Valid | 2026-11-30 |
| `cooperative-cancellation-hook/cooperative-cancellation-guide.html` | Comprehensive guide to stopping work promptly using cooperative cancellation | ✅ Valid | 2026-11-30 |
| `cooperative-cancellation-hook/design-still-holds.html` | Verification that the cancellation-hook design remains sound on dev/v0.6.0 | ✅ Valid | 2026-11-30 |
| `cooperative-cancellation-hook/final-plan-explained.html` | Deep dive into deadline-aware checkpoints and the cancellation design | ✅ Valid | 2026-11-30 |

### Drop Dead Cancellation States (PR #121)

| Document | Purpose | Status | Date |
|----------|---------|--------|------|
| `drop-dead-cancellation-states/explainer.html` | Explains what changed when two redundant cancellation states were removed and what to watch for | ✅ Valid | 2026-11-29 |

### RaceK Feature

| Document | Purpose | Status | Date |
|----------|---------|--------|------|
| `race-k/explainer.html` | Documents Par.raceK feature, what changed, and implications | ✅ Valid | 2026-11-28 |
| `race-k/assurance-candidates.html` | Reports on 20 contract-first assurance tests for raceK | ✅ Valid | 2026-11-28 |

### Lincheck Integration (PR #122)

| Document | Purpose | Status | Date |
|----------|---------|--------|------|
| `test-lincheck-4-jmm/explainer.html` | Explains Lincheck 4.0 integration for cancellation handshake testing | ✅ Valid | 2026-11-27 |

### Immutable Public Accessors

| Document | Purpose | Status | Date |
|----------|---------|--------|------|
| `immutable-public-accessors/explainer.html` | Explains the change to immutable collection return types | ✅ Valid | 2026-11-25 |

### TaskExitObservation Feature

| Document | Purpose | Status | Date |
|----------|---------|--------|------|
| `off-purpose-features/learn-task-exit-observation.html` | Tutorial: Learn TaskExitObservation from zero | ✅ Valid | 2026-11-24 |
| `off-purpose-features/learn-task-exit-observation-16x9.html` | Slide deck version (16:9) of TaskExitObservation tutorial | ✅ Valid | 2026-11-24 |

### Open Decisions

| Document | Purpose | Status | Date |
|----------|---------|--------|------|
| `off-purpose-features/decisions-2026-11-30.html` | Documents open design decisions ranked by ROI as of 2026-11-30 | ✅ Valid | 2026-11-30 |

### Runner Interrupt Delivery

| Document | Purpose | Status | Date |
|----------|---------|--------|------|
| `runner-interrupt-explainer/runner-interrupt-explainer.html` | Timeline visualization of worker interrupt delivery across tasks | ✅ Valid | 2026-11-20 |

### Interactive Demo & Tools

| Document | Purpose | Status | Date |
|----------|---------|--------|------|
| `interactive-demo/interactive-demo.html` | Interactive demonstration of parallel-in-scope concepts | ✅ Valid | 2026-11-15 |
| `tools/good-or-bad-suggestions-guide.html` | Guide to using the good-or-bad-suggestions review tool | ✅ Valid | 2026-11-15 |

### Workflow

| Document | Purpose | Status | Date |
|----------|---------|--------|------|
| `workflow/separate-workflow-2026-12-01-summary.html` | Summary of Agent Workflow separation work (Chinese) | ✅ Valid | 2026-12-01 |

## How to Use

1. These documents provide **reference material** for understanding design decisions and features
2. They are linked from decision logs, PRs, and design documents when explaining the "why" behind a change
3. They serve as **teaching materials** for new contributors learning about complex mechanisms
4. Version-specific documents are timestamped; use them to understand the state at that date

## Maintenance

- These documents are **read-only references** and are not updated with code changes
- If a document becomes obsolete or contradicted by later changes, it should be noted in the design decision log
- New explainers should be added when major features or changes warrant detailed explanation

## Related Documentation

- Design decisions: `design/decision-log.md`
- Architecture docs: `docs/en/user-guide.md`, `docs/zh/design/philosophy.md`
- ADRs: `adr/`
- Contract tests: `verification/contract-tests/`
