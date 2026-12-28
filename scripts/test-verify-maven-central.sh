#!/usr/bin/env bash
# Offline tests for scripts/verify-maven-central.sh. A fake mvn on PATH records its
# invocations instead of contacting Maven Central, and TMPDIR is redirected at a scratch
# directory so the throwaway repository the script creates (and deletes on exit) is fully
# contained. Run from anywhere: bash scripts/test-verify-maven-central.sh
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
target="$script_dir/verify-maven-central.sh"
consumer_dir="$(cd "$script_dir/../verification/maven-central-consumer" && pwd)"

work="$(mktemp -d "${TMPDIR:-/tmp}/verify-maven-central-test.XXXXXX")"
trap 'rm -rf "$work"' EXIT

fakebin="$work/fakebin"
mkdir -p "$fakebin"
cat > "$fakebin/mvn" <<'EOF'
#!/usr/bin/env bash
echo "MAVEN_BASEDIR=${MAVEN_BASEDIR:-}" >> "$FAKE_MVN_LOG"
echo "args:$*" >> "$FAKE_MVN_LOG"
# Simulate the version written by the selected consumer test in its own JVM.
for arg in "$@"; do
  case "$arg" in
    -Dparallel-in-scope.runtimeReport=*)
      report="${arg#*=}"
      if [ -n "${FAKE_RETRY:-}" ] && [ -e "$FAKE_RETRY" ]; then exit 0; fi
      if [ "${FAKE_JAVA:-1.8}" != missing ]; then
        # Surefire starts in the consumer module, even for a caller elsewhere.
        (cd "$MAVEN_BASEDIR" && printf '%s\n' "${FAKE_JAVA:-1.8}" > "$report") || exit 1
      fi
      if [ -n "${FAKE_RETRY:-}" ]; then touch "$FAKE_RETRY"; exit 1; fi ;;
  esac
done
# Only an inherited mirror has the private build in this scenario.
if [ -n "${FAKE_PRIVATE_MIRROR:-}" ]; then
  user_settings=
  global_settings=
  while [ "$#" -gt 0 ]; do
    case "$1" in
      -s|--settings) user_settings="$2"; shift ;;
      -gs|--global-settings) global_settings="$2"; shift ;;
    esac
    shift
  done
  if [ -z "${MAVEN_ARGS:-}" ] && grep -qx '<settings/>' "$user_settings" &&
      grep -qx '<settings/>' "$global_settings"; then
    echo "public-only" >> "$FAKE_MVN_LOG"
    exit 1
  fi
  exit 0
fi
# In hang mode the script under test blocks here so a termination signal can arrive
# while it is waiting; the test then signals this process too and checks the cleanup.
if [ -n "${FAKE_MVN_HANG:-}" ]; then
  echo "$$" > "$FAKE_MVN_PIDFILE"
  # exec keeps this PID, so the test can TERM the blocking process directly and no
  # orphaned sleep survives.
  exec /bin/sleep 300
fi
exit "${FAKE_MVN_EXIT:-0}"
EOF
cat > "$fakebin/sleep" <<'EOF'
#!/usr/bin/env bash
exit 0
EOF
chmod +x "$fakebin/mvn" "$fakebin/sleep"

export FAKE_MVN_LOG="$work/mvn.log"
export TMPDIR="$work/tmpdir"
mkdir -p "$TMPDIR"
physical_tmp="$(cd "$TMPDIR" && pwd -P)"
export PATH="$fakebin:$PATH"

failures=0
pass() { printf 'ok   - %s\n' "$1"; }
fail() { printf 'FAIL - %s\n' "$1" >&2; failures=$((failures + 1)); }

leftover_repos() {
  find "$TMPDIR" -maxdepth 1 -name 'verify-maven-central.*' -print
}

expect_rejected() {
  local input="$1" code
  : > "$FAKE_MVN_LOG"
  set +e
  bash "$target" "$input" > "$work/out" 2>&1
  code=$?
  set -e
  if [ "$code" -ne 2 ]; then
    fail "version '$input': expected exit 2, got $code"
  elif [ -s "$FAKE_MVN_LOG" ]; then
    fail "version '$input': mvn ran despite the rejection"
  elif [ -n "$(leftover_repos)" ]; then
    fail "version '$input': a throwaway repository leaked"
  else
    pass "version '$input' rejected before any mvn run"
  fi
}

for hostile in '../foo' '1.0/../../x' '0.3.0/../..' '..' '.' 'a/b' 'a\b' '1.0 SNAPSHOT' '-rf'; do
  expect_rejected "$hostile"
done

# Happy path: the published artifact resolves on the first attempt.
: > "$FAKE_MVN_LOG"
set +e
bash "$target" "0.3.0-SNAPSHOT" > "$work/out" 2>&1
code=$?
set -e
if [ "$code" -ne 0 ]; then
  fail "happy path: expected exit 0, got $code"
elif [ "$(grep -c '^args:' "$FAKE_MVN_LOG")" -ne 1 ]; then
  fail "happy path: expected exactly one mvn invocation"
elif ! grep -qF -- "-Dparallel-in-scope.publishedSnapshots=true" "$FAKE_MVN_LOG"; then
  fail "happy path: remote snapshot resolution was not explicitly enabled"
elif ! grep -qF -- "-f $consumer_dir/pom.xml" "$FAKE_MVN_LOG"; then
  fail "happy path: mvn did not build the consumer project"
elif ! grep -qF -- "MAVEN_BASEDIR=$consumer_dir" "$FAKE_MVN_LOG"; then
  fail "happy path: MAVEN_BASEDIR does not point at the consumer project"
elif ! grep -qF -- "-Dparallel-in-scope.version=0.3.0-SNAPSHOT" "$FAKE_MVN_LOG"; then
  fail "happy path: version not passed through to the consumer build"
elif ! grep -qF -- "-Dmaven.repo.local=$physical_tmp/verify-maven-central." "$FAKE_MVN_LOG"; then
  fail "happy path: mvn did not resolve into a throwaway repository under TMPDIR"
elif [ -n "$(leftover_repos)" ]; then
  fail "happy path: throwaway repository leaked past exit"
else
  pass "valid version resolves once from a throwaway repository and cleans it up"
fi

# Temporary paths must resolve to the same place from the caller and the consumer.
: > "$FAKE_MVN_LOG"
if (cd "$work" && TMPDIR=./tmpdir bash "$target") > "$work/out" 2>&1 &&
    [ "$(grep -c '^args:' "$FAKE_MVN_LOG")" -eq 1 ] && [ -z "$(leftover_repos)" ]; then
  pass "relative TMPDIR works across the consumer working-directory change"
else
  fail "relative TMPDIR did not produce a readable, disposable report"
fi

# A successful Maven exit alone cannot prove a consumer ran on Java 8.
for runtime in 25 missing; do
  : > "$FAKE_MVN_LOG"
  if FAKE_JAVA="$runtime" bash "$target" "0.6.0" > "$work/out" 2>&1; then
    fail "consumer runtime '$runtime' accepted"
  elif [ "$(grep -c '^args:' "$FAKE_MVN_LOG")" -ne 1 ] || ! grep -q "Java 8" "$work/out"; then
    fail "wrong or missing runtime should stop immediately with a Java 8 diagnostic"
  else
    pass "consumer runtime '$runtime' rejected"
  fi
done

# A failed first build left evidence, but the next build ran no tests.
: > "$FAKE_MVN_LOG"
if FAKE_RETRY="$work/retry" bash "$target" "0.7.0-SNAPSHOT" > "$work/out" 2>&1; then
  fail "a failed attempt supplied the next build's runtime evidence"
elif [ "$(grep -c '^args:' "$FAKE_MVN_LOG")" -ne 2 ] || ! grep -q "Java 8" "$work/out"; then
  fail "expected a retry followed by missing runtime evidence"
else
  pass "each successful attempt needs its own runtime evidence"
fi

# The default applies to a missing or empty argument.
: > "$FAKE_MVN_LOG"
set +e
bash "$target" "" > "$work/out" 2>&1
code=$?
set -e
if [ "$code" -eq 0 ] && grep -qE -- '-Dparallel-in-scope.version=0\.7\.0-SNAPSHOT( |$)' "$FAKE_MVN_LOG"; then
  pass "empty argument falls back to the default snapshot version"
else
  fail "empty argument: expected exit 0 with the default snapshot version, got $code"
fi

# A private mirror must never prove the snapshot is available from Central.
: > "$FAKE_MVN_LOG"
if FAKE_PRIVATE_MIRROR=1 MAVEN_ARGS="--settings private.xml" bash "$target" "0.7.0-SNAPSHOT" > "$work/out" 2>&1; then
  fail "an inherited private mirror satisfied the public probe"
elif [ "$(grep -c '^public-only$' "$FAKE_MVN_LOG")" -ne 12 ]; then
  fail "every retry must use isolated settings"
else
  pass "the public probe ignores inherited private mirrors"
fi

# Exhausted retries: mvn fails all 12 attempts and the script gives up.
: > "$FAKE_MVN_LOG"
set +e
MAVEN_OPTS="-Dmaven.repo.local.head=/private/head -Dmaven.repo.local.tail=/private/tail" \
  FAKE_MVN_EXIT=1 bash "$target" "0.3.0-SNAPSHOT" > "$work/out" 2>&1
code=$?
set -e
if [ "$code" -ne 1 ]; then
  fail "failing mvn: expected exit 1, got $code"
elif [ "$(grep -c '^args:' "$FAKE_MVN_LOG")" -ne 12 ]; then
  fail "failing mvn: expected 12 mvn invocations"
elif [ "$(grep -cE '^args:.* -Dmaven[.]repo[.]local[.]head=( |$)' "$FAKE_MVN_LOG")" -ne 12 ] ||
     [ "$(grep -cE '^args:.* -Dmaven[.]repo[.]local[.]tail=( |$)' "$FAKE_MVN_LOG")" -ne 12 ]; then
  fail "every retry must clear inherited local repository chains"
elif [ -n "$(leftover_repos)" ]; then
  fail "failing mvn: throwaway repository leaked past exit"
else
  pass "all 12 attempts run and give up with exit 1, repository cleaned up"
fi

# Catchable termination: SIGTERM must remove the throwaway repository and exit 128+15.
# The fake mvn blocks so the signal lands while the script is waiting on it (bash runs a
# trap only once the foreground child has gone), so the test signals the script and then
# the blocking mvn process before waiting for the script.
: > "$FAKE_MVN_LOG"
mvn_pidfile="$work/mvn.pid"
rm -f "$mvn_pidfile"
set +e
FAKE_MVN_HANG=1 FAKE_MVN_PIDFILE="$mvn_pidfile" bash "$target" "0.3.0-SNAPSHOT" > "$work/out" 2>&1 &
script_pid=$!
set -e
for _ in $(seq 1 100); do
  [ -s "$mvn_pidfile" ] && break
  /bin/sleep 0.05
done
if [ ! -s "$mvn_pidfile" ]; then
  fail "SIGTERM: fake mvn never started"
  kill -TERM "$script_pid" 2>/dev/null || true
  wait "$script_pid" 2>/dev/null || true
else
  mvn_pid="$(cat "$mvn_pidfile")"
  kill -TERM "$script_pid" 2>/dev/null || true
  kill -TERM "$mvn_pid" 2>/dev/null || true
  set +e
  wait "$script_pid"
  code=$?
  set -e
  if [ "$code" -ne 143 ]; then
    fail "SIGTERM: expected exit 143, got $code"
  elif [ -n "$(leftover_repos)" ]; then
    fail "SIGTERM: throwaway repository leaked past the termination"
  else
    pass "SIGTERM removes the throwaway repository and exits 143"
  fi
fi

if [ "$failures" -gt 0 ]; then
  echo "$failures test(s) failed" >&2
  exit 1
fi
echo "all tests passed"
