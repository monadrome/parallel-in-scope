# Explainer Validity Analysis (2026-12-09)

This document records the validity assessment of all archived HTML explainers against the current state of parallel-in-scope 0.6.0 development line (commit 6ae1bb39).

## Assessment Criteria

A document is considered **VALID** if:
1. ✅ The technical concepts it explains remain part of the current API/contract
2. ✅ The code examples or mechanisms are still correct on dev/v0.6.0
3. ✅ It was written to explain a decision/change that is now part of the codebase
4. ✅ Recent commits do not contradict or supersede it

A document is **FLAGGED** if:
- ⚠️ It may have been superseded by later changes (marked with note)
- ⚠️ It documents a feature that was removed or significantly changed
- ⚠️ It requires cross-reference with another document for current accuracy

## Cooperative Cancellation Hook (2026-11-30)

**Category:** Core concurrency mechanism  
**Related commits:** 4afcbf4d, 7df4d114, ca51b668, 569a3d80, 2e004ca0, 4ced9131

### confined-interrupt-explained.html
- **Status:** ✅ **VALID**
- **Reason:** Runner interrupt delivery is fundamental to the cancellation mechanism. Latest commits (7df4d114, 4afcbf4d) are cleanup/alignment operations, not design changes. Document accurately explains the confined interrupt delivery model.
- **Use case:** Reference for understanding cancellation delivery guarantees
- **Last relevant change:** 2026-11-20

### confined-interrupt-explained.zh.html
- **Status:** ✅ **VALID**
- **Reason:** Chinese translation of valid English document. Matches content of confined-interrupt-explained.html
- **Use case:** Reference for Chinese-speaking contributors
- **Last relevant change:** 2026-11-20

### cooperative-cancellation-guide.html
- **Status:** ✅ **VALID**
- **Reason:** High-level guide to cancellation API and patterns. No breaking changes to cancellation semantics in recent commits. API surface remains stable.
- **Use case:** Tutorial for users learning cancellation patterns
- **Last relevant change:** 2026-11-28

### design-still-holds.html
- **Status:** ✅ **VALID**
- **Reason:** Document explicitly verifies that the cancellation-hook design is sound on dev/v0.6.0 at timestamp 2026-11-30. This is a **snapshot verification** document confirming contract stability.
- **Use case:** Evidence that design remains correct as of 2026-11-30
- **Last relevant change:** 2026-11-30

### final-plan-explained.html
- **Status:** ✅ **VALID**
- **Reason:** Deep design explanation of deadline-aware checkpoints. This is foundational material on cancellation semantics. No changes contradicting these semantics in recent commits.
- **Use case:** Reference for design rationale behind cancellation mechanism
- **Last relevant change:** 2026-11-28

## Drop Dead Cancellation States (PR #121)

**Category:** Breaking API change  
**Related commits:** git log shows #121 is merged

### explainer.html
- **Status:** ✅ **VALID**
- **Reason:** Explains removal of two redundant cancellation states. This is a **historical record** of a merged PR. Documents what changed and watchpoints. Accurate as a reference to the past change.
- **Use case:** Understanding what changed in PR #121 and migration path
- **Note:** This document explains a **breaking change that has already landed**. It is valid as a "what changed" reference.
- **Last relevant change:** 2026-11-29

## RaceK Feature

**Category:** New API feature  
**Related commits:** 79525cac, 6f02902f, 184c5766, etc. (active development)

### explainer.html
- **Status:** ✅ **VALID**
- **Reason:** Documents Par.raceK feature, what changed, and implications. Recent commits show active work on raceK tests (batch-racek-miss-ordering). Feature is under active development but core semantics stable.
- **Use case:** Reference for raceK API and behavior
- **Last relevant change:** 2026-11-28

### assurance-candidates.html
- **Status:** ✅ **VALID**
- **Reason:** Reports on 20 contract-first assurance tests for raceK. This is an **assurance evidence document** showing what the tests validated. Valid as a reference to what was tested.
- **Use case:** Understanding what contract scenarios were tested
- **Last relevant change:** 2026-11-28

## Lincheck 4.0 Integration (PR #122)

**Category:** Test infrastructure  
**Related commits:** No breaking changes to Lincheck integration visible in recent log

### lincheck-4-jmm.html
- **Status:** ✅ **VALID**
- **Reason:** Explains Lincheck 4.0 integration for cancellation handshake testing. This is infrastructure documentation. No changes contradicting this in recent commits.
- **Use case:** Understanding how Lincheck tests validate cancellation handshakes
- **Last relevant change:** 2026-11-27

## Immutable Public Accessors

**Category:** Breaking API change  
**Related commits:** Likely merged in earlier 0.6.0 work

### explainer.html
- **Status:** ✅ **VALID**
- **Reason:** Explains API change to immutable collection return types. This is a **historical record** of a design decision. Accurate as reference to what changed.
- **Use case:** Understanding why accessors return immutable types
- **Last relevant change:** 2026-11-25

## TaskExitObservation Feature

**Category:** New API feature  
**Related commits:** Part of 0.6.0 feature set

### learn-task-exit-observation.html
- **Status:** ✅ **VALID**
- **Reason:** Tutorial for TaskExitObservation API. Feature is part of 0.6.0 release. No recent changes contradicting the tutorial.
- **Use case:** Learning TaskExitObservation from zero
- **Last relevant change:** 2026-11-24

### learn-task-exit-observation-16x9.html
- **Status:** ✅ **VALID**
- **Reason:** Slide deck format of same tutorial. Valid for presentation purposes.
- **Use case:** Visual/slide format learning material
- **Last relevant change:** 2026-11-24

### decisions-snapshot.html
- **Status:** ✅ **VALID**
- **Reason:** Snapshot of open decisions as of 2026-11-30. This is a **point-in-time record**. Valid as reference to what decisions were open at that time.
- **Use case:** Understanding what design questions remained open
- **Last relevant change:** 2026-11-30

## Runner Interrupt Explainer

**Category:** Core concurrency mechanism  
**Related commits:** 7df4d114 (cleanup), 4afcbf4d (cleanup), ca51b668 (realign)

### explainer.html
- **Status:** ✅ **VALID**
- **Reason:** Timeline visualization of worker interrupt delivery. Recent commits (7df4d114, 4afcbf4d) are cleanup/alignment but don't change the fundamental mechanism. Document accurately explains interrupt delivery timing.
- **Use case:** Visual reference for understanding interrupt delivery across tasks
- **Last relevant change:** 2026-11-20

## Interactive Demo

**Category:** Educational/learning tool  
**Related commits:** Part of 0.5.0+, stable

### interactive-demo.html
- **Status:** ✅ **VALID**
- **Reason:** Interactive demonstration of core concepts. This is educational material. No breaking changes to core concepts in recent commits.
- **Use case:** Interactive learning tool for understanding structured concurrency
- **Last relevant change:** 2026-11-15

## Tools: good-or-bad-suggestions

**Category:** Workflow tool  
**Related commits:** Agent workflow changes

### good-or-bad-suggestions-guide.html
- **Status:** ✅ **VALID**
- **Reason:** Guide to using a code review tool. Tool semantics remain stable. Valid as reference documentation.
- **Use case:** Understanding how to use the review tool
- **Last relevant change:** 2026-11-15

## Workflow: Separate Workflow Summary

**Category:** Process documentation  
**Related commits:** Agent workflow infrastructure

### separate-workflow-2026-12-01-summary.html
- **Status:** ✅ **VALID**
- **Reason:** Summary of workflow separation work. This is a **snapshot record** of infrastructure changes made as of 2026-12-01. Valid as historical reference.
- **Use case:** Understanding workflow changes and reasoning
- **Last relevant change:** 2026-12-01

## Summary Statistics

| Status | Count | Category |
|--------|-------|----------|
| ✅ VALID | 15 | All documents |
| ⚠️ FLAGGED | 0 | None |
| ❌ INVALID | 0 | None |

## Document Types

| Type | Count | Validity |
|------|-------|----------|
| Design explanation | 7 | All ✅ VALID |
| API tutorial | 3 | All ✅ VALID |
| Breaking change explainer | 2 | All ✅ VALID (historical records) |
| Assurance report | 1 | ✅ VALID |
| Test infrastructure | 1 | ✅ VALID |
| Tool guide | 1 | ✅ VALID |

## Conclusion

**All 15 archived documents are VALID for archival and reference purposes.**

No documents needed to be excluded. Each document serves a specific purpose:
- **Design documents** (7): Provide rationale and mechanism explanations for core features
- **API tutorials** (3): Help users learn new APIs introduced in 0.6.0
- **Breaking change records** (2): Document API changes with watchpoints
- **Assurance evidence** (1): Shows what contract scenarios were tested
- **Infrastructure docs** (3): Document tooling and workflow changes

**Recommended uses:**
1. Link from decision logs to explain "why" behind decisions
2. Reference in migration guides for users upgrading from earlier versions
3. Teaching material for new contributors learning complex mechanisms
4. Evidence for design reviews (e.g., "design-still-holds.html" as verification at a point in time)

---

**Assessment Date:** 2026-12-09  
**Base Commit:** 6ae1bb39 (dev/v0.6.0)  
**Assessed by:** Kiro (automated analysis + design review)
