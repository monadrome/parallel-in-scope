# Release verification

Run from the tree being verified, on JDK 25. Every command must exit 0. Record each command,
its exit code, and the verified commit in the main checkout's `.agents/tasks/release-X.Y.Z/`
(the release tree has no `.agents/`), so a reviewer can see the evidence for the exact tip.

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
mvn -B -ntp spotless:check
mvn -B -ntp clean verify                              # core tests, Lincheck
mvn -B -ntp -Dmaven.test.skip=true install javadoc:javadoc
mvn -B -ntp -f demo/pom.xml spotless:check test
(cd verification/maven-central-consumer && MAVEN_BASEDIR=$PWD mvn -B -ntp clean test)
(cd integrations && mvn -B -ntp test)
python3 scripts/check-java-bytecode.py core/target/classes --release 8
python3 scripts/check-adopt-compile-contract.py
mvn -B -ntp -Pcontract-tests -pl verification/contract-tests -am clean test \
  && python3 scripts/check-contract-tests.py --reports verification/contract-tests/target/surefire-reports
failed=0
for c in check-english-docs check-local-links check-design-routes check-adr check-proposal \
         check-doc-refs check-demo-articles check-design-content check-contract-tests; do
  python3 scripts/$c.py || { echo "FAIL $c"; failed=1; }
done
[ "$failed" -eq 0 ]
python3 scripts/check-java-conventions.py --base origin/main
python3 -m unittest discover -s scripts -t scripts
mkdocs build --strict --config-file mkdocs/mkdocs.yml
```

On the development line, also run `python3 scripts/check-project-baseline.py`. The race-claim
step (`scripts/check-race-claims.py`, about 30 minutes) may be left to CI.

Run the contract job once more with an empty Maven repository: a stale snapshot in the local
cache hides a parent-version mismatch that a clean CI runner hits. Use only its pass/fail
status.

```bash
repo="$(mktemp -d)"
mvn -B -ntp -Dmaven.repo.local="$repo" -Pcontract-tests -pl verification/contract-tests -am clean test
rm -rf "$repo"
```

`check-local-links.py` does not see every link form. After removing paths, also scan kept
Markdown and HTML for relative links whose target exists on the dev line but not in the release
tree.

The script tests rewrite a tracked `.pyc` under `.agents/skills/contract-first-assurance/`;
restore it with `git checkout -- <path>` before committing.
