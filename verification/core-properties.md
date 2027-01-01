# Core properties by design document

Find the decision in the [design routes](../design/AGENTS.md#invariant-owners),
then use the corresponding table to see which inputs vary and what a failure means.
Each test class belongs to one document. Select a class below to read its code.
Larger contracts use separate classes for individual topics. Cross-cutting
properties appear once, under the decision that determines the expected result.
An internal check does not make a fixture detail a public guarantee.

The [replay instructions](testing.md#property-checks) run the full suite.
To run a single row, copy its selector into the same command. For example,

```sh
mvn -pl core test-compile surefire:test@default-test '-Dtest=TaskGraphPropertyTest#everyGraphThroughThreeNodesMatchesTransitiveClosure'
```

**Groups and results**
[Typed group declarations](#group-one-shot-api-refactor-codex) · [Options and results](#task-group-api-and-options) · [Group lifecycle](#task-group-lifecycle) · [Adopted futures](#task-group-adopted-futures) · [Group combine](#task-group-terminal-combine) · [Synchronous return](#synchronous-scope-exit)

**Batches and races**
[Batch window](#sliding-window-refill) · [Element outcomes](#batch-settle-attribution) · [Race winners](#batch-race) · [Batch combine](#batch-terminal-combine)

**Execution and context**
[Submission](#task-group-submission) · [Task and scope outcomes](#task-termination-and-scope) · [Execution phase](#execution-future-simplification) · [Wrapping and extensions](#extension-and-wrapping)

**Cancellation and interruption**
[Propagation](#cancellation-propagation) · [Group cancellation](#task-group-cancellation) · [Interruption](#interruption-contract)

**Executors and diagnostics**
[Executor dependencies](#task-graph) · [Task identity](#task-identity) · [Task group observability and verification](#observations)

## [Typed group declarations](../design/group-one-shot-api-refactor-codex.md) <a id="group-one-shot-api-refactor-codex"></a>

[`TypedGroupPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/TypedGroupPropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Four name stems crossed with independent leading and trailing whitespace | Names remain verbatim, blanks fail and fresh same-name keys cannot read results or values. | [`TypedGroupPropertyTest#namesRetainSpacesAndOnlyTheOriginalKeyCanAddressItsValue`](../design/group-one-shot-api-refactor-codex.md#typed-declaration-keys) |
| Saved stages, foreign and owner threads, successful admission, closed runtime or missing parent | Only the current stage transfers ownership. Even after a refusal, a retry cannot reach admission again. | `TypedGroupPropertyTest#onlyTheCurrentStageCanTransferOwnershipEvenWhenAdmissionFails` |
| Seven sizes through 65, three adoption patterns and both release directions | Keyed and positional values follow declaration order while only dispatched tasks capture TTL. | [`TypedGroupPropertyTest#replacingMembersWithAdoptedValuesChangesOnlyHandoffsAndCopies`](../design/group-one-shot-api-refactor-codex.md#typed-declaration-keys) |
| Both key orders, optional extra member and ordinary, successful or failed terminal roles | Each run gets a distinct ID and later cross-thread reads retain its own positions, values and failures. | [`TypedGroupPropertyTest#reusingKeysAcrossRunsCannotRedirectAReadOfEarlierSlots`](../design/group-one-shot-api-refactor-codex.md#typed-declaration-keys) |


## [Options and results](../design/task-group-api-and-options.md) <a id="task-group-api-and-options"></a>

[`GroupAndBatchOptionsDeclarationPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/GroupAndBatchOptionsDeclarationPropertyTest.java) · [`GroupAndBatchOptionsPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/GroupAndBatchOptionsPropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| All terminals with null elements, empty copies, missing parents and closed runtime retries | The first closed call records one refusal. A stale retry never reenters admission, reads input or hands off work. | [`GroupAndBatchOptionsDeclarationPropertyTest#admissionAndCopyFailuresConsumeWithoutRegisteringOrRunning`](../design/task-group-api-and-options.md#batch-declaration) |
| All terminals on null, empty and populated inputs with stale, foreign and invalid calls | Thread and stage guards precede argument checks. Only a legal transition consumes the current stage. | [`GroupAndBatchOptionsDeclarationPropertyTest#invalidTransitionsPreserveOnlyTheCurrentOwnerStage`](../design/task-group-api-and-options.md#batch-declaration) |
| Both join policies, four size estimates and six quorum boundaries | Policy and lower-bound errors preserve the draft. The copied length determines the upper bound after consumption. | [`GroupAndBatchOptionsDeclarationPropertyTest#onlyValidationRequiringACopyConsumesTheRaceChoice`](../design/task-group-api-and-options.md#batch-declaration) |
| Invalid names and durations, saturated roots and nested shorter, equal, longer or inherited limits | Shortcuts and options agree on defaults and validation. Both cap the child deadline at the remaining parent budget. | [`GroupAndBatchOptionsDeclarationPropertyTest#shortcutsAndOptionsHaveTheSameDefaultsAndValidation`](../design/task-group-api-and-options.md#batch-declaration) |
| Three parallelism limits and both policies with interleaved valid and invalid writes | Each draft keeps its deadline and the last valid width, policy and binding independently of its sibling. | [`GroupAndBatchOptionsDeclarationPropertyTest#successfulWritesBelongOnlyToTheirDraftAndInvalidWritesLeaveThemIntact`](../design/task-group-api-and-options.md#batch-declaration) |
| All terminals with a successful copy or a checked or unchecked copy failure | Reentry at the first input read sees a consumed draft. A failed copy preserves its exception and starts no work. | [`GroupAndBatchOptionsDeclarationPropertyTest#theFirstInputReadAlreadySeesAConsumedDraft`](../design/task-group-api-and-options.md#batch-declaration) |
| Inherited or explicit budget, parent binding present or absent and four option versions | Context edits change only the selected binding and keep the single-task width and budget. | [`GroupAndBatchOptionsPropertyTest#contextEditsKeepTheSingleTaskBudgetAndWidth`](../design/task-group-api-and-options.md#scope-options) |
| Every pair of rejection and callback failure positions before the final message | Each attempted delivery loses only the failed records and later messages still run. | [`GroupAndBatchOptionsPropertyTest#failedDiagnosticDeliveryDoesNotPoisonLaterMessages`](../design/task-group-api-and-options.md#logging) |
| Timeout, width, cleanup and join policy combinations in opposite edit orders | Independent edits commute and each earlier options object retains its own settings. | [`GroupAndBatchOptionsPropertyTest#independentEditsCommuteAndPreserveEarlierBatchOptions`](../design/task-group-api-and-options.md#scope-options) |
| Four rejection policies × raw, TTL-wrapped and direct executors | Inspection sees discard policies through TTL while submission and ownership retain the supplied object. | [`GroupAndBatchOptionsPropertyTest#policyInspectionUnwrapsTtlWhileSubmissionAndOwnershipUseTheSuppliedExecutor`](../design/task-group-api-and-options.md#queue-admission) |
| Both policies and all request states with empty or populated inline groups and a stopped clock | Rejected edits preserve bindings and policy, and completed requests cancel populated groups synchronously. | [`GroupAndBatchOptionsPropertyTest#rejectedSettingsLeaveBindingsPolicyAndSignalOnTheCurrentStart`](../design/task-group-api-and-options.md#scope-options) |
| Requested widths × snapshot sizes after shrinking × timing modes | The width is capped by the new size without losing the original request or unit identity. | [`GroupAndBatchOptionsPropertyTest#snapshotWidthUsesTheOriginalRequestAfterShrinkingAndGrowing`](../design/task-group-api-and-options.md#scope-options) |
| Five signed second boundaries crossed with three nanosecond offsets | Timeout requires a positive duration while cleanup also accepts zero. | [`GroupAndBatchOptionsPropertyTest#timeoutAndCleanupDifferOnlyAtZero`](../design/task-group-api-and-options.md#scope-options) |


## [Group lifecycle](../design/task-group-lifecycle.md) <a id="task-group-lifecycle"></a>

[`GroupLifecycleContextPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/GroupLifecycleContextPropertyTest.java) · [`GroupLifecycleRuntimePropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/GroupLifecycleRuntimePropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Inherited, shadowed and filtered bindings under nested failure and expired entry | Each unwind restores the exact enclosing task and binding without entering the expired body. | [`GroupLifecycleContextPropertyTest#aNestedFailureAndAnExpiredEntryBothRestoreTheOuterStack`](../design/task-group-lifecycle.md#scope-inputs) |
| Parent limits × explicit ceilings × parent assignment order | Structural metadata and the default ceiling follow the caller. The token inherits the cancellation clock and tighter limit. | [`GroupLifecycleContextPropertyTest#cancellationParentSuppliesTheClockWhileStructuralParentSuppliesTheDefaultCeiling`](../design/task-group-lifecycle.md#decoupled-parents) |
| Two name stems with all pairs of six ASCII and Unicode padding choices | Blank names fail and a differently typed same-name key stays absent in live and captured inputs. | [`GroupLifecycleContextPropertyTest#diagnosticNamesAndBoundTypesCannotSupplyMissingValues`](../design/task-group-lifecycle.md#scope-inputs) |
| Three inheritance choices crossed with request, checkpoint and child failure | Input filters leave structural parent, deadline, TTL and cancellation direction unchanged. | [`GroupLifecycleContextPropertyTest#filteringInputsCannotChangeTheStructuralParentOrAncestorCancellation`](../design/task-group-lifecycle.md#decoupled-parents) |
| All six owner-close orders across five intermediate binding sources | Revocation follows grant ownership and earlier shallow snapshots remain readable. | [`GroupLifecycleContextPropertyTest#onlyTheGrantOwnerCanRevokeALookupAndSavedSnapshotsStayDetached`](../design/task-group-lifecycle.md#scope-inputs) |
| All pairs of four-key masks and every removed key | Projection commutes with removal and preserves earlier branches by reference. | [`GroupLifecycleContextPropertyTest#projectionAndRemovalCommuteAcrossIndependentBranches`](../design/task-group-lifecycle.md#scope-inputs) |
| Batch sizes 1–4 with plain mapping, a combine or every valid race quorum | Each admitted command uses the original tenant and restores the unrelated releasing task. | [`GroupLifecycleContextPropertyTest#refillAndTerminalUseTheAdmissionInputsOnAnUnrelatedCompletingTask`](../design/task-group-lifecycle.md#scope-inputs) |
| Every pair of input source choices with four key masks | Only the last source and each last explicit binding affect resolution across group, batch and task. | [`GroupLifecycleContextPropertyTest#theLastSourceAndLastExplicitValuesResolveIndependently`](../design/task-group-lifecycle.md#scope-inputs) |
| One, two or four pending commands × repeated close calls | Late work is rejected. Captured tasks drain in reverse and each remaining command prevents quiescence. | [`GroupLifecycleRuntimePropertyTest#closeSeparatesCapturedWorkFromNewSubmissions`](../design/task-group-lifecycle.md#runtime-quiescence) |
| All source outcomes with and without a throwing early listener | The report, late observation and aggregate values agree despite listener failure. | [`GroupLifecycleRuntimePropertyTest#failingValueListenersAndLateObserversSeeTheSameCommittedOutcome`](../design/task-group-lifecycle.md#group-convergence) |
| Open or closed × nonpositive waits × interrupted callers and null input | Validation precedes interrupt consumption, which precedes reading the runtime state. | [`GroupLifecycleRuntimePropertyTest#quiescenceChecksTheArgumentThenTheCallerThenTheRuntime`](../design/task-group-lifecycle.md#runtime-quiescence) |
| Admission counts × result-first and exit-first schedules | Settlement and exit shrink separate counts. Earlier snapshots remain unchanged. | [`GroupLifecycleRuntimePropertyTest#snapshotsCountOutstandingSignalsIndependentlyOfLogicalSettlement`](../design/task-group-lifecycle.md#runtime-quiescence) |


## [Adopted futures](../design/task-group-adopted-futures.md) <a id="task-group-adopted-futures"></a>

[`AdoptedFuturePropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/AdoptedFuturePropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| All source outcomes and both cancellation histories with distinct connection and settlement windows | Final times fall in their own measured windows while pre-cancelled reports keep zero times. | [`AdoptedFuturePropertyTest#convergenceTimesAreFixedEvenWhenCancellationPrecedesConnection`](../design/task-group-adopted-futures.md#adopted-exit) |
| Shared resource delivered on success or after request cancellation or sibling failure | No scope closes the shared value, even after the late source drains. | `AdoptedFuturePropertyTest#evenLateAliasedValuesRemainOwnedByTheApplication` |
| Incoming or read-time interruption and three failure shapes | Retry reads with a clear flag, restores it afterward and preserves the selected cause or cancellation. | `AdoptedFuturePropertyTest#interruptedReadRetriesWithoutChangingTheSelectedFailure` |
| Reentrant append, combine, submission or no stage change during periodicity checks | Only a current, valid stage may adopt a one-shot source after the query returns. | `AdoptedFuturePropertyTest#periodicityIsCheckedOnlyAfterValidationAndCannotReviveAnOldStage` |
| All four preparation failure positions around three cancellation-refusing sources | Rollback cancels every source but only attached slots keep the runtime busy. | [`AdoptedFuturePropertyTest#preparationRollbackOnlyWaitsForTheAttachedPrefix`](../design/task-group-adopted-futures.md#adopted-exit) |
| Four registration behaviors crossed with both join policies and prior cancellation | Registration failure replaces only a pending result and sibling entry respects the policy. | `AdoptedFuturePropertyTest#registrationFailureCanOnlyReplaceAPendingOutcome` |
| Exit retry accepted, retained before refusal or settled during registration | Repeated callbacks release only the rejected slot and leave the frozen failure and exit set intact. | [`AdoptedFuturePropertyTest#repeatedNotificationsReleaseOnlyTheirOwnSlotAndNeverPatchFrozenResults`](../design/task-group-adopted-futures.md#adopted-exit) |
| Throwing listener on either source with request cancellation or sibling failure | Both sources receive interrupting cancellation and exit, preserving the original decision. | `AdoptedFuturePropertyTest#sourceListenerErrorsCannotStrandAnotherSlot` |


## [Group combine](../design/task-group-terminal-combine.md) <a id="task-group-terminal-combine"></a>

[`GroupCombinePropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/GroupCombinePropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Both combine names, implicit or explicit inheritance and four admission outcomes | All spellings share success gating, inherited deadline and rejection or cancellation attribution. | `GroupCombinePropertyTest#bothCombineNamesAndOmittedOptionsHaveTheSameGateAndDeadline` |
| Guard enabled or disabled with inline, deferred or worker execution | Only a guarded synchronous run on the submitter fails admission. | [`GroupCombinePropertyTest#onlySynchronousExecutionOnTheSubmittingThreadViolatesAnInlineGuard`](../design/task-group-terminal-combine.md#combine-inline-guard) |


## [Synchronous return](../design/synchronous-scope-exit.md) <a id="synchronous-scope-exit"></a>

[`SynchronousScopeExitBatchPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/SynchronousScopeExitBatchPropertyTest.java) · [`SynchronousScopeExitResultPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/SynchronousScopeExitResultPropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| An interrupted cleanup wait for a mapper, combine or losing candidate | The exit wait retries with positive budget, confirms exit and publication, and restores the caller flag. | [`SynchronousScopeExitBatchPropertyTest#anInterruptAtCleanupStillAllowsExecutionAndPublicationToDrain`](../design/synchronous-scope-exit.md#interruption-and-bounded-cleanup) |
| Each terminal with copy time below, at and above the budget | Only elapsed time since admission counts. Expiry during copying prevents mapper entry. | [`SynchronousScopeExitBatchPropertyTest#copyingConsumesBudgetButDeclarationAndInitialChecksDoNot`](../design/synchronous-scope-exit.md#batch-observation-barrier) |
| A held mapper, combine or losing candidate before and after late exit | Zero grace freezes one outstanding execution and a missing observation even after actual exit. | [`SynchronousScopeExitBatchPropertyTest#lateExecutionExitCannotRepairTheZeroGraceSnapshot`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Checked or unchecked failures at each position and interrupted waits at every pending index in sizes 1–3 | Live and frozen reads preserve causes with distinct wrapping. Interrupted waits preserve the flag and pending task. | [`SynchronousScopeExitBatchPropertyTest#liveAndFrozenReadsKeepTheSameCauseWithTheirOwnExceptionRules`](../design/synchronous-scope-exit.md#public-results) |
| Sequential and insertion-ordered inputs mutated before admission and at first handoff for each terminal | Results retain the admission order and object identities without indexed traversal of the linked list. | [`SynchronousScopeExitBatchPropertyTest#referencesAreTakenAtAdmissionAndSurviveSourceMutationAtHandoff`](../design/synchronous-scope-exit.md#batch-observation-barrier) |
| Four input size estimates crossed with four width limits | The initial queue size is the smaller of the requested width and copied length. | [`SynchronousScopeExitBatchPropertyTest#theInitialQueueUsesTheCopiedLengthEvenWhenTheEstimateWasZero`](../design/synchronous-scope-exit.md#batch-observation-barrier) |
| Sizes 0, 1 and 3 across all publication orders and first-read boundaries | The shared view ignores cancellation and publishes an immutable input-ordered list after all observations. | [`SynchronousScopeExitBatchPropertyTest#theSharedReadOnlyViewWaitsForEveryObservationInAnyOrder`](../design/synchronous-scope-exit.md#batch-observation-barrier) |
| All batch terminals with submission held after logical success | No terminal can return the settled value until submission is released, even at zero grace. | [`SynchronousScopeExitBatchPropertyTest#zeroGraceStillWaitsForSubmissionAfterLogicalSettlement`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Six throwable forms from ordinary, adopted and terminal tasks | Every read preserves the business cause and applies its specified exception wrapper. | [`SynchronousScopeExitResultPropertyTest#aBusinessThrowableKeepsItsIdentityAndDeterminesEveryAggregateRead`](../design/synchronous-scope-exit.md#public-results) |
| Both settlement orders of two nested sources refusing cancellation | Outer exit covers direct work while runtime quiescence still waits for both nested sources. | [`SynchronousScopeExitResultPropertyTest#aNestedUnfinishedSourceOutlivesOnlyItsOwnGroupExit`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Decision, cleanup or freeze failure with optional revocation | Exceptional return preserves the cause, revokes only owned bindings and records no result. | [`SynchronousScopeExitResultPropertyTest#aThrownStageRevokesOnlyOwnedBindingsAndNeverRecordsAResult`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| All observation masks for success, cancellation and rejection with post-freeze mutations | The result copies containers, retains the payload reference and counts outcomes independently of missing observations. | [`SynchronousScopeExitResultPropertyTest#changingTheObservationMaskNeverChangesCountsOrThePayloads`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| All 16 assignments of four listeners to immediate or deferred delivery | Each executor receives its own callback once. Reverse draining cannot restart the task. | [`SynchronousScopeExitResultPropertyTest#eachListenerRunsOnceOnItsOwnExecutorWithoutReopeningTheTask`](../design/synchronous-scope-exit.md#public-results) |
| Deadline and tick boundaries with absent, zero, finite or oversized grace | Explicit grace overrides the remaining deadline and both conversions saturate. | [`SynchronousScopeExitResultPropertyTest#explicitGraceOverridesTheFiniteBudgetEvenWhenTheRemainingDistanceSaturates`](../design/synchronous-scope-exit.md#interruption-and-bounded-cleanup) |
| Group or shadowing member binding crossed with both revocation choices | Exceptional handoff cancels the suffix and revokes only opted-in reads while saved snapshots survive. | [`SynchronousScopeExitResultPropertyTest#failedPartialHandoffRevokesOnlyOptedInGrantsBeforeRethrowing`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Lifecycle metrics and both cleanup outcomes varied independently | Late exit during freeze preserves the original warning and wait counters with revocation before reporting. | [`SynchronousScopeExitResultPropertyTest#lateExitAtFreezeCannotRewriteEitherCleanupOutcome`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Publication readiness × replacement outcome × handoff presence | The freeze copies only ready observations and preserves metadata while replacing the outcome. | [`SynchronousScopeExitResultPropertyTest#publicationFreezesReadinessAndReplacesOnlyTheOutcome`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Five exception forms, abort and suppression flags and three interrupt histories | Cancellation stays frozen. The log identifies the exception by type. The primary exception type, execution markers and interrupt flag select the same level across both suppression cases. | [`SynchronousScopeExitResultPropertyTest#suppressedFailuresOverrideAbortAndInterruptProvenance`](../design/synchronous-scope-exit.md#interruption-and-bounded-cleanup) |


## [Batch window](../design/sliding-window-refill.md) <a id="sliding-window-refill"></a>

[`BatchWindowPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/BatchWindowPropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Each pre-cancelled position in five tasks across widths 1–3 | Initial cancellation skips its position. A cancelled refill ends new handoffs and prevents tail entry. | `BatchWindowPropertyTest#aCancelledInitialPositionIsSkippedButACancelledRefillStopsTheTail` |
| Every width and settled prefix leaving at least one unclaimed position among five | Submission cancellation preserves all handed commands and rejects only the unclaimed suffix. | `BatchWindowPropertyTest#cancellingOnlySubmissionLeavesEveryHandedCommandRunnable` |
| Every rejection point among five tasks with three cause types and both policies | The rejected suffix keeps the original handoff cause. The policy decides the fate of earlier queued work. | `BatchWindowPropertyTest#everyHandoffFailureOwnsTheEntireRejectedSuffix` |
| Reachable permutations of five positions at six width boundaries | Each release admits only the next available position within the cap and preserves task and view identity. | `BatchWindowPropertyTest#everyReachableReleaseOrderRefillsOnlyTheSettledSlots` |
| Three widths and four strides between queued handoffs | Inline completions keep handoff depth at one and enter each task exactly once. | `BatchWindowPropertyTest#lengtheningInlineRunsDoesNotIncreaseHandoffDepth` |


## [Element outcomes](../design/batch-settle-attribution.md) <a id="batch-settle-attribution"></a>

[`BatchSettlementPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/BatchSettlementPropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| A failed element or terminal snapshot at zero grace | Each publication failure surfaces as an assertion error preserving the original cause. | [`BatchSettlementPropertyTest#aBrokenPublishedSnapshotCannotBeMistakenForMissingData`](../design/batch-settle-attribution.md#settle-attribution) |
| Request or deadline after prefixes of length 0–3 with a failure at any settled position or none | A stop affects unfinished positions only. Earlier failures retain identity and outrank cancellation. | [`BatchSettlementPropertyTest#anExternalStopOnlyReclassifiesUnfinishedPositions`](../design/batch-settle-attribution.md#settle-attribution) |
| Five accessor outcomes, entry flag and three accessor flag effects | The accessor runs once and cannot lose an incoming or newly raised interrupt. | [`BatchSettlementPropertyTest#diagnosticDetailReadsOnceAndCannotLoseInterruption`](../design/batch-settle-attribution.md#settle-attribution) |
| Hostile, self and null values across five diagnostic views | Internal rendering uses identity or the self marker without invoking user methods. | [`BatchSettlementPropertyTest#diagnosticsUseIdentityWithoutDispatchingToTheValue`](../design/batch-settle-attribution.md#settle-attribution) |
| All publication and listener orders with three payload shapes and two cancellation modes | The first publication fixes the result and interrupt bit and each distinct listener fires exactly once. | [`BatchSettlementPropertyTest#everyPublishAndListenerOrderHasOneAbsorbingResult`](../design/batch-settle-attribution.md#settle-attribution) |
| All triples of terminal kinds and every prefix of every settlement order | Each saved report retains its pending count, settled kinds and first failure in input order. | [`BatchSettlementPropertyTest#everyReportRetainsOnlyThePositionsSettledAtItsRead`](../design/batch-settle-attribution.md#settle-attribution) |
| Hostile exception, cancellation exception and error across repeated timed and plain reads | Every read wraps the original cause afresh without invoking its message or renderer. | [`BatchSettlementPropertyTest#failureReadsUseFreshWrappersWithoutCallingTheFailure`](../design/batch-settle-attribution.md#settle-attribution) |
| Five result shapes and cancellation before, after or absent at freeze | Freezing reuses the pinned termination and leaves delegate read counts unchanged. | [`BatchSettlementPropertyTest#freezingPinnedOutcomesDoesNotRereadTheDelegate`](../design/batch-settle-attribution.md#settle-attribution) |
| Three source outcomes crossed with readable, throwing and erroring delegates | Diagnostics redact unreadable results as UNKNOWN. Settlement bypasses cancelled payloads and propagates other read faults by identity. | [`BatchSettlementPropertyTest#onlyTheDiagnosticReaderDegradesAnUnreadableDelegateToUnknown`](../design/batch-settle-attribution.md#settle-attribution) |
| Four line separators and a throwing message accessor after a cancelled element | The report reads the first failure message once, ignores later messages and stays on one line. | [`BatchSettlementPropertyTest#onlyTheFirstFailureCanContributeToTheOneLineReport`](../design/batch-settle-attribution.md#settle-attribution) |


## [Race winners](../design/batch-race.md) <a id="batch-race"></a>

[`BatchRacePropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/BatchRacePropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Quorums 2–4, all narrower windows and absent, early or later misses | The deciding success stops refill and cancels each remaining candidate for quorum. | [`BatchRacePropertyTest#aNarrowWindowStopsClaimingAtTheDecidingSuccess`](../design/batch-race.md#race-decision) |
| Every nonempty rejected suffix and legal quorum of five with reverse-order accepted replies | A reachable quorum takes the accepted winners. Otherwise the scope and thrown error identify the first rejection beyond tolerance. | [`BatchRacePropertyTest#aRejectedSuffixLeavesExactlyTheAcceptedCapacity`](../design/batch-race.md#race-decision) |
| Both quorum decisions crossed with either position holding nested work | A win or deciding failure interrupts both losing executions, preserves parent attribution and confirms both exits. | [`BatchRacePropertyTest#bothDecisionsInterruptTheNestedLoserAndReleaseItsParent`](../design/batch-race.md#race-decision) |
| All event words of lengths 1–3 over five outcomes with every position order and legal quorum | The kth success or first insurmountable miss freezes the winning prefix, payloads and loser reasons. | [`BatchRacePropertyTest#everyRelabellingKeepsTheFirstDecisivePrefixAndItsPayloads`](../design/batch-race.md#race-decision) |
| Every undecided success and miss prefix for three of five before request, parent stop or deadline | An external stop preserves accepted positions and failures and determines the remaining cancellations. | [`BatchRacePropertyTest#externalStopRetainsAcceptedSuccessesAndToleratedFailures`](../design/batch-race.md#race-decision) |
| Every order and quorum of four repeated, equal and nullable replies with late events | Winners count positions and retain acceptance order and payload identity through late cancellation and replay. | [`BatchRacePropertyTest#repeatedAndEqualInputsAndNullRepliesEachOccupyOnePosition`](../design/batch-race.md#race-decision) |


## [Batch combine](../design/batch-terminal-combine.md) <a id="batch-terminal-combine"></a>

[`BatchCombinePropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/BatchCombinePropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| All eight null masks for three replies under both join policies | Stopping the queued combine leaves the successful element values readable and prevents combine entry. | `BatchCombinePropertyTest#cancellationAtTheCombineExecutorLeavesSuccessfulElementsReadable` |
| All orders of four positions with repeated and null replies under both policies | One combine starts after the last settlement and receives the values in input order. | `BatchCombinePropertyTest#everyCompletionOrderYieldsTheSameNullableProjection` |
| Window widths 1–3 with distinct declaration, admission and worker contexts | Every mapper and the combine see the admission context. Their writes leave caller and worker values intact. | `BatchCombinePropertyTest#mapperRefillAndCombineUseTheAdmittingCallersTtlAndRestoreTheWorker` |
| Successful handoff or rejection before or after six planned combine outcomes | Only pre-entry rejection replaces the planned result. Other outcomes retain their values or original causes. | [`BatchCombinePropertyTest#onlyARejectionBeforeExecutionCanReplaceThePlannedOutcome`](../design/batch-terminal-combine.md#combine-submission) |
| All triples of success, failure and cancellation across widths 1–4 and both join policies | Each entered mapper sees the capped width. Policy governs the executed prefix. Only three successes submit one combine. | `BatchCombinePropertyTest#onlyAllSuccessfulElementsReachTheCombineExecutor` |
| Mapping costs of 1, 5 and 9 seconds with total costs just below, at and above 10 seconds | The sum of mapping and queue time determines whether the combine can enter. | `BatchCombinePropertyTest#queueTimeAndMappingTimeShareOneBudget` |
| Explicit or inherited deadlines sampled before, at and after expiry without firing the timer | A late combine checkpoint attributes the shared deadline to both the terminal and the scope. | `BatchCombinePropertyTest#theCombineCheckpointCanDiscoverTheSharedDeadlineBeforeItsTimer` |


## [Submission](../design/task-group-submission.md) <a id="task-group-submission"></a>

[`TaskSubmissionPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/TaskSubmissionPropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Fail each group, member or terminal timer registration in turn | Rollback preserves the registration error, cancels the source and leaves no handoff or timer. | [`TaskSubmissionPropertyTest#failedDeadlineRegistrationRollsBackBeforeAnyHandoff`](../design/task-group-submission.md#group-admission) |
| Four throwable families thrown by handoff or task body | Only handoff failure skips execution and records rejection with the original cause. | [`TaskSubmissionPropertyTest#failureClassificationDependsOnWhereTheSameThrowableEscapes`](../design/task-group-submission.md#prepared-submission) |
| Rejection on either side of an adopted source under both policies | Fail-fast stops further handoffs while awaiting all runs eligible siblings and skips the combine. | [`TaskSubmissionPropertyTest#immediateRejectionStopsOnlyTheEligibleSuffixUnderFailFast`](../design/task-group-submission.md#group-admission) |
| All triples of five cleanup outcomes including repeated and original errors | Cancellation reaches each task and reports each cleanup failure by type in visit order, including repeated instances. | [`TaskSubmissionPropertyTest#recoveryVisitsEveryTaskAndSuppressesEachDistinctCauseOnce`](../design/task-group-submission.md#group-admission) |
| Transport cancellation mode and late command invocation | A claimed rejection outranks transport state and precludes entry into the body. | [`TaskSubmissionPropertyTest#rejectionClaimSurvivesTransportCancellationAndLateExecution`](../design/task-group-submission.md#prepared-submission) |
| Accepted or rejected work, planned success or failure and four queue times around expiry | Single and singleton outcomes agree. Rejection precedes expiry, which prevents entry even for a planned failure. | [`TaskSubmissionPropertyTest#singleAndSingletonUseTheSameWorkAndDeadlineBoundaries`](../design/task-group-submission.md#prepared-submission) |
| Preparation, registration or timer failure at each batch terminal | Rollback cancels every prepared task, revokes bindings, detaches any request and admits no user work. | [`TaskSubmissionPropertyTest#startupFailureLeavesNoPreparedWorkOrLiveBindings`](../design/task-group-submission.md#lifecycle-ownership) |


## [Task and scope outcomes](../design/task-termination-and-scope.md) <a id="task-termination-and-scope"></a>

[`TaskTerminationExitPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/TaskTerminationExitPropertyTest.java) · [`TaskTerminationOutcomePropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/TaskTerminationOutcomePropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| All slot exit orders of 1–3 cancelled tasks with a synchronous publication listener | The wait still fails inside final publication and succeeds permanently after the last tracker release. | [`TaskTerminationExitPropertyTest#aPublishedCancellationStillRequiresTrackerRelease`](../design/task-termination-and-scope.md#exit-wait) |
| All settlement orders and prefixes of 1–3 already published rejections | Even after slot release and publication, an exit wait must fail until the last rejected future settles. | [`TaskTerminationExitPropertyTest#aPublishedRejectionStillRequiresElementSettlement`](../design/task-termination-and-scope.md#exit-wait) |
| Throwing listener position and three retirement paths | Repeated retirement signals every slot once and aggregate exit occurs only after the final slot. | [`TaskTerminationExitPropertyTest#aThrowingListenerCannotLeakOrDoubleReleaseASlot`](../design/task-termination-and-scope.md#execution-claim) |
| Zero to two late runs before cancellation with either interrupt request | Abandonment frees the callable and slot but leaves transport pending until cancellation. | [`TaskTerminationExitPropertyTest#abandoningAWindowReleasesTheCaptureSeparatelyFromTransportSettlement`](../design/task-termination-and-scope.md#execution-claim) |
| Completion kind, settlement before or during the read and barrier guarantee | Ordinary settlement accepts any outcome while a failed guaranteed read surfaces the original cause. | [`TaskTerminationExitPropertyTest#barriersDistinguishASettledInputFromAnImpossibleWaitFailure`](../design/task-termination-and-scope.md#exit-wait) |
| Cancellation before slot release or success after release, with publication held last | Zero-time exit waits succeed permanently only after all three signals. | [`TaskTerminationExitPropertyTest#executionExitRequiresTheSlotAndSettlementAndPublication`](../design/task-termination-and-scope.md#exit-wait) |
| Normal or failing exit, cancellation mode and late failure | Both read-only views wait for worker exit and publish the same immutable observation. | [`TaskTerminationExitPropertyTest#observationWaitsForExitAndAllReadOnlyViewsShareTheSnapshot`](../design/task-termination-and-scope.md#completion-layers) |
| Five slot counts and 24 seeded claim, skip and exit histories | Every prefix agrees with independent pending, claimed and exited sets and preserves prior summaries. | [`TaskTerminationExitPropertyTest#recordSignalsAndSummaryMatchEveryPrefix`](../design/task-termination-and-scope.md#execution-claim) |
| Tracker state, structural depth, timeout, close grace and interrupt flag | Validation precedes self-wait, interruption precedes completion and close preserves interruption. | [`TaskTerminationExitPropertyTest#validationPrecedesSelfWaitAndInterruptionPrecedesCompletion`](../design/task-termination-and-scope.md#exit-wait) |
| Snapshot exception or error × all three source outcomes | A broken snapshot fails the observation once and leaves the original outcome intact. | [`TaskTerminationOutcomePropertyTest#brokenSnapshotTerminatesOnlyTheObservation`](../design/task-termination-and-scope.md#completion-layers) |
| Three source outcomes × both interrupt flags before and after settlement | The read-only view refuses cancellation and mirrors its source. | [`TaskTerminationOutcomePropertyTest#cancellationAttemptsOnTheViewNeverDecideTheSource`](../design/task-termination-and-scope.md#completion-layers) |
| All cancellation reasons and failure kinds with optional task names | Each factory exposes only its branch payload and preserves reason or cause identity. | [`TaskTerminationOutcomePropertyTest#factoriesKeepOnlyTheirOwnPayloadsForEveryReasonAndFailureKind`](../design/task-termination-and-scope.md#scope-termination) |
| All outcomes × every omitted fold handler and required factory argument | Null arguments fail before any handler runs, including unselected handlers. | [`TaskTerminationOutcomePropertyTest#nullChecksRunBeforeAnyHandlerEvenForAnUnselectedBranch`](../design/task-termination-and-scope.md#logical-termination) |
| Values, failure kinds and cancellation reasons × sources, flags and handlers | The outcome selects one branch and preserves payload identity across folds and future reads. | [`TaskTerminationOutcomePropertyTest#payloadAndSourceNeverSelectTheBranch`](../design/task-termination-and-scope.md#logical-termination) |
| All words of length 0–4 over seven outcomes, including a shared cancellation exception | Failures take precedence. Scope cancellation favors a direct cause while aggregate reads throw the first cancelled input. | [`TaskTerminationOutcomePropertyTest#scopeAndAggregateReadsRankTheSamePositionsDifferently`](../design/task-termination-and-scope.md#scope-termination) |
| All six settlement orders with failures at the first and last positions | The first failed input supplies the primary cause and failed result regardless of settlement order. | [`TaskTerminationOutcomePropertyTest#theFirstFailedInputWinsInEverySettlementOrder`](../design/task-termination-and-scope.md#scope-termination) |
| All three-source event words and settlement orders with both policies and optional combine | Only pending slots cascade and declaration order selects the primary failure across all result views. | [`TaskTerminationOutcomePropertyTest#thePolicyStopsOnlyUnsettledSlotsAndPrimaryFailureFollowsDeclarationOrder`](../design/task-termination-and-scope.md#scope-termination) |


## [Execution phase](../design/execution-future-simplification.md) <a id="execution-future-simplification"></a>

[`ExecutionPhasePropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/ExecutionPhasePropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Cancellation timing, interrupt request and successful or failing body | The executor receives the same command. A cancelled command stays skipped and only one run can enter before the phase becomes terminal. | `ExecutionPhasePropertyTest#handoffPreservesIdentityAndOnlyTheFirstRunCanEnter` |


## [Wrapping and extensions](../design/extension-and-wrapping.md) <a id="extension-and-wrapping"></a>

[`ExecutionWrappingPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/ExecutionWrappingPropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Inline or worker execution crossed with normal and exceptional completion | Only the body and its cleanup see the input, and the completed task releases its bindings. | [`ExecutionWrappingPropertyTest#applicationInputsAreVisibleOnlyInTheBodyAndItsFinally`](../design/extension-and-wrapping.md#scoped-task-snapshot) |
| Both callback nesting orders, thread placement, task presence and empty or populated TTL | Each callback sees its own capture and restores the caller’s task and TTL after failure. | `ExecutionWrappingPropertyTest#eachCallbackCapturesAtItsOwnBoundaryAndRestoresTheCompletingTask` |
| Normal return, user failure or entry cancellation followed by two retries | Only the first call replays the snapshot and every retry preserves the worker binding. | [`ExecutionWrappingPropertyTest#evenAnUnsuccessfulFirstCallConsumesItsCapture`](../design/extension-and-wrapping.md#scoped-task-snapshot) |
| All six execution orders of empty, mutable and failing captures | Each body sees its preparation copy and listeners see the restored worker value. | [`ExecutionWrappingPropertyTest#replayUsesTheIndividualPreparationSnapshotInAnyExecutionOrder`](../design/extension-and-wrapping.md#scoped-task-snapshot) |


## [Propagation](../design/cancellation-propagation.md) <a id="cancellation-propagation"></a>

[`CancellationPropagationDeadlinePropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/CancellationPropagationDeadlinePropertyTest.java) · [`CancellationPropagationPolicyPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/CancellationPropagationPolicyPropertyTest.java) · [`CancellationPropagationSignalPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/CancellationPropagationSignalPropertyTest.java)

The earlier [DeadlinesPropertyTest](../core/src/test/java/io/github/monadrome/parallelinscope/DeadlinesPropertyTest.java)
also runs under the property suite selector. It uses boundary values and seeded pairs
to check the [clock domain](../design/cancellation-propagation.md#deadline-clock-domain)
against integer arithmetic. Its four existing selectors are listed separately.

- `DeadlinesPropertyTest#remainingMatchesIntegerArithmetic` checks the sentinel and clamps elapsed differences to zero.
- `DeadlinesPropertyTest#afterSaturatesEveryPositiveOverflow` checks that nonnegative offsets saturate at `Long.MAX_VALUE` on overflow.
- `DeadlinesPropertyTest#afterKeepsRepresentableNegativeDurations` checks nonpositive offsets from a nonnegative clock.
- `DeadlinesPropertyTest#saturatedNanosConvertsOrSaturatesWithoutOverflow` checks signed second and nanosecond pairs against the long limits.

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Ordinary join and quorum race requiring one to three successes | A losing timer stops ordinary submission immediately but leaves race cancellation to the winner. | [`CancellationPropagationDeadlinePropertyTest#aTimerDispatchedInsideNotificationFollowsItsBindingPolicy`](../design/cancellation-propagation.md#token-commit) |
| No prior decision, parent or request cancellation just before, at or after the deadline | Prior decisions take precedence and expired bindings prevent task entry. | [`CancellationPropagationDeadlinePropertyTest#bindingUsesTheFirstDecisionAtTheExactDeadlineBoundary`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Permutations of success, failure, cancellation and expiry across four deadlines | Repeated release removes no other timer and only the outstanding deadline expires. | [`CancellationPropagationDeadlinePropertyTest#eachRetiringBindingRevokesOnlyItsOwnTimer`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Manual clock steps through and past expiry | Remaining time accounts for elapsed time since resolution and stops at zero. | [`CancellationPropagationDeadlinePropertyTest#elapsedTimeSinceResolutionConsumesBudgetRegardlessOfClockSteps`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Positive durations near saturation × readings × ceilings | Exact integer arithmetic caps the duration, then the sum, then applies the enclosing limit. | [`CancellationPropagationDeadlinePropertyTest#explicitTimeoutRespectsBothTheFiniteLimitAndTheEnclosingDeadline`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Signed endpoints × translations that stay finite and representable | Clamped exact differences are invariant under translation of both endpoints. | [`CancellationPropagationDeadlinePropertyTest#finiteRemainingTimeIsInvariantUnderRepresentableTranslation`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Signed readings × enclosing limits, including both extrema | Inheriting a timeout preserves the supplied ceiling even after expiry. | [`CancellationPropagationDeadlinePropertyTest#inheritedDeadlinePreservesTheCeilingAtEveryClockReading`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Clock ticks around the largest finite deadline with sentinel controls below the maximum tick | The finite endpoint expires at equality and the checkpoint commits timeout. | [`CancellationPropagationDeadlinePropertyTest#largestFiniteDeadlineExpiresInclusively`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Readings × absent, expired, finite and unbounded ceilings | Inheritance needs a source and copies its limit to both context and token. | [`CancellationPropagationDeadlinePropertyTest#resolutionRequiresAnActualSourceAndPreservesEvenExpiredCeilings`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Five signed second values × nine nanosecond offsets around both long limits | Counts clamp to the signed range. A one-nanosecond step advances the result only when both counts fit. | [`CancellationPropagationDeadlinePropertyTest#signedNanosecondsSaturateOnlyOutsideTheLongRange`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Primary scheduler acceptance, rejection or cancellation and three fallback choices | The inherited timer gets first refusal and only an unenforceable live deadline propagates rejection. | [`CancellationPropagationDeadlinePropertyTest#theInheritedTimerHasFirstRefusalAndOnlyALiveTokenNeedsAFallback`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Three deadline levels, signed clock boundaries and independent foreign clock changes | The root clock and earliest deadline give a nonincreasing remaining time matching exact arithmetic. | [`CancellationPropagationDeadlinePropertyTest#tokenAndTaskReadTheRootClockAndTheEarliestDeadlineOnTheirPath`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Raw or wrapped failing source settled before or after aggregation | Aggregation waits for settlement without rendering or replacing the original failure. | [`CancellationPropagationPolicyPropertyTest#aggregationDoesNotRenderPreservedFailuresOrChangeTheirIdentity`](../design/cancellation-propagation.md#bind-protocol) |
| Both orders and all pairs of request success, failure and cancellation | Each signal cancels only its derived token and leaves the base and sibling independent. | [`CancellationPropagationPolicyPropertyTest#eachRequestSignalCancelsOnlyItsOwnDerivedOptions`](../design/cancellation-propagation.md#explicit-request-cancellation-inputs) |
| All source outcomes, batch terminals and legal join policies | A completed request cancels the scope and every bound task before handoff. The source retains its outcome. | [`CancellationPropagationPolicyPropertyTest#everyPrecompletedSourceStopsAllBoundPositionsBeforeHandoff`](../design/cancellation-propagation.md#explicit-request-cancellation-inputs) |
| All batch terminals with timeout delivery paused after commit | Assembly failure detaches the request before timeout delivery resumes and preserves the original failure. | [`CancellationPropagationPolicyPropertyTest#failedAssemblyDetachesTheRequestWhileTimeoutNotificationIsPaused`](../design/cancellation-propagation.md#explicit-request-cancellation-inputs) |
| All three-task outcome words, four binding positions and both policies | Every prefix obeys the selected stopping rule and submission gates ordinary drain. | [`CancellationPropagationPolicyPropertyTest#firstNonSuccessOrFullSettlementDecidesEachPrefix`](../design/cancellation-propagation.md#join-policy) |
| Widths 2–3 with earlier work held, two trigger positions, three stop causes and all policy choices | Only await-all refills after a miss. The trigger keeps its own attribution even if siblings are cancelled. | [`CancellationPropagationPolicyPropertyTest#settlingLaterPositionsEitherRefillsOrStopsAccordingToPolicy`](../design/cancellation-propagation.md#join-policy) |
| Both parent policies and default or explicit child policies | The child alone decides whether its sibling runs after failure and the parent survives. | [`CancellationPropagationPolicyPropertyTest#theChildSelectsItsOwnJoinPolicyEvenWhenTheParentAwaitsAll`](../design/cancellation-propagation.md#join-policy) |
| Both parent policies crossed with default and explicit child policies | The child policy alone decides whether later input positions run after failure. | [`CancellationPropagationPolicyPropertyTest#theInnerBatchChoosesItsOwnPolicy`](../design/cancellation-propagation.md#join-policy) |
| Three timer delays with source-first or timeout-first settlement | The derived timer can cancel its source and always retires without deciding the token. | [`CancellationPropagationSignalPropertyTest#aDerivedTimeoutHasNoAuthorityToDecideTheToken`](../design/cancellation-propagation.md#bind-protocol) |
| Join policy, cancellation source, before or after bind and completed prefix length | Every pending task receives interrupting cancellation and completed values survive. | [`CancellationPropagationSignalPropertyTest#boundWorkReceivesInterruptionOnEitherSideOfBinding`](../design/cancellation-propagation.md#every-framework-cancellation-interrupts) |
| Three committed cancellation states and every throwing listener position | Registered callbacks see committed state before work cancellation despite reentry and failure. | [`CancellationPropagationSignalPropertyTest#callbacksSeeTheDecisionAndPendingWorkEvenWithReentryAndFailure`](../design/cancellation-propagation.md#token-commit) |
| Source outcome and one to four alternating transform and catch steps | Callback order and result match Guava while derived views inherit the task deadline without a slot. | `CancellationPropagationSignalPropertyTest#derivedChainsPreserveTheTaskBudgetAndFollowGuavaTransport` |
| All orders of success, failure, cancellation and timeout under ordinary and quorum joins | The first decision fixes token state, notification and each task outcome for every prefix. | [`CancellationPropagationSignalPropertyTest#firstDecisionSurvivesEveryLaterRequest`](../design/cancellation-propagation.md#token-commit) |
| Success payloads, failure, task or signal cancellation and interrupt request | Signals discard values and mirror non-success while pending cancellation reaches the work with its interrupt bit. | [`CancellationPropagationSignalPropertyTest#independentSignalsCommunicateNoPayloadAndOnlyPendingCancellationReachesWork`](../design/cancellation-propagation.md#bind-protocol) |
| Failure or cancellation inserted at every position among one, two or four siblings | Losing fail-fast still interrupts every sibling and submission before the winner returns. | [`CancellationPropagationSignalPropertyTest#losingFailFastStillInterruptsBeforeTheWinningListenerReturns`](../design/cancellation-propagation.md#token-commit) |
| Five root decisions with an undecided or independently settled middle token | Earlier child decisions isolate subtrees and descendants inherit the applicable origin and reason. | [`CancellationPropagationSignalPropertyTest#propagationStopsAtDecidedNodesAndPreservesEachSubtreeOrigin`](../design/cancellation-propagation.md#token-commit) |
| Three registration failure types crossed with all source terminal outcomes | The original registration fault escapes and subsequent source settlement cannot cancel the token. | [`CancellationPropagationSignalPropertyTest#registrationFailureDetachesEvenAnAlreadyStoredCallback`](../design/cancellation-propagation.md#explicit-request-cancellation-inputs) |
| Signal success, failure or cancellation at four subscription boundaries | Earlier terminal decisions survive and every live subscription records caller cancellation. | [`CancellationPropagationSignalPropertyTest#sharedSourceAffectsOnlyLiveSubscriptions`](../design/cancellation-propagation.md#explicit-request-cancellation-inputs) |
| Three source outcomes completed before or inside cancellation notification | The first decision fixes caller attribution during and after notification. | [`CancellationPropagationSignalPropertyTest#sourceCompletionDuringNotificationCannotReattributeTheWinner`](../design/cancellation-propagation.md#explicit-request-cancellation-inputs) |
| Both join policies, zero to three tasks and every submission completion position | The token completes with the tasks while the aggregate also waits for submission. | [`CancellationPropagationSignalPropertyTest#taskCompletionAndSubmissionCompletionHaveSeparateSignals`](../design/cancellation-propagation.md#bind-protocol) |


## [Group cancellation](../design/task-group-cancellation.md) <a id="task-group-cancellation"></a>

[`GroupCancellationPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/GroupCancellationPropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Three parent budgets crossed with five member and five terminal budgets | Admission fixes parent, inputs and minimum deadlines, arming only strictly tighter child timers. | [`GroupCancellationPropertyTest#admissionFixesTheParentInputsAndAllTimersBeforeAnyHandoff`](../design/task-group-cancellation.md#group-deadline) |
| Tighter member or terminal budget under both join policies | At expiry every pending task inherits the timeout and the queued body never runs. | [`GroupCancellationPropertyTest#eitherTighterDeadlineCancelsTheGroupBeforeAWaitingCommandCanRun`](../design/task-group-cancellation.md#group-deadline) |
| Nine delegate outcomes and four token decision timings | Cancellation shape and the decision at settlement determine the frozen reason across views. | [`GroupCancellationPropertyTest#onlyACommittedDecisionAtSettlementCanReclassifyTheOuterFailure`](../design/task-group-cancellation.md#outcome-attribution-mapping) |
| Member or terminal calling directly or through a nested task | Self-close and exit waits fail before cancellation, allowing normal convergence. | [`GroupCancellationPropertyTest#selfWaitIsRejectedBeforeCancellationInBothMemberAndTerminal`](../design/task-group-cancellation.md#close-and-execution-exit) |


## [Interruption](../design/interruption-contract.md) <a id="interruption-contract"></a>

[`InterruptionAbortPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/InterruptionAbortPropertyTest.java) · [`InterruptionBoundaryPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/InterruptionBoundaryPropertyTest.java) · [`InterruptionCheckpointPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/InterruptionCheckpointPropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Outside, cancelled or expired context with normal or throwing abort | Late aborts run on the registering thread only for a cancelled or expired task. | [`InterruptionAbortPropertyTest#lateRegistrationRunsSynchronouslyAndFailureDoesNotEscape`](../design/interruption-contract.md#checkpoint-waits) |
| All close, exit, register and commit orders under success or cancellation | Each live registration fires once on cancellation and exits remove their listeners. | [`InterruptionAbortPropertyTest#registrationsEndIndividuallyAtCloseExitOrCommit`](../design/interruption-contract.md#checkpoint-waits) |
| Hook permutations and every choice of a withdrawn hook or none | Every active hook runs and each active failure type earns one debug record. | [`InterruptionAbortPropertyTest#throwingAbortsAreIsolatedAndLoggedOncePerActiveFailure`](../design/interruption-contract.md#checkpoint-waits) |
| Successful or failed body with permitted or denied flag restoration | Only the exact restoration denial escapes, the worker flag reflects restoration and the task outcome remains readable. | [`InterruptionBoundaryPropertyTest#aRejectedFlagRestoreStillLeavesAReadableTerminalResult`](../design/interruption-contract.md#borrowed-thread-isolation) |
| Queued widths 1 and 3 with either caller interrupt state | Close preserves the flag and executor, cancels every position and prevents entry on replay. | [`InterruptionBoundaryPropertyTest#closingAQueuedBatchPreservesTheCallerFlagAndExecutor`](../design/interruption-contract.md#caller-interruption) |
| Prepared and plain tasks across four stages and both interrupt flags | Metadata preserves flag and termination identity while execution state matches the direct slot. | [`InterruptionBoundaryPropertyTest#metadataReadsIgnoreTheCallersInterruptAndLeaveEachExecutionUntouched`](../design/interruption-contract.md#state-query-methods) |
| Three root decisions crossed with local parent cancellation or timeout | The leaf observes the nearest parent’s local decision or the root decision that parent already accepted before notification. | [`InterruptionBoundaryPropertyTest#nearestCommittedAncestorWinsDuringNestedNotifications`](../design/interruption-contract.md#checkpoint-waits) |
| Entry and outer flags with inner set, clear, failure or self-cancellation | Each body starts clear and restores its own borrowed entry flag for the next caller. | [`InterruptionBoundaryPropertyTest#nestedRunsRestoreEachBorrowersEntryFlag`](../design/interruption-contract.md#borrowed-thread-isolation) |
| Six value or failure shapes with live, withdrawn or sibling abort | Only an abort on this execution reclassifies ordinary outcomes and errors remain failures. | [`InterruptionBoundaryPropertyTest#onlyAnAbortOfThisExecutionChangesAnOrdinaryValueOrException`](../design/interruption-contract.md#checkpoint-waits) |
| Every terminal and outcome with both caller flags and changing flags on reread | Reads preserve the current flag and the frozen value or cause without running work again. | [`InterruptionBoundaryPropertyTest#repeatedReadsPreserveTheFrozenDecisionAndTheCurrentInterruptFlag`](../design/interruption-contract.md#caller-interruption) |
| Timed and untimed waits outside a scope or under normal, cancelled or expired execution | Interruption restores the flag and preserves the cause on translation, while timed expiry returns false. | [`InterruptionCheckpointPropertyTest#anInterruptedWaitRestoresTheFlagAndPreservesItsCause`](../design/interruption-contract.md#checkpoint-waits) |
| Inner context state and incoming interrupt bit | Budget queries use the active clock without committing expiry or disturbing the outer context or flag. | [`InterruptionCheckpointPropertyTest#budgetReadsPreserveTheStackInterruptAndPendingExpiry`](../design/interruption-contract.md#state-query-methods) |
| Raw and ordinary checkpoints across context states and interrupt flags | Only committed cancellation earns the marker and a bare interrupt remains unmarked. | [`InterruptionCheckpointPropertyTest#checkpointMarkersRequireACommittedDecision`](../design/interruption-contract.md#task-code-rules) |
| Signed time-unit boundaries, duration overloads, readiness and three scope caps | Semaphore and future calls forward the capped remaining budget once and match a single JDK attempt. | [`InterruptionCheckpointPropertyTest#durationAndUnitOverloadsMatchSingleJdkAttempts`](../design/interruption-contract.md#checkpoint-waits) |
| First clock advance and final value or expiry | Each retry receives the initial budget less elapsed ticks and only expiry cancels the scope. | [`InterruptionCheckpointPropertyTest#earlyTimeoutsRetryWithExactlyTheRemainingScopeBudget`](../design/interruption-contract.md#checkpoint-waits) |
| Eight ready adapter calls in cancelled or expired scopes | Entry rejection precedes resource reads, acquisition and queue changes. | [`InterruptionCheckpointPropertyTest#evenReadyResourcesAreUntouchedOnRejectedEntry`](../design/interruption-contract.md#checkpoint-waits) |
| Rotations of null, throwable values, failures and foreign cancellation | Reads match completed futures and leave no interrupt window or reader cancellation. | [`InterruptionCheckpointPropertyTest#foreignOutcomesLeaveNoWaitWindowOrCancellationOnTheReader`](../design/interruption-contract.md#checkpoint-waits) |
| Nonpositive budgets and latches requiring one to four releases | Each poll attempts once and first sees success after the last release. | [`InterruptionCheckpointPropertyTest#onePollCannotConsumeTheEventWhichArrivesAfterIt`](../design/interruption-contract.md#checkpoint-waits) |
| Timed or untimed get, wake kind and five local or direct-parent decisions | Only a winning local or parent deadline gives a timed get its ordinary timeout. | [`InterruptionCheckpointPropertyTest#onlyAnExpiryWinnerCanEndATimedWaitNormally`](../design/interruption-contract.md#checkpoint-waits) |
| Context state crossed with direct, wrapped and unrelated exceptions or errors | Direct cancellation escapes by identity and other inputs consult the checkpoint. | [`InterruptionCheckpointPropertyTest#onlyAnOuterCancellationBypassesTheCheckpoint`](../design/interruption-contract.md#task-code-rules) |
| Requested permits and cancellation after acquisition | A successful debit reaches the caller exactly once and the next checkpoint observes cancellation. | [`InterruptionCheckpointPropertyTest#successfulAcquisitionIsDeliveredEvenWhenCancellationFollowsTheDebit`](../design/interruption-contract.md#checkpoint-waits) |


## [Executor dependencies](../design/task-graph.md) <a id="task-graph"></a>

[`TaskGraphPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/TaskGraphPropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Failure at each target index, retry and duplicate insertions | A failed read publishes no prefix. Only new edges invalidate the cached report. | `TaskGraphPropertyTest#abortedAdmissionsPublishNoPrefixAndOnlyNewEdgesChangeTheSnapshot` |
| Every prepared terminal × worker success or failure | The assigned worker is the target even when user code fails. | [`TaskGraphPropertyTest#allBatchAndGroupTerminalsSelectTheWorkerEvenWhenItsBodyFails`](../design/task-graph.md#admission-points) |
| Colliding labels × default selection before or after registration | Builder reuse isolates names and counters across runtimes sharing a borrowed executor. | [`TaskGraphPropertyTest#builderReuseFreezesNamesAndCountersButBorrowsTheSamePool`](../design/task-graph.md#executor-binding) |
| Every edge subset on one to three nodes × edge and registration orders | Transitive closure predicts cyclic components. Every reported cycle closes on real edges. | `TaskGraphPropertyTest#everyGraphThroughThreeNodesMatchesTransitiveClosure` |
| All pairs of repeated, distinct and hostile executor references | Only identical references share keys, without consulting user equality. | [`TaskGraphPropertyTest#executorKeysUseReferenceIdentityWithoutCallingUserEquality`](../design/task-graph.md#executor-binding) |
| Case variants, colliding suffixes, independent space padding and blank names | Every distinct executor label registers separately. Equal copies retrieve the same entry. Blank names fail. | [`TaskGraphPropertyTest#executorLookupPreservesExactLabelsEvenForHashCollisions`](../design/task-graph.md#executor-binding) |
| Top-level or nested × declared producer × member failure | Only the structural caller adds edges, including the selected combine and any declared producer. | [`TaskGraphPropertyTest#onlyTheStructuralCallerDependsOnTheDeclaredTargets`](../design/task-graph.md#admission-points) |
| Seeded graphs of 4–12 nodes at four densities × both orders on each axis | Edge aliases, components and cycle witnesses agree with reachability after reordering. | `TaskGraphPropertyTest#sparseAndDenseGraphsPreserveCyclesUnderReordering` |


## [Task identity](../design/task-identity.md) <a id="task-identity"></a>

[`TaskIdentityPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/TaskIdentityPropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Repeated race and group names, sizes 1–4 and every failure mask before the final winner | Only elements of a single race share a unit ID. Each group run, member and combine receives a fresh ID. | `TaskIdentityPropertyTest#eachAdmissionMintsFreshIdentitiesAndOnlyBatchElementsShareAUnit` |
| Generated case variants, colliding suffixes and independent space padding | Exact labels round-trip through maps and equal labels in different task ID spaces never alias. | `TaskIdentityPropertyTest#unitAndRunLabelsRoundTripWithoutColliding` |


## [Task group observability and verification](../design/task-group-observability%2Dand-verification.md) <a id="observations"></a>

[`GroupObservabilityPropertyTest`](../core/src/test/java/io/github/monadrome/parallelinscope/GroupObservabilityPropertyTest.java)

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Sizes around every bucket boundary × optional skipped combine | Exactly one bucket advances for the number of declared positions. | `GroupObservabilityPropertyTest#declaredSlotsSelectExactlyOneSizeBucketIncludingSkippedCombines` |
| Signed submission times × zero or positive wait and execution intervals | Wait and execution sum to total time except for the two-zero never-started sentinel. | `GroupObservabilityPropertyTest#durationSegmentsSurviveNegativeAndCoincidentClockReadings` |
| Exact and fallback operation names × outstanding counts from zero to three | Unconfirmed scopes count nonempty reports and unconfirmed exits sum their multiplicities. | `GroupObservabilityPropertyTest#eachUnconfirmedRunContributesOneScopeAndItsOwnOutstandingMultiplicity` |
| Three instrumentation modes × all failure masks for three tasks × repeated reads | Results match each mask and counters advance once per frozen return. | `GroupObservabilityPropertyTest#frozenResultsCountOnceAcrossInstrumentationModes` |
| Run identities and timestamps × three group outcomes | Every summary carries the report. Only a successful termination carries it as a value. | `GroupObservabilityPropertyTest#groupPayloadAndLogicalOutcomeRemainSeparate` |
| Three independent intervals × presence of skipped and missing positions | Each timed interval counts even at zero. The two untimed categories count independently. | `GroupObservabilityPropertyTest#independentTimingSegmentsCountZeroDurationsAndDistinguishMissingSamples` |
| Configuration order × case-sensitive names × scope kinds | Each prefix updates the copied name or fallback bucket for its own kind only. | `GroupObservabilityPropertyTest#operationNamesAreCopiedAndRoutedByExactNameAndKind` |
| Every outcome word ending in success up to length four, followed by an adopting group | A winning race retains each failure in its totals. Adopted members contribute no dispatch sample. | `GroupObservabilityPropertyTest#winningRaceCountsOrdinaryFailuresAndAdoptedMembersHaveNoDispatchTime` |
