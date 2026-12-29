# Core properties by design document

Find the decision in the [design routes](../design/AGENTS.md#invariant-owners),
then use the corresponding table to see which inputs vary and what a failure means.
Each row gives one JUnit method and its primary design reference. Cross-cutting
checks appear once. Internal checks can support a design decision without making
every detail of the fixture a public guarantee.

The [replay instructions](testing.md#property-checks) run the full suite.
To run a single row, copy its selector into the same command. For example,

```sh
mvn -pl core test-compile surefire:test@default-test '-Dtest=DependencyGraphPropertyTest#everyGraphThroughThreeNodesMatchesTransitiveClosure'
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

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Four name stems crossed with independent leading and trailing whitespace | Names remain verbatim, blanks fail and fresh same-name keys cannot read results or values. | [`GroupDraftPropertyTest#namesRetainSpacesAndOnlyTheOriginalKeyCanAddressItsValue`](../design/group-one-shot-api-refactor-codex.md#typed-declaration-keys) |
| Saved stages, foreign and owner threads, successful admission, closed runtime or missing parent | Only the current stage transfers ownership and even a refused run consumes that stage. | `GroupDraftPropertyTest#onlyTheCurrentStageCanTransferOwnershipEvenWhenAdmissionFails` |
| Seven sizes through 65, three adoption patterns and both release directions | Keyed and positional values follow declaration order while only dispatched tasks capture TTL. | [`GroupValuesPropertyTest#replacingMembersWithAdoptedValuesChangesOnlyHandoffsAndCopies`](../design/group-one-shot-api-refactor-codex.md#typed-declaration-keys) |
| Both key orders, optional extra member and ordinary, successful or failed terminal roles | Each run gets a distinct ID and later cross-thread reads retain its own positions, values and failures. | [`GroupValuesPropertyTest#reusingKeysAcrossRunsCannotRedirectAReadOfEarlierSlots`](../design/group-one-shot-api-refactor-codex.md#typed-declaration-keys) |

## [Options and results](../design/task-group-api-and-options.md) <a id="task-group-api-and-options"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| All terminals with null elements, empty copies, missing parents and closed runtime retries | The first closed call records one refusal. A stale retry never reenters admission, reads input or hands off work. | [`BatchDeclarationPropertyTest#admissionAndCopyFailuresConsumeWithoutRegisteringOrRunning`](../design/task-group-api-and-options.md#batch-declaration) |
| All terminals on null, empty and populated inputs with stale, foreign and invalid calls | Thread and stage guards precede argument checks. Only a legal transition consumes the current stage. | [`BatchDeclarationPropertyTest#invalidTransitionsPreserveOnlyTheCurrentOwnerStage`](../design/task-group-api-and-options.md#batch-declaration) |
| Both join policies, four size estimates and six quorum boundaries | Policy and lower-bound errors preserve the draft. The copied length determines the upper bound after consumption. | [`BatchDeclarationPropertyTest#onlyValidationRequiringACopyConsumesTheRaceChoice`](../design/task-group-api-and-options.md#batch-declaration) |
| Invalid names and durations, saturated roots and nested shorter, equal, longer or inherited limits | Shortcuts and options agree on defaults and validation. Both cap the child deadline at the remaining parent budget. | [`BatchDeclarationPropertyTest#shortcutsAndOptionsHaveTheSameDefaultsAndValidation`](../design/task-group-api-and-options.md#batch-declaration) |
| Three parallelism limits and both policies with interleaved valid and invalid writes | Each draft keeps its deadline and the last valid width, policy and binding independently of its sibling. | [`BatchDeclarationPropertyTest#successfulWritesBelongOnlyToTheirDraftAndInvalidWritesLeaveThemIntact`](../design/task-group-api-and-options.md#batch-declaration) |
| All terminals with a successful copy or a checked or unchecked copy failure | Reentry at the first input read sees a consumed draft. A failed copy preserves its exception and starts no work. | [`BatchDeclarationPropertyTest#theFirstInputReadAlreadySeesAConsumedDraft`](../design/task-group-api-and-options.md#batch-declaration) |
| Both policies and all request states with empty or populated inline groups and a stopped clock | Rejected edits preserve bindings and policy, and completed requests cancel populated groups synchronously. | [`GroupDraftPropertyTest#rejectedSettingsLeaveBindingsPolicyAndSignalOnTheCurrentStart`](../design/task-group-api-and-options.md#scope-options) |
| Every pair of rejection and callback failure positions before the final message | Each attempted delivery loses only the failed records and later messages still run. | [`JoinAndRecoveryPropertyTest#failedDiagnosticDeliveryDoesNotPoisonLaterMessages`](../design/task-group-api-and-options.md#logging) |
| Inherited or explicit budget, parent binding present or absent and four option versions | Context edits change only the selected binding and keep the single-task width and budget. | [`OptionIsolationPropertyTest#contextEditsKeepTheSingleTaskBudgetAndWidth`](../design/task-group-api-and-options.md#scope-options) |
| Timeout, width, cleanup and join policy combinations in opposite edit orders | Independent edits commute and each earlier options object retains its own settings. | [`OptionIsolationPropertyTest#independentEditsCommuteAndPreserveEarlierBatchOptions`](../design/task-group-api-and-options.md#scope-options) |
| Five signed second boundaries crossed with three nanosecond offsets | Timeout requires a positive duration while cleanup also accepts zero. | [`OptionIsolationPropertyTest#timeoutAndCleanupDifferOnlyAtZero`](../design/task-group-api-and-options.md#scope-options) |
| Requested widths × snapshot sizes after shrinking × timing modes | The width is capped by the new size without losing the original request or unit identity. | [`ResolutionAndSnapshotPropertyTest#snapshotWidthUsesTheOriginalRequestAfterShrinkingAndGrowing`](../design/task-group-api-and-options.md#scope-options) |
| Four rejection policies × raw, TTL-wrapped and direct executors | Inspection sees discard policies through TTL while submission and ownership retain the supplied object. | [`RuntimeAdmissionPropertyTest#policyInspectionUnwrapsTtlWhileSubmissionAndOwnershipUseTheSuppliedExecutor`](../design/task-group-api-and-options.md#queue-admission) |

## [Group lifecycle](../design/task-group-lifecycle.md) <a id="task-group-lifecycle"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Inherited, shadowed and filtered bindings under nested failure and expired entry | Each unwind restores the exact enclosing task and binding without entering the expired body. | [`ContextReplayPropertyTest#aNestedFailureAndAnExpiredEntryBothRestoreTheOuterStack`](../design/task-group-lifecycle.md#scope-inputs) |
| Batch sizes 1–4 with plain mapping, a combine or every valid race quorum | Each admitted command uses the original tenant and restores the unrelated releasing task. | [`ContextReplayPropertyTest#refillAndTerminalUseTheAdmissionInputsOnAnUnrelatedCompletingTask`](../design/task-group-lifecycle.md#scope-inputs) |
| Three inheritance choices crossed with request, checkpoint and child failure | Input filters leave structural parent, deadline, TTL and cancellation direction unchanged. | [`GroupSchedulePropertyTest#filteringInputsCannotChangeTheStructuralParentOrAncestorCancellation`](../design/task-group-lifecycle.md#decoupled-parents) |
| All source outcomes with and without a throwing early listener | The report, late observation and aggregate values agree despite listener failure. | [`GroupSettlementPropertyTest#failingValueListenersAndLateObserversSeeTheSameCommittedOutcome`](../design/task-group-lifecycle.md#group-convergence) |
| Parent limits × explicit ceilings × parent assignment order | Structural metadata and the default ceiling follow the caller. The token inherits the cancellation clock and tighter limit. | [`ResolutionAndSnapshotPropertyTest#cancellationParentSuppliesTheClockWhileStructuralParentSuppliesTheDefaultCeiling`](../design/task-group-lifecycle.md#decoupled-parents) |
| One, two or four pending commands × repeated close calls | Late work is rejected. Captured tasks drain in reverse and each remaining command prevents quiescence. | [`RuntimeAdmissionPropertyTest#closeSeparatesCapturedWorkFromNewSubmissions`](../design/task-group-lifecycle.md#runtime-quiescence) |
| Open or closed × nonpositive waits × interrupted callers and null input | Validation precedes interrupt consumption, which precedes reading the runtime state. | [`RuntimeAdmissionPropertyTest#quiescenceChecksTheArgumentThenTheCallerThenTheRuntime`](../design/task-group-lifecycle.md#runtime-quiescence) |
| Admission counts × result-first and exit-first schedules | Settlement and exit shrink separate counts. Earlier snapshots remain unchanged. | [`RuntimeAdmissionPropertyTest#snapshotsCountOutstandingSignalsIndependentlyOfLogicalSettlement`](../design/task-group-lifecycle.md#runtime-quiescence) |
| Two name stems with all pairs of six ASCII and Unicode padding choices | Blank names fail and a differently typed same-name key stays absent in live and captured inputs. | [`ScopeInputsPropertyTest#diagnosticNamesAndBoundTypesCannotSupplyMissingValues`](../design/task-group-lifecycle.md#scope-inputs) |
| All six owner-close orders across five intermediate binding sources | Revocation follows grant ownership and earlier shallow snapshots remain readable. | [`ScopeInputsPropertyTest#onlyTheGrantOwnerCanRevokeALookupAndSavedSnapshotsStayDetached`](../design/task-group-lifecycle.md#scope-inputs) |
| All pairs of four-key masks and every removed key | Projection commutes with removal and preserves earlier branches by reference. | [`ScopeInputsPropertyTest#projectionAndRemovalCommuteAcrossIndependentBranches`](../design/task-group-lifecycle.md#scope-inputs) |
| Every pair of input source choices with four key masks | Only the last source and each last explicit binding affect resolution across group, batch and task. | [`ScopeInputsPropertyTest#theLastSourceAndLastExplicitValuesResolveIndependently`](../design/task-group-lifecycle.md#scope-inputs) |

## [Adopted futures](../design/task-group-adopted-futures.md) <a id="task-group-adopted-futures"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| All source outcomes and both cancellation histories with distinct connection and settlement windows | Final times fall in their own measured windows while pre-cancelled reports keep zero times. | [`GroupAdoptionPropertyTest#convergenceTimesAreFixedEvenWhenCancellationPrecedesConnection`](../design/task-group-adopted-futures.md#adopted-exit) |
| Shared resource delivered on success or after request cancellation or sibling failure | No scope closes the shared value, even after the late source drains. | `GroupAdoptionPropertyTest#evenLateAliasedValuesRemainOwnedByTheApplication` |
| Incoming or read-time interruption and three failure shapes | Retry reads with a clear flag, restores it afterward and preserves the selected cause or cancellation. | `GroupAdoptionPropertyTest#interruptedReadRetriesWithoutChangingTheSelectedFailure` |
| Four registration behaviors crossed with both join policies and prior cancellation | Registration failure replaces only a pending result and sibling entry respects the policy. | `GroupAdoptionPropertyTest#registrationFailureCanOnlyReplaceAPendingOutcome` |
| Exit retry accepted, retained before refusal or settled during registration | Repeated callbacks release only the rejected slot and leave the frozen failure and exit set intact. | [`GroupAdoptionPropertyTest#repeatedNotificationsReleaseOnlyTheirOwnSlotAndNeverPatchFrozenResults`](../design/task-group-adopted-futures.md#adopted-exit) |
| Throwing listener on either source with request cancellation or sibling failure | Both sources receive interrupting cancellation and exit, preserving the original decision. | `GroupAdoptionPropertyTest#sourceListenerErrorsCannotStrandAnotherSlot` |
| Reentrant append, combine, submission or no stage change during periodicity checks | Only a current, valid stage may adopt a one-shot source after the query returns. | `GroupDraftPropertyTest#periodicityIsCheckedOnlyAfterValidationAndCannotReviveAnOldStage` |
| All four preparation failure positions around three cancellation-refusing sources | Rollback cancels every source but only attached slots keep the runtime busy. | [`GroupDraftPropertyTest#preparationRollbackOnlyWaitsForTheAttachedPrefix`](../design/task-group-adopted-futures.md#adopted-exit) |

## [Group combine](../design/task-group-terminal-combine.md) <a id="task-group-terminal-combine"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Both combine names, implicit or explicit inheritance and four admission outcomes | All spellings share success gating, inherited deadline and rejection or cancellation attribution. | `GroupSchedulePropertyTest#bothCombineNamesAndOmittedOptionsHaveTheSameGateAndDeadline` |
| Guard enabled or disabled with inline, deferred or worker execution | Only a guarded synchronous run on the submitter fails admission. | [`PreparedExecutionPropertyTest#onlySynchronousExecutionOnTheSubmittingThreadViolatesAnInlineGuard`](../design/task-group-terminal-combine.md#combine-inline-guard) |

## [Synchronous return](../design/synchronous-scope-exit.md) <a id="synchronous-scope-exit"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Each terminal with copy time below, at and above the budget | Only elapsed time since admission counts. Expiry during copying prevents mapper entry. | [`BatchDeclarationPropertyTest#copyingConsumesBudgetButDeclarationAndInitialChecksDoNot`](../design/synchronous-scope-exit.md#batch-observation-barrier) |
| Sequential and insertion-ordered inputs mutated before admission and at first handoff for each terminal | Results retain the admission order and object identities without indexed traversal of the linked list. | [`BatchDeclarationPropertyTest#referencesAreTakenAtAdmissionAndSurviveSourceMutationAtHandoff`](../design/synchronous-scope-exit.md#batch-observation-barrier) |
| An interrupted cleanup wait for a mapper, combine or losing candidate | The exit wait retries with positive budget, confirms exit and publication, and restores the caller flag. | [`BatchExitPropertyTest#anInterruptAtCleanupStillAllowsExecutionAndPublicationToDrain`](../design/synchronous-scope-exit.md#interruption-and-bounded-cleanup) |
| A held mapper, combine or losing candidate before and after late exit | Zero grace freezes one outstanding execution and a missing observation even after actual exit. | [`BatchExitPropertyTest#lateExecutionExitCannotRepairTheZeroGraceSnapshot`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Four input size estimates crossed with four width limits | The initial queue size is the smaller of the requested width and copied length. | [`BatchPolicyPropertyTest#theInitialQueueUsesTheCopiedLengthEvenWhenTheEstimateWasZero`](../design/synchronous-scope-exit.md#batch-observation-barrier) |
| Five exception forms, abort and suppression flags and three interrupt histories | Cancellation stays frozen and a suppressed exception always raises the late log level to warning. | [`CapturedExecutionPropertyTest#suppressedFailuresOverrideAbortAndInterruptProvenance`](../design/synchronous-scope-exit.md#interruption-and-bounded-cleanup) |
| All observation masks for success, cancellation and rejection with post-freeze mutations | The result copies containers, retains the payload reference and counts outcomes independently of missing observations. | [`FrozenBatchPropertyTest#changingTheObservationMaskNeverChangesCountsOrThePayloads`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Publication readiness × replacement outcome × handoff presence | The freeze copies only ready observations and preserves metadata while replacing the outcome. | [`FrozenObservationPropertyTest#publicationFreezesReadinessAndReplacesOnlyTheOutcome`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| All 16 assignments of four listeners to immediate or deferred delivery | Each executor receives its own callback once. Reverse draining cannot restart the task. | [`FrozenOutcomePropertyTest#eachListenerRunsOnceOnItsOwnExecutorWithoutReopeningTheTask`](../design/synchronous-scope-exit.md#public-results) |
| Both settlement orders of two nested sources refusing cancellation | Outer exit covers direct work while runtime quiescence still waits for both nested sources. | [`GroupAdoptionPropertyTest#aNestedUnfinishedSourceOutlivesOnlyItsOwnGroupExit`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Group or shadowing member binding crossed with both revocation choices | Exceptional handoff cancels the suffix and revokes only opted-in reads while saved snapshots survive. | [`GroupAdoptionPropertyTest#failedPartialHandoffRevokesOnlyOptedInGrantsBeforeRethrowing`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Six throwable forms from ordinary, adopted and terminal tasks | Every read preserves the business cause and applies its specified exception wrapper. | [`GroupSettlementPropertyTest#aBusinessThrowableKeepsItsIdentityAndDeterminesEveryAggregateRead`](../design/synchronous-scope-exit.md#public-results) |
| Checked or unchecked failures at each position and interrupted waits at every pending index in sizes 1–3 | Live and frozen reads preserve causes with distinct wrapping. Interrupted waits preserve the flag and pending task. | [`LiveBatchPropertyTest#liveAndFrozenReadsKeepTheSameCauseWithTheirOwnExceptionRules`](../design/synchronous-scope-exit.md#public-results) |
| Sizes 0, 1 and 3 across all publication orders and first-read boundaries | The shared view ignores cancellation and publishes an immutable input-ordered list after all observations. | [`LiveBatchPropertyTest#theSharedReadOnlyViewWaitsForEveryObservationInAnyOrder`](../design/synchronous-scope-exit.md#batch-observation-barrier) |
| All batch terminals with submission held after logical success | No terminal can return the settled value until submission is released, even at zero grace. | [`LiveBatchPropertyTest#zeroGraceStillWaitsForSubmissionAfterLogicalSettlement`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Decision, cleanup or freeze failure with optional revocation | Exceptional return preserves the cause, revokes only owned bindings and records no result. | [`ScopeExitOrderPropertyTest#aThrownStageRevokesOnlyOwnedBindingsAndNeverRecordsAResult`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Lifecycle metrics and both cleanup outcomes varied independently | Late exit during freeze preserves the original warning and wait counters with revocation before reporting. | [`ScopeExitOrderPropertyTest#lateExitAtFreezeCannotRewriteEitherCleanupOutcome`](../design/synchronous-scope-exit.md#decision-and-boundaries) |
| Deadline and tick boundaries with absent, zero, finite or oversized grace | Explicit grace overrides the remaining deadline and both conversions saturate. | [`TokenDeadlinePropertyTest#explicitGraceOverridesTheFiniteBudgetEvenWhenTheRemainingDistanceSaturates`](../design/synchronous-scope-exit.md#interruption-and-bounded-cleanup) |

## [Batch window](../design/sliding-window-refill.md) <a id="sliding-window-refill"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Every rejection point among five tasks with three cause types and both policies | The rejected suffix keeps the original handoff cause. The policy decides the fate of earlier queued work. | `BatchPolicyPropertyTest#everyHandoffFailureOwnsTheEntireRejectedSuffix` |
| Each pre-cancelled position in five tasks across widths 1–3 | Initial cancellation skips its position. A cancelled refill ends new handoffs and prevents tail entry. | `BatchWindowPropertyTest#aCancelledInitialPositionIsSkippedButACancelledRefillStopsTheTail` |
| Every width and settled prefix leaving at least one unclaimed position among five | Submission cancellation preserves all handed commands and rejects only the unclaimed suffix. | `BatchWindowPropertyTest#cancellingOnlySubmissionLeavesEveryHandedCommandRunnable` |
| Reachable permutations of five positions at six width boundaries | Each release admits only the next available position within the cap and preserves task and view identity. | `BatchWindowPropertyTest#everyReachableReleaseOrderRefillsOnlyTheSettledSlots` |
| Three widths and four strides between queued handoffs | Inline completions keep handoff depth at one and enter each task exactly once. | `BatchWindowPropertyTest#lengtheningInlineRunsDoesNotIncreaseHandoffDepth` |

## [Element outcomes](../design/batch-settle-attribution.md) <a id="batch-settle-attribution"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Request or deadline after prefixes of length 0–3 with a failure at any settled position or none | A stop affects unfinished positions only. Earlier failures retain identity and outrank cancellation. | [`BatchPolicyPropertyTest#anExternalStopOnlyReclassifiesUnfinishedPositions`](../design/batch-settle-attribution.md#settle-attribution) |
| Four line separators and a throwing message accessor after a cancelled element | The report reads the first failure message once, ignores later messages and stays on one line. | [`FrozenBatchPropertyTest#onlyTheFirstFailureCanContributeToTheOneLineReport`](../design/batch-settle-attribution.md#settle-attribution) |
| Five accessor outcomes, entry flag and three accessor flag effects | The accessor runs once and cannot lose an incoming or newly raised interrupt. | [`FutureSettlementPropertyTest#diagnosticDetailReadsOnceAndCannotLoseInterruption`](../design/batch-settle-attribution.md#settle-attribution) |
| Hostile, self and null values across five diagnostic views | Internal rendering uses identity or the self marker without invoking user methods. | [`FutureSettlementPropertyTest#diagnosticsUseIdentityWithoutDispatchingToTheValue`](../design/batch-settle-attribution.md#settle-attribution) |
| All publication and listener orders with three payload shapes and two cancellation modes | The first publication fixes the result and interrupt bit and each distinct listener fires exactly once. | [`FutureSettlementPropertyTest#everyPublishAndListenerOrderHasOneAbsorbingResult`](../design/batch-settle-attribution.md#settle-attribution) |
| Hostile exception, cancellation exception and error across repeated timed and plain reads | Every read wraps the original cause afresh without invoking its message or renderer. | [`FutureSettlementPropertyTest#failureReadsUseFreshWrappersWithoutCallingTheFailure`](../design/batch-settle-attribution.md#settle-attribution) |
| Five result shapes and cancellation before, after or absent at freeze | Freezing reuses the pinned termination and leaves delegate read counts unchanged. | [`FutureSettlementPropertyTest#freezingPinnedOutcomesDoesNotRereadTheDelegate`](../design/batch-settle-attribution.md#settle-attribution) |
| Three source outcomes crossed with readable, throwing and erroring delegates | Only internal diagnostics report UNKNOWN on read faults and omit private messages. | [`FutureSettlementPropertyTest#onlyTheDiagnosticReaderDegradesAnUnreadableDelegateToUnknown`](../design/batch-settle-attribution.md#settle-attribution) |
| A failed element or terminal snapshot at zero grace | Each publication failure surfaces as an assertion error preserving the original cause. | [`LiveBatchPropertyTest#aBrokenPublishedSnapshotCannotBeMistakenForMissingData`](../design/batch-settle-attribution.md#settle-attribution) |
| All triples of terminal kinds and every prefix of every settlement order | Each saved report retains its pending count, settled kinds and first failure in input order. | [`LiveBatchPropertyTest#everyReportRetainsOnlyThePositionsSettledAtItsRead`](../design/batch-settle-attribution.md#settle-attribution) |

## [Race winners](../design/batch-race.md) <a id="batch-race"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Quorums 2–4, all narrower windows and absent, early or later misses | The deciding success stops refill and cancels each remaining candidate for quorum. | [`BatchRacePropertyTest#aNarrowWindowStopsClaimingAtTheDecidingSuccess`](../design/batch-race.md#race-decision) |
| Every nonempty rejected suffix and legal quorum of five with reverse-order accepted replies | A reachable quorum takes the accepted winners. Otherwise the scope and thrown error identify the first rejection beyond tolerance. | [`BatchRacePropertyTest#aRejectedSuffixLeavesExactlyTheAcceptedCapacity`](../design/batch-race.md#race-decision) |
| Both quorum decisions crossed with either position holding nested work | A win or deciding failure interrupts both losing executions, preserves parent attribution and confirms both exits. | [`BatchRacePropertyTest#bothDecisionsInterruptTheNestedLoserAndReleaseItsParent`](../design/batch-race.md#race-decision) |
| All event words of lengths 1–3 over five outcomes with every position order and legal quorum | The kth success or first insurmountable miss freezes the winning prefix, payloads and loser reasons. | [`BatchRacePropertyTest#everyRelabellingKeepsTheFirstDecisivePrefixAndItsPayloads`](../design/batch-race.md#race-decision) |
| Every undecided success and miss prefix for three of five before request, parent stop or deadline | An external stop preserves accepted positions and failures and determines the remaining cancellations. | [`BatchRacePropertyTest#externalStopRetainsAcceptedSuccessesAndToleratedFailures`](../design/batch-race.md#race-decision) |
| Every order and quorum of four repeated, equal and nullable replies with late events | Winners count positions and retain acceptance order and payload identity through late cancellation and replay. | [`BatchRacePropertyTest#repeatedAndEqualInputsAndNullRepliesEachOccupyOnePosition`](../design/batch-race.md#race-decision) |

## [Batch combine](../design/batch-terminal-combine.md) <a id="batch-terminal-combine"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| All eight null masks for three replies under both join policies | Stopping the queued combine leaves the successful element values readable and prevents combine entry. | `BatchCombinePropertyTest#cancellationAtTheCombineExecutorLeavesSuccessfulElementsReadable` |
| All orders of four positions with repeated and null replies under both policies | One combine starts after the last settlement and receives the values in input order. | `BatchCombinePropertyTest#everyCompletionOrderYieldsTheSameNullableProjection` |
| Window widths 1–3 with distinct declaration, admission and worker contexts | Every mapper and the combine see the admission context. Their writes leave caller and worker values intact. | `BatchCombinePropertyTest#mapperRefillAndCombineUseTheAdmittingCallersTtlAndRestoreTheWorker` |
| Successful handoff or rejection before or after six planned combine outcomes | Only pre-entry rejection replaces the planned result. Other outcomes retain their values or original causes. | [`BatchCombinePropertyTest#onlyARejectionBeforeExecutionCanReplaceThePlannedOutcome`](../design/batch-terminal-combine.md#combine-submission) |
| All triples of success, failure and cancellation across widths 1–4 and both join policies | Only three successes submit the combine once. The policy determines which mappers run after a miss. | `BatchCombinePropertyTest#onlyAllSuccessfulElementsReachTheCombineExecutor` |
| Mapping costs of 1, 5 and 9 seconds with total costs just below, at and above 10 seconds | The sum of mapping and queue time determines whether the combine can enter. | `BatchCombinePropertyTest#queueTimeAndMappingTimeShareOneBudget` |
| Explicit or inherited deadlines sampled before, at and after expiry without firing the timer | A late combine checkpoint attributes the shared deadline to both the terminal and the scope. | `BatchCombinePropertyTest#theCombineCheckpointCanDiscoverTheSharedDeadlineBeforeItsTimer` |

## [Submission](../design/task-group-submission.md) <a id="task-group-submission"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Preparation, registration or timer failure at each batch terminal | Rollback cancels every prepared task, revokes bindings, detaches any request and admits no user work. | [`BatchAdmissionPropertyTest#startupFailureLeavesNoPreparedWorkOrLiveBindings`](../design/task-group-submission.md#lifecycle-ownership) |
| Accepted or rejected work, planned success or failure and four queue times around expiry | Single and singleton outcomes agree. Rejection precedes expiry, which prevents entry even for a planned failure. | [`BatchPolicyPropertyTest#singleAndSingletonUseTheSameWorkAndDeadlineBoundaries`](../design/task-group-submission.md#prepared-submission) |
| Fail each group, member or terminal timer registration in turn | Rollback preserves the registration error, cancels the source and leaves no handoff or timer. | [`GroupSchedulePropertyTest#failedDeadlineRegistrationRollsBackBeforeAnyHandoff`](../design/task-group-submission.md#group-admission) |
| Rejection on either side of an adopted source under both policies | Fail-fast stops further handoffs while awaiting all runs eligible siblings and skips the combine. | [`GroupSchedulePropertyTest#immediateRejectionStopsOnlyTheEligibleSuffixUnderFailFast`](../design/task-group-submission.md#group-admission) |
| All triples of five cleanup outcomes including repeated and original errors | Cancellation reaches each task and suppresses distinct secondary failures once in visit order. | [`JoinAndRecoveryPropertyTest#recoveryVisitsEveryTaskAndSuppressesEachDistinctCauseOnce`](../design/task-group-submission.md#group-admission) |
| Four throwable families thrown by handoff or task body | Only handoff failure skips execution and records rejection with the original cause. | [`PreparedExecutionPropertyTest#failureClassificationDependsOnWhereTheSameThrowableEscapes`](../design/task-group-submission.md#prepared-submission) |
| Transport cancellation mode and late command invocation | A claimed rejection outranks transport state and precludes entry into the body. | [`PreparedExecutionPropertyTest#rejectionClaimSurvivesTransportCancellationAndLateExecution`](../design/task-group-submission.md#prepared-submission) |

## [Task and scope outcomes](../design/task-termination-and-scope.md) <a id="task-termination-and-scope"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| All six settlement orders with failures at the first and last positions | The first failed input supplies the primary cause and failed result regardless of settlement order. | [`BatchPolicyPropertyTest#theFirstFailedInputWinsInEverySettlementOrder`](../design/task-termination-and-scope.md#scope-termination) |
| Throwing listener position and three retirement paths | Repeated retirement signals every slot once and aggregate exit occurs only after the final slot. | [`ExecutionSlotPropertyTest#aThrowingListenerCannotLeakOrDoubleReleaseASlot`](../design/task-termination-and-scope.md#execution-claim) |
| Completion kind, settlement before or during the read and barrier guarantee | Ordinary settlement accepts any outcome while a failed guaranteed read surfaces the original cause. | [`ExecutionSlotPropertyTest#barriersDistinguishASettledInputFromAnImpossibleWaitFailure`](../design/task-termination-and-scope.md#exit-wait) |
| Five slot counts and 24 seeded claim, skip and exit histories | Every prefix agrees with independent pending, claimed and exited sets and preserves prior summaries. | [`ExecutionSlotPropertyTest#recordSignalsAndSummaryMatchEveryPrefix`](../design/task-termination-and-scope.md#execution-claim) |
| Tracker state, structural depth, timeout, close grace and interrupt flag | Validation precedes self-wait, interruption precedes completion and close preserves interruption. | [`ExecutionSlotPropertyTest#validationPrecedesSelfWaitAndInterruptionPrecedesCompletion`](../design/task-termination-and-scope.md#exit-wait) |
| All cancellation reasons and failure kinds with optional task names | Each factory exposes only its branch payload and preserves reason or cause identity. | [`FrozenBatchPropertyTest#factoriesKeepOnlyTheirOwnPayloadsForEveryReasonAndFailureKind`](../design/task-termination-and-scope.md#scope-termination) |
| All words of length 0–4 over seven outcomes, including a shared cancellation exception | Failures take precedence. Scope cancellation favors a direct cause while aggregate reads throw the first cancelled input. | [`FrozenBatchPropertyTest#scopeAndAggregateReadsRankTheSamePositionsDifferently`](../design/task-termination-and-scope.md#scope-termination) |
| Snapshot exception or error × all three source outcomes | A broken snapshot fails the observation once and leaves the original outcome intact. | [`FrozenObservationPropertyTest#brokenSnapshotTerminatesOnlyTheObservation`](../design/task-termination-and-scope.md#completion-layers) |
| Three source outcomes × both interrupt flags before and after settlement | The read-only view refuses cancellation and mirrors its source. | [`FrozenObservationPropertyTest#cancellationAttemptsOnTheViewNeverDecideTheSource`](../design/task-termination-and-scope.md#completion-layers) |
| All outcomes × every omitted fold handler and required factory argument | Null arguments fail before any handler runs, including unselected handlers. | [`FrozenOutcomePropertyTest#nullChecksRunBeforeAnyHandlerEvenForAnUnselectedBranch`](../design/task-termination-and-scope.md#logical-termination) |
| Values, failure kinds and cancellation reasons × sources, flags and handlers | The outcome selects one branch and preserves payload identity across folds and future reads. | [`FrozenOutcomePropertyTest#payloadAndSourceNeverSelectTheBranch`](../design/task-termination-and-scope.md#logical-termination) |
| All three-source event words and settlement orders with both policies and optional combine | Only pending slots cascade and declaration order selects the primary failure across all result views. | [`GroupSettlementPropertyTest#thePolicyStopsOnlyUnsettledSlotsAndPrimaryFailureFollowsDeclarationOrder`](../design/task-termination-and-scope.md#scope-termination) |
| All slot exit orders of 1–3 cancelled tasks with a synchronous publication listener | The wait still fails inside final publication and succeeds permanently after the last tracker release. | [`LiveBatchPropertyTest#aPublishedCancellationStillRequiresTrackerRelease`](../design/task-termination-and-scope.md#exit-wait) |
| All settlement orders and prefixes of 1–3 already published rejections | Even after slot release and publication, an exit wait must fail until the last rejected future settles. | [`LiveBatchPropertyTest#aPublishedRejectionStillRequiresElementSettlement`](../design/task-termination-and-scope.md#exit-wait) |
| Cancellation before slot release or success after release, with publication held last | Zero-time exit waits succeed permanently only after all three signals. | [`LiveBatchPropertyTest#executionExitRequiresTheSlotAndSettlementAndPublication`](../design/task-termination-and-scope.md#exit-wait) |
| Zero to two late runs before cancellation with either interrupt request | Abandonment frees the callable and slot but leaves transport pending until cancellation. | [`PreparedExecutionPropertyTest#abandoningAWindowReleasesTheCaptureSeparatelyFromTransportSettlement`](../design/task-termination-and-scope.md#execution-claim) |
| Normal or failing exit, cancellation mode and late failure | Both read-only views wait for worker exit and publish the same immutable observation. | [`PreparedExecutionPropertyTest#observationWaitsForExitAndAllReadOnlyViewsShareTheSnapshot`](../design/task-termination-and-scope.md#completion-layers) |

## [Execution phase](../design/execution-future-simplification.md) <a id="execution-future-simplification"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Cancellation timing, interrupt request and successful or failing body | The executor receives the same command. A cancelled command stays skipped and only one run can enter before the phase becomes terminal. | `PreparedExecutionPropertyTest#handoffPreservesIdentityAndOnlyTheFirstRunCanEnter` |

## [Wrapping and extensions](../design/extension-and-wrapping.md) <a id="extension-and-wrapping"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Normal return, user failure or entry cancellation followed by two retries | Only the first call replays the snapshot and every retry preserves the worker binding. | [`CapturedExecutionPropertyTest#evenAnUnsuccessfulFirstCallConsumesItsCapture`](../design/extension-and-wrapping.md#scoped-task-snapshot) |
| All six execution orders of empty, mutable and failing captures | Each body sees its preparation copy and listeners see the restored worker value. | [`CapturedExecutionPropertyTest#replayUsesTheIndividualPreparationSnapshotInAnyExecutionOrder`](../design/extension-and-wrapping.md#scoped-task-snapshot) |
| Inline or worker execution crossed with normal and exceptional completion | Only the body and its cleanup see the input, and the completed task releases its bindings. | [`ContextReplayPropertyTest#applicationInputsAreVisibleOnlyInTheBodyAndItsFinally`](../design/extension-and-wrapping.md#scoped-task-snapshot) |
| Both callback nesting orders, thread placement, task presence and empty or populated TTL | Each callback sees its own capture and restores the caller’s task and TTL after failure. | `ContextReplayPropertyTest#eachCallbackCapturesAtItsOwnBoundaryAndRestoresTheCompletingTask` |

## [Propagation](../design/cancellation-propagation.md) <a id="cancellation-propagation"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| All source outcomes, batch terminals and legal join policies | A completed request cancels the scope and every bound task before handoff. The source retains its outcome. | [`BatchAdmissionPropertyTest#everyPrecompletedSourceStopsAllBoundPositionsBeforeHandoff`](../design/cancellation-propagation.md#explicit-request-cancellation-inputs) |
| All batch terminals with timeout delivery paused after commit | Assembly failure detaches the request before timeout delivery resumes and preserves the original failure. | [`BatchAdmissionPropertyTest#failedAssemblyDetachesTheRequestWhileTimeoutNotificationIsPaused`](../design/cancellation-propagation.md#explicit-request-cancellation-inputs) |
| Both parent policies crossed with default and explicit child policies | The child policy alone decides whether later input positions run after failure. | [`BatchCombinePropertyTest#theInnerBatchChoosesItsOwnPolicy`](../design/cancellation-propagation.md#join-policy) |
| Widths 2–3 with earlier work held, two trigger positions, three stop causes and all policy choices | Only await-all refills after a miss. The trigger keeps its own attribution even if siblings are cancelled. | [`BatchPolicyPropertyTest#settlingLaterPositionsEitherRefillsOrStopsAccordingToPolicy`](../design/cancellation-propagation.md#join-policy) |
| Positive durations near saturation × readings × ceilings | Exact integer arithmetic caps the duration, then the sum, then applies the enclosing limit. | [`DeadlineResolutionPropertyTest#explicitTimeoutRespectsBothTheFiniteLimitAndTheEnclosingDeadline`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Signed readings × enclosing limits, including both extrema | Inheriting a timeout preserves the supplied ceiling even after expiry. | [`DeadlineResolutionPropertyTest#inheritedDeadlinePreservesTheCeilingAtEveryClockReading`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Success payloads, failure, task or signal cancellation and interrupt request | Signals discard values and mirror non-success while pending cancellation reaches the work with its interrupt bit. | [`FutureSettlementPropertyTest#independentSignalsCommunicateNoPayloadAndOnlyPendingCancellationReachesWork`](../design/cancellation-propagation.md#bind-protocol) |
| Both parent policies and default or explicit child policies | The child alone decides whether its sibling runs after failure and the parent survives. | [`GroupSchedulePropertyTest#theChildSelectsItsOwnJoinPolicyEvenWhenTheParentAwaitsAll`](../design/cancellation-propagation.md#join-policy) |
| Raw or wrapped failing source settled before or after aggregation | Aggregation waits for settlement without rendering or replacing the original failure. | [`JoinAndRecoveryPropertyTest#aggregationDoesNotRenderPreservedFailuresOrChangeTheirIdentity`](../design/cancellation-propagation.md#bind-protocol) |
| All three-task outcome words, four binding positions and both policies | Every prefix obeys the selected stopping rule and submission gates ordinary drain. | [`JoinAndRecoveryPropertyTest#firstNonSuccessOrFullSettlementDecidesEachPrefix`](../design/cancellation-propagation.md#join-policy) |
| Both orders and all pairs of request success, failure and cancellation | Each signal cancels only its derived token and leaves the base and sibling independent. | [`OptionIsolationPropertyTest#eachRequestSignalCancelsOnlyItsOwnDerivedOptions`](../design/cancellation-propagation.md#explicit-request-cancellation-inputs) |
| Manual clock steps through and past expiry | Remaining time accounts for elapsed time since resolution and stops at zero. | [`ResolutionAndSnapshotPropertyTest#elapsedTimeSinceResolutionConsumesBudgetRegardlessOfClockSteps`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Signed duration boundaries × nanosecond carry and borrow | Equivalent durations saturate to the same signed nanosecond count. | [`ResolutionAndSnapshotPropertyTest#equivalentNormalizedDurationsHaveTheSameSaturation`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Signed endpoints × translations that stay finite and representable | Clamped exact differences are invariant under translation of both endpoints. | [`ResolutionAndSnapshotPropertyTest#finiteRemainingTimeIsInvariantUnderRepresentableTranslation`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Readings × absent, expired, finite and unbounded ceilings | Inheritance needs a source and copies its limit to both context and token. | [`ResolutionAndSnapshotPropertyTest#resolutionRequiresAnActualSourceAndPreservesEvenExpiredCeilings`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Three timer delays with source-first or timeout-first settlement | The derived timer can cancel its source and always retires without deciding the token. | [`TaskAttributionPropertyTest#aDerivedTimeoutHasNoAuthorityToDecideTheToken`](../design/cancellation-propagation.md#bind-protocol) |
| Source outcome and one to four alternating transform and catch steps | Callback order and result match Guava while derived views inherit the task deadline without a slot. | `TaskAttributionPropertyTest#derivedChainsPreserveTheTaskBudgetAndFollowGuavaTransport` |
| Ordinary join and quorum race requiring one to three successes | A losing timer stops ordinary submission immediately but leaves race cancellation to the winner. | [`TokenDeadlinePropertyTest#aTimerDispatchedInsideNotificationFollowsItsBindingPolicy`](../design/cancellation-propagation.md#token-commit) |
| No prior decision, parent or request cancellation just before, at or after the deadline | Prior decisions take precedence and expired bindings prevent task entry. | [`TokenDeadlinePropertyTest#bindingUsesTheFirstDecisionAtTheExactDeadlineBoundary`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Permutations of success, failure, cancellation and expiry across four deadlines | Repeated release removes no other timer and only the outstanding deadline expires. | [`TokenDeadlinePropertyTest#eachRetiringBindingRevokesOnlyItsOwnTimer`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Clock ticks around the largest finite deadline with sentinel controls below the maximum tick | The finite endpoint expires at equality and the checkpoint commits timeout. | [`TokenDeadlinePropertyTest#largestFiniteDeadlineExpiresInclusively`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Primary scheduler acceptance, rejection or cancellation and three fallback choices | The inherited timer gets first refusal and only an unenforceable live deadline propagates rejection. | [`TokenDeadlinePropertyTest#theInheritedTimerHasFirstRefusalAndOnlyALiveTokenNeedsAFallback`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Three deadline levels, signed clock boundaries and independent foreign clock changes | The root clock and earliest deadline give a nonincreasing remaining time matching exact arithmetic. | [`TokenDeadlinePropertyTest#tokenAndTaskReadTheRootClockAndTheEarliestDeadlineOnTheirPath`](../design/cancellation-propagation.md#deadline-clock-domain) |
| Join policy, cancellation source, before or after bind and completed prefix length | Every pending task receives interrupting cancellation and completed values survive. | [`TokenDecisionPropertyTest#boundWorkReceivesInterruptionOnEitherSideOfBinding`](../design/cancellation-propagation.md#every-framework-cancellation-interrupts) |
| Three committed cancellation states and every throwing listener position | Registered callbacks see committed state before work cancellation despite reentry and failure. | [`TokenDecisionPropertyTest#callbacksSeeTheDecisionAndPendingWorkEvenWithReentryAndFailure`](../design/cancellation-propagation.md#token-commit) |
| All orders of success, failure, cancellation and timeout under ordinary and quorum joins | The first decision fixes token state, notification and each task outcome for every prefix. | [`TokenDecisionPropertyTest#firstDecisionSurvivesEveryLaterRequest`](../design/cancellation-propagation.md#token-commit) |
| Failure or cancellation inserted at every position among one, two or four siblings | Losing fail-fast still interrupts every sibling and submission before the winner returns. | [`TokenDecisionPropertyTest#losingFailFastStillInterruptsBeforeTheWinningListenerReturns`](../design/cancellation-propagation.md#token-commit) |
| Three registration failure types crossed with all source terminal outcomes | The original registration fault escapes and subsequent source settlement cannot cancel the token. | [`TokenDecisionPropertyTest#registrationFailureDetachesEvenAnAlreadyStoredCallback`](../design/cancellation-propagation.md#explicit-request-cancellation-inputs) |
| Signal success, failure or cancellation at four subscription boundaries | Earlier terminal decisions survive and every live subscription records caller cancellation. | [`TokenDecisionPropertyTest#sharedSourceAffectsOnlyLiveSubscriptions`](../design/cancellation-propagation.md#explicit-request-cancellation-inputs) |
| Three source outcomes completed before or inside cancellation notification | The first decision fixes caller attribution during and after notification. | [`TokenDecisionPropertyTest#sourceCompletionDuringNotificationCannotReattributeTheWinner`](../design/cancellation-propagation.md#explicit-request-cancellation-inputs) |
| Both join policies, zero to three tasks and every submission completion position | The token completes with the tasks while the aggregate also waits for submission. | [`TokenDecisionPropertyTest#taskCompletionAndSubmissionCompletionHaveSeparateSignals`](../design/cancellation-propagation.md#bind-protocol) |

## [Group cancellation](../design/task-group-cancellation.md) <a id="task-group-cancellation"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Three parent budgets crossed with five member and five terminal budgets | Admission fixes parent, inputs and minimum deadlines, arming only strictly tighter child timers. | [`GroupSchedulePropertyTest#admissionFixesTheParentInputsAndAllTimersBeforeAnyHandoff`](../design/task-group-cancellation.md#group-deadline) |
| Tighter member or terminal budget under both join policies | At expiry every pending task inherits the timeout and the queued body never runs. | [`GroupSchedulePropertyTest#eitherTighterDeadlineCancelsTheGroupBeforeAWaitingCommandCanRun`](../design/task-group-cancellation.md#group-deadline) |
| Member or terminal calling directly or through a nested task | Self-close and exit waits fail before cancellation, allowing normal convergence. | [`GroupSchedulePropertyTest#selfWaitIsRejectedBeforeCancellationInBothMemberAndTerminal`](../design/task-group-cancellation.md#close-and-execution-exit) |
| Nine delegate outcomes and four token decision timings | Cancellation shape and the decision at settlement determine the frozen reason across views. | [`TaskAttributionPropertyTest#onlyACommittedDecisionAtSettlementCanReclassifyTheOuterFailure`](../design/task-group-cancellation.md#outcome-attribution-mapping) |
| Five root decisions with an undecided or independently settled middle token | Earlier child decisions isolate subtrees and descendants inherit the applicable origin and reason. | [`TokenDecisionPropertyTest#propagationStopsAtDecidedNodesAndPreservesEachSubtreeOrigin`](../design/task-group-cancellation.md#outcome-attribution-mapping) |

## [Interruption](../design/interruption-contract.md) <a id="interruption-contract"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Outside, cancelled or expired context with normal or throwing abort | Late aborts run on the registering thread only for a cancelled or expired task. | [`AbortRegistrationPropertyTest#lateRegistrationRunsSynchronouslyAndFailureDoesNotEscape`](../design/interruption-contract.md#checkpoint-waits) |
| All close, exit, register and commit orders under success or cancellation | Each live registration fires once on cancellation and exits remove their listeners. | [`AbortRegistrationPropertyTest#registrationsEndIndividuallyAtCloseExitOrCommit`](../design/interruption-contract.md#checkpoint-waits) |
| Hook permutations and every choice of a withdrawn hook or none | Every active hook runs and each active failure type earns one debug record. | [`AbortRegistrationPropertyTest#throwingAbortsAreIsolatedAndLoggedOncePerActiveFailure`](../design/interruption-contract.md#checkpoint-waits) |
| Every terminal and outcome with both caller flags and changing flags on reread | Reads preserve the current flag and the frozen value or cause without running work again. | [`BatchExitPropertyTest#repeatedReadsPreserveTheFrozenDecisionAndTheCurrentInterruptFlag`](../design/interruption-contract.md#caller-interruption) |
| Queued widths 1 and 3 with either caller interrupt state | Close preserves the flag and executor, cancels every position and prevents entry on replay. | [`BatchPolicyPropertyTest#closingAQueuedBatchPreservesTheCallerFlagAndExecutor`](../design/interruption-contract.md#caller-interruption) |
| Timed and untimed waits outside a scope or under normal, cancelled or expired execution | Interruption restores the flag and preserves the cause on translation, while timed expiry returns false. | [`CheckpointBoundaryPropertyTest#anInterruptedWaitRestoresTheFlagAndPreservesItsCause`](../design/interruption-contract.md#checkpoint-waits) |
| Inner context state and incoming interrupt bit | Budget queries use the active clock without committing expiry or disturbing the outer context or flag. | [`CheckpointBoundaryPropertyTest#budgetReadsPreserveTheStackInterruptAndPendingExpiry`](../design/interruption-contract.md#state-query-methods) |
| Raw and ordinary checkpoints across context states and interrupt flags | Only committed cancellation earns the marker and a bare interrupt remains unmarked. | [`CheckpointBoundaryPropertyTest#checkpointMarkersRequireACommittedDecision`](../design/interruption-contract.md#task-code-rules) |
| Signed time-unit boundaries, duration overloads, readiness and three scope caps | Semaphore and future calls forward the capped remaining budget once and match a single JDK attempt. | [`CheckpointBoundaryPropertyTest#durationAndUnitOverloadsMatchSingleJdkAttempts`](../design/interruption-contract.md#checkpoint-waits) |
| First clock advance and final value or expiry | Each retry receives the initial budget less elapsed ticks and only expiry cancels the scope. | [`CheckpointBoundaryPropertyTest#earlyTimeoutsRetryWithExactlyTheRemainingScopeBudget`](../design/interruption-contract.md#checkpoint-waits) |
| Eight ready adapter calls in cancelled or expired scopes | Entry rejection precedes resource reads, acquisition and queue changes. | [`CheckpointBoundaryPropertyTest#evenReadyResourcesAreUntouchedOnRejectedEntry`](../design/interruption-contract.md#checkpoint-waits) |
| Rotations of null, throwable values, failures and foreign cancellation | Reads match completed futures and leave no interrupt window or reader cancellation. | [`CheckpointBoundaryPropertyTest#foreignOutcomesLeaveNoWaitWindowOrCancellationOnTheReader`](../design/interruption-contract.md#checkpoint-waits) |
| Nonpositive budgets and latches requiring one to four releases | Each poll attempts once and first sees success after the last release. | [`CheckpointBoundaryPropertyTest#onePollCannotConsumeTheEventWhichArrivesAfterIt`](../design/interruption-contract.md#checkpoint-waits) |
| Timed or untimed get, wake kind and five local or direct-parent decisions | Only a winning local or parent deadline gives a timed get its ordinary timeout. | [`CheckpointBoundaryPropertyTest#onlyAnExpiryWinnerCanEndATimedWaitNormally`](../design/interruption-contract.md#checkpoint-waits) |
| Context state crossed with direct, wrapped and unrelated exceptions or errors | Direct cancellation escapes by identity and other inputs consult the checkpoint. | [`CheckpointBoundaryPropertyTest#onlyAnOuterCancellationBypassesTheCheckpoint`](../design/interruption-contract.md#task-code-rules) |
| Requested permits and cancellation after acquisition | A successful debit reaches the caller exactly once and the next checkpoint observes cancellation. | [`CheckpointBoundaryPropertyTest#successfulAcquisitionIsDeliveredEvenWhenCancellationFollowsTheDebit`](../design/interruption-contract.md#checkpoint-waits) |
| Successful or failed body with permitted or denied flag restoration | Only the exact restoration denial escapes, the worker flag reflects restoration and the task outcome remains readable. | [`PreparedExecutionPropertyTest#aRejectedFlagRestoreStillLeavesAReadableTerminalResult`](../design/interruption-contract.md#borrowed-thread-isolation) |
| Entry and outer flags with inner set, clear, failure or self-cancellation | Each body starts clear and restores its own borrowed entry flag for the next caller. | [`PreparedExecutionPropertyTest#nestedRunsRestoreEachBorrowersEntryFlag`](../design/interruption-contract.md#borrowed-thread-isolation) |
| Prepared and plain tasks across four stages and both interrupt flags | Metadata preserves flag and termination identity while execution state matches the direct slot. | [`TaskAttributionPropertyTest#metadataReadsIgnoreTheCallersInterruptAndLeaveEachExecutionUntouched`](../design/interruption-contract.md#state-query-methods) |
| Six value or failure shapes with live, withdrawn or sibling abort | Only an abort on this execution reclassifies ordinary outcomes and errors remain failures. | [`TaskAttributionPropertyTest#onlyAnAbortOfThisExecutionChangesAnOrdinaryValueOrException`](../design/interruption-contract.md#checkpoint-waits) |
| Three root decisions crossed with local parent cancellation or timeout | The nearest committed parent determines cancellation origin during nested notification. | [`TokenDeadlinePropertyTest#nearestCommittedAncestorWinsDuringNestedNotifications`](../design/interruption-contract.md#checkpoint-waits) |

## [Executor dependencies](../design/task-graph.md) <a id="task-graph"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Every prepared terminal × worker success or failure | The assigned worker is the target even when user code fails. | [`DependencyAdmissionPropertyTest#allBatchAndGroupTerminalsSelectTheWorkerEvenWhenItsBodyFails`](../design/task-graph.md#admission-points) |
| Top-level or nested × declared producer × member failure | Only the structural caller adds edges, including the selected combine and any declared producer. | [`DependencyAdmissionPropertyTest#onlyTheStructuralCallerDependsOnTheDeclaredTargets`](../design/task-graph.md#admission-points) |
| Failure at each target index, retry and duplicate insertions | A failed read publishes no prefix. Only new edges invalidate the cached report. | `DependencyGraphPropertyTest#abortedAdmissionsPublishNoPrefixAndOnlyNewEdgesChangeTheSnapshot` |
| Every edge subset on one to three nodes × edge and registration orders | Transitive closure predicts cyclic components. Every reported cycle closes on real edges. | `DependencyGraphPropertyTest#everyGraphThroughThreeNodesMatchesTransitiveClosure` |
| Seeded graphs of 4–12 nodes at four densities × both orders on each axis | Edge aliases, components and cycle witnesses agree with reachability after reordering. | `DependencyGraphPropertyTest#sparseAndDenseGraphsPreserveCyclesUnderReordering` |
| Colliding labels × default selection before or after registration | Builder reuse isolates names and counters across runtimes sharing a borrowed executor. | [`RuntimeAdmissionPropertyTest#builderReuseFreezesNamesAndCountersButBorrowsTheSamePool`](../design/task-graph.md#executor-binding) |
| All pairs of repeated, distinct and hostile executor references | Only identical references share keys, without consulting user equality. | [`RuntimeAdmissionPropertyTest#executorKeysUseReferenceIdentityWithoutCallingUserEquality`](../design/task-graph.md#executor-binding) |

## [Task identity](../design/task-identity.md) <a id="task-identity"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Generated case variants, colliding suffixes and independent space padding | Exact labels round-trip through maps and equal labels in different task ID spaces never alias. | `OptionIsolationPropertyTest#lookupUsesExactLabelsAndSeparatesIdentifierKindsEvenForCollisions` |

## [Task group observability and verification](../design/task-group-observability%2Dand-verification.md) <a id="observations"></a>

| Varied inputs | Invariant | JUnit selector |
|---|---|---|
| Signed submission times × zero or positive wait and execution intervals | Wait and execution sum to total time except for the two-zero never-started sentinel. | `FrozenObservationPropertyTest#durationSegmentsSurviveNegativeAndCoincidentClockReadings` |
| Run identities and timestamps × three group outcomes | Every summary carries the report. Only a successful termination carries it as a value. | `FrozenObservationPropertyTest#groupPayloadAndLogicalOutcomeRemainSeparate` |
| Sizes around every bucket boundary × optional skipped combine | Exactly one bucket advances for the number of declared positions. | `RuntimeAccountingPropertyTest#declaredSlotsSelectExactlyOneSizeBucketIncludingSkippedCombines` |
| Exact and fallback operation names × outstanding counts from zero to three | Unconfirmed scopes count nonempty reports and unconfirmed exits sum their multiplicities. | `RuntimeAccountingPropertyTest#eachUnconfirmedRunContributesOneScopeAndItsOwnOutstandingMultiplicity` |
| Three instrumentation modes × all failure masks for three tasks × repeated reads | Results match each mask and counters advance once per frozen return. | `RuntimeAccountingPropertyTest#frozenResultsCountOnceAcrossInstrumentationModes` |
| Three independent intervals × presence of skipped and missing positions | Each timed interval counts even at zero. The two untimed categories count independently. | `RuntimeAccountingPropertyTest#independentTimingSegmentsCountZeroDurationsAndDistinguishMissingSamples` |
| Configuration order × case-sensitive names × scope kinds | Each prefix updates the copied name or fallback bucket for its own kind only. | `RuntimeAccountingPropertyTest#operationNamesAreCopiedAndRoutedByExactNameAndKind` |
| Every outcome word ending in success up to length four, followed by an adopting group | A winning race retains each failure in its totals. Adopted members contribute no dispatch sample. | `RuntimeAccountingPropertyTest#winningRaceCountsOrdinaryFailuresAndAdoptedMembersHaveNoDispatchTime` |
