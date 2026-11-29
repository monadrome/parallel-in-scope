# Promotion adaptation

Adapted files differ from the sealed candidates only in package, class name, tag, and imports.
Precondition state, operation sequence, observation window, and every assertion are unchanged.

## CONTRACT-TDD-013 -> C0008GroupMemberDeadlineCancelsGroupContractTest

```diff
--- .contract-first-assurance/2026-11-28-join-policy-await-all/candidates/ContractTdd013GroupMemberDeadlineCancelsGroupTest.java	2026-11-28 17:19:41
+++ verification/contract-tests/src/test/java/io/github/monadrome/parallelinscope/C0008GroupMemberDeadlineCancelsGroupContractTest.java	2026-11-28 17:54:28
@@ -1,23 +1,13 @@
-package io.github.monadrome.parallelinscope.assurance;
+package io.github.monadrome.parallelinscope;
 
 import static org.assertj.core.api.Assertions.assertThat;
 
-import io.github.monadrome.parallelinscope.CancellationReason;
-import io.github.monadrome.parallelinscope.Checkpoints;
-import io.github.monadrome.parallelinscope.JoinPolicy;
-import io.github.monadrome.parallelinscope.Par;
-import io.github.monadrome.parallelinscope.ParId;
-import io.github.monadrome.parallelinscope.ParRuntime;
-import io.github.monadrome.parallelinscope.ScopeTermination;
-import io.github.monadrome.parallelinscope.TaskGroupResult;
-import io.github.monadrome.parallelinscope.TaskKey;
-import io.github.monadrome.parallelinscope.TaskOptions;
-import io.github.monadrome.parallelinscope.TaskTermination;
 import java.time.Duration;
 import java.util.concurrent.CountDownLatch;
 import java.util.concurrent.ExecutorService;
 import java.util.concurrent.Executors;
 import java.util.concurrent.TimeUnit;
+import org.junit.jupiter.api.Tag;
 import org.junit.jupiter.api.Test;
 import org.junit.jupiter.api.Timeout;
 
@@ -39,7 +29,8 @@
  *
  * <p>Uncertainty: none; both members acknowledge cancellation through Checkpoints.checkAwait.
  */
-public final class ContractTdd013GroupMemberDeadlineCancelsGroupTest {
+@Tag("C-0008")
+class C0008GroupMemberDeadlineCancelsGroupContractTest {
 
     @Test
     @Timeout(value = 30, unit = TimeUnit.SECONDS)
```

## CONTRACT-TDD-018 -> C0009PerScopePolicyContractTest

```diff
--- .contract-first-assurance/2026-11-28-join-policy-await-all/candidates/ContractTdd018PerScopePolicyTest.java	2026-11-28 17:19:41
+++ verification/contract-tests/src/test/java/io/github/monadrome/parallelinscope/C0009PerScopePolicyContractTest.java	2026-11-28 17:54:28
@@ -1,16 +1,7 @@
-package io.github.monadrome.parallelinscope.assurance;
+package io.github.monadrome.parallelinscope;
 
 import static org.assertj.core.api.Assertions.assertThat;
 
-import io.github.monadrome.parallelinscope.BatchOptions;
-import io.github.monadrome.parallelinscope.CancellationReason;
-import io.github.monadrome.parallelinscope.JoinPolicy;
-import io.github.monadrome.parallelinscope.Par;
-import io.github.monadrome.parallelinscope.ParId;
-import io.github.monadrome.parallelinscope.ParRuntime;
-import io.github.monadrome.parallelinscope.ScopeTermination;
-import io.github.monadrome.parallelinscope.TaskBatchResult;
-import io.github.monadrome.parallelinscope.TaskTermination;
 import java.time.Duration;
 import java.util.List;
 import java.util.concurrent.ExecutorService;
@@ -18,6 +9,7 @@
 import java.util.concurrent.TimeUnit;
 import java.util.concurrent.atomic.AtomicInteger;
 import java.util.concurrent.atomic.AtomicReference;
+import org.junit.jupiter.api.Tag;
 import org.junit.jupiter.api.Test;
 import org.junit.jupiter.api.Timeout;
 
@@ -40,7 +32,8 @@
  * <p>Uncertainty: none; parallelism(1) makes the unsubmitted sibling deterministic in the first
  * nested scenario.
  */
-public final class ContractTdd018PerScopePolicyTest {
+@Tag("C-0009")
+class C0009PerScopePolicyContractTest {
 
     @Test
     @Timeout(value = 30, unit = TimeUnit.SECONDS)
```
