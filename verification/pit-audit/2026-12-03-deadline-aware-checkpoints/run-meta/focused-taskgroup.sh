#!/bin/sh
cd "$(git rev-parse --show-toplevel)"
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
while [ ! -f .agents/tasks/deadline-aware-checkpoints/pit-final-6130a33c/focused-timeouts/run.out ]; do sleep 10; done
rm -rf core/target/pit-reports
mvn -o -Ppitest -pl core test-compile org.pitest:pitest-maven:1.30.2:mutationCoverage '-DtargetClasses=io.github.monadrome.parallelinscope.TaskGroup' '-DtargetTests=io.github.monadrome.parallelinscope.TaskGroupExecutionExitTest,io.github.monadrome.parallelinscope.TaskGroupAdoptedFutureTest,io.github.monadrome.parallelinscope.AwaitAllJoinPolicyTest' '-Dmutators=NEGATE_CONDITIONALS' '-Dpitest.timeoutConstant=15000' -DtimestampedReports=false > .agents/tasks/deadline-aware-checkpoints/pit-final-6130a33c/focused-taskgroup/pit.log 2>&1
echo "exit $?" > .agents/tasks/deadline-aware-checkpoints/pit-final-6130a33c/focused-taskgroup/run.out
cp core/target/pit-reports/mutations.xml .agents/tasks/deadline-aware-checkpoints/pit-final-6130a33c/focused-taskgroup/ || echo "NO XML" >> .agents/tasks/deadline-aware-checkpoints/pit-final-6130a33c/focused-taskgroup/run.out
