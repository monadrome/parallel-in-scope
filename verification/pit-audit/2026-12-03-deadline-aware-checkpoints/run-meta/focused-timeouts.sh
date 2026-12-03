#!/bin/sh
cd "$(git rev-parse --show-toplevel)"
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
rm -rf core/target/pit-reports
mvn -o -Ppitest -pl core test-compile org.pitest:pitest-maven:1.30.2:mutationCoverage '-DtargetClasses=io.github.monadrome.parallelinscope.Checkpoints*,io.github.monadrome.parallelinscope.CancellationHooks*' '-DtargetTests=io.github.monadrome.parallelinscope.CheckpointsDeadlineTest,io.github.monadrome.parallelinscope.CheckpointsTest,io.github.monadrome.parallelinscope.CancellationHooksTest' '-Dmutators=NEGATE_CONDITIONALS,FALSE_RETURNS,VOID_METHOD_CALLS' '-Dpitest.timeoutConstant=15000' -DtimestampedReports=false > .agents/tasks/deadline-aware-checkpoints/pit-final-6130a33c/focused-timeouts/pit.log 2>&1
echo "exit $?" > .agents/tasks/deadline-aware-checkpoints/pit-final-6130a33c/focused-timeouts/run.out
cp core/target/pit-reports/mutations.xml .agents/tasks/deadline-aware-checkpoints/pit-final-6130a33c/focused-timeouts/ || echo "NO XML" >> .agents/tasks/deadline-aware-checkpoints/pit-final-6130a33c/focused-timeouts/run.out
