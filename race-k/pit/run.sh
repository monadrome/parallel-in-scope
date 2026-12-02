#!/bin/sh
# Focused PIT partitions for feat/race-k; serial, fresh dirs, no history input.
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
P=io.github.monadrome.parallelinscope
M='CONDITIONALS_BOUNDARY,NEGATE_CONDITIONALS,INCREMENTS,INVERT_NEGS,NULL_RETURNS,FALSE_RETURNS,TRUE_RETURNS,PRIMITIVE_RETURNS,EMPTY_RETURNS,VOID_METHOD_CALLS'
OUT=.agents/tasks/race-k/pit
git rev-parse HEAD > $OUT/revision.txt; java -version 2>> $OUT/revision.txt; git status --short >> $OUT/revision.txt
run() {
  name=$1; classes=$2; tests=$3
  dir=$OUT/$name; rm -rf "$dir" core/target/pit-reports; mkdir -p "$dir"
  echo "classes=$classes" > "$dir/scope.txt"; echo "tests=$tests" >> "$dir/scope.txt"; echo "mutators=$M" >> "$dir/scope.txt"
  mvn -o -Ppitest -pl core test-compile org.pitest:pitest-maven:1.30.2:mutationCoverage \
    "-DtargetClasses=$classes" "-DtargetTests=$tests" "-Dmutators=$M" > "$dir/maven.log" 2>&1
  echo "exit=$?" >> "$dir/scope.txt"
  [ -f core/target/pit-reports/mutations.xml ] && cp core/target/pit-reports/mutations.xml "$dir/"
}
run race "$P.QuorumRace*,$P.BatchRaceResult*" \
  "$P.BatchRaceKTest*,$P.BatchRaceFreezeOrderTest*"
run token "$P.CancellationToken,$P.CancellationToken\$*,$P.TokenOutcomes*,$P.CancellationReason*" \
  "$P.CancellationToken*Test*,$P.BatchRaceKTest*,$P.BatchRaceFreezeOrderTest*,$P.AwaitAllJoinPolicyTest*,$P.TaskGroupConvergenceTest*,$P.TaskGroupCombineGuardCancellationTest*,$P.VirtualDeadlineTest*,$P.BatchSettleAttributionTest*,$P.RequestCancellationTest*,$P.ParentChildResultRetentionTest*,$P.BusinessFailureAttributionTest*,$P.CancellationPropagationCartesianTest*,$P.CheckpointsTest*,$P.TaskTerminationTest*,$P.InterruptedResultFreezingTest*,$P.CheckpointsOutcomeTest*,$P.TaskGroupTest*,$P.TaskBatchResultTest*"
run batch "$P.TaskBatch,$P.TaskBatch\$*,$P.Par,$P.Par\$*" \
  "$P.BatchRaceKTest*,$P.BatchRaceFreezeOrderTest*,$P.TaskBatch*Test*,$P.BatchSettleAttributionTest*,$P.BatchInputSnapshotTest*,$P.AwaitAllJoinPolicyTest*,$P.InterruptedResultFreezingTest*,$P.SynchronousExecutionTest*,$P.BatchTerminalCombineTest*,$P.ExecutorWaitAdmissionTest*,$P.ParSubmitTest*,$P.ParMapAndCombineTest*,$P.TaskBatchResultTest*,$P.ParRuntimeSnapshotTest*,$P.RequestCancellationTest*,$P.NestedSamePoolEnqueueRefusalTest*,$P.ScopeTerminationOrderTest*,$P.ParRuntimeQuiescenceTest*"
echo done > $OUT/finished
