#!/bin/sh
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
P=io.github.monadrome.parallelinscope
M='CONDITIONALS_BOUNDARY,NEGATE_CONDITIONALS,INCREMENTS,INVERT_NEGS,NULL_RETURNS,FALSE_RETURNS,TRUE_RETURNS,PRIMITIVE_RETURNS,EMPTY_RETURNS,VOID_METHOD_CALLS'
OUT=.agents/tasks/race-k/pit/focused-tally; rm -rf $OUT core/target/pit-reports; mkdir -p $OUT
git rev-parse HEAD > $OUT/revision.txt
echo "classes=$P.QuorumRace\$Tally tests=$P.BatchRaceKTest#aMissIsToleratedWhileKSuccessesRemainReachable" > $OUT/scope.txt
mvn -o -Ppitest -pl core test-compile org.pitest:pitest-maven:1.30.2:mutationCoverage "-DtargetClasses=$P.QuorumRace\$Tally" "-DtargetTests=$P.BatchRaceKTest" "-Dmutators=$M" -Dtest='BatchRaceKTest#aMissIsToleratedWhileKSuccessesRemainReachable' > $OUT/maven.log 2>&1; echo "exit=$?" >> $OUT/scope.txt
cp core/target/pit-reports/mutations.xml $OUT/ 2>/dev/null
