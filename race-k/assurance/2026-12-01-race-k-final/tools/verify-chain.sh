#!/bin/sh
RUN=.contract-first-assurance/2026-12-01-race-k-final
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
D=core/src/test/java/io/github/monadrome/parallelinscope/assurance; mkdir -p $D
cp $RUN/candidates/ParRaceKContractCandidatesTest.java $D/; chmod u+w $D/*.java; patch -s $D/ParRaceKContractCandidatesTest.java < $RUN/adaptation-1.diff
cp $D/ParRaceKContractCandidatesTest.java $RUN/promotions/adapted-ParRaceKContractCandidatesTest.java
mvn -o test -Dtest=ParRaceKContractCandidatesTest -Dspotless.check.skip=true -Dsurefire.failIfNoSpecifiedTests=false > $RUN/logs/candidates.log 2>&1; echo "candidates exit=$?" >> $RUN/logs/chain.txt
mvn -o test -Dspotless.check.skip=true > $RUN/logs/full-suite-with-candidates.log 2>&1; echo "full-with-candidates exit=$?" >> $RUN/logs/chain.txt
python3 $RUN/tools/reverse.py $RUN > $RUN/logs/reverse.txt 2>&1; echo "reverse exit=$?" >> $RUN/logs/chain.txt
rm -rf $D
mvn -o test > $RUN/logs/full-suite.log 2>&1; echo "full-suite exit=$?" >> $RUN/logs/chain.txt
mvn -o -q spotless:check > $RUN/logs/spotless.log 2>&1; echo "spotless exit=$?" >> $RUN/logs/chain.txt
python3 scripts/check-doc-refs.py > $RUN/logs/doc-refs.log 2>&1; echo "doc-refs exit=$?" >> $RUN/logs/chain.txt
python3 scripts/check-contract-tests.py > $RUN/logs/hidden-contract-check.log 2>&1; echo "hidden-check exit=$?" >> $RUN/logs/chain.txt
mvn -B -ntp -o -q -Pcontract-tests -pl verification/contract-tests -am clean test > $RUN/logs/hidden-contract-run.log 2>&1; echo "hidden-run exit=$?" >> $RUN/logs/chain.txt
python3 scripts/check-contract-tests.py --reports verification/contract-tests/target/surefire-reports > $RUN/logs/hidden-contract-reports.log 2>&1; echo "hidden-reports exit=$?" >> $RUN/logs/chain.txt
echo done >> $RUN/logs/chain.txt
