import json, subprocess, sys, pathlib
RUN = pathlib.Path(sys.argv[1]); B = 'core/src/main/java/io/github/monadrome/parallelinscope/'
CASES = [
 ("CONTRACT-TDD-003", "C-002", B+"Par.java",
  '''        MultiTaskContext parent =
                MultiTaskContext.requireDeadlineSource(options.timeout().orElse(null), "call timeout(Duration)");
        MultiTaskContext unit = admitUnit(options.spec(), elements.size(), parent);
        ImmutableList<T> list = snapshotInputs(elements, unit);
        if (k > list.size()) {''',
  '''        MultiTaskContext parent = MultiTaskContext.requireDeadlineSource(
                options.timeout().orElse(java.time.Duration.ofSeconds(30)), "call timeout(Duration)");
        MultiTaskContext unit = admitUnit(options.spec(), elements.size(), parent);
        ImmutableList<T> list = snapshotInputs(elements, unit);
        if (k > list.size()) {''', "contractTdd003_*"),
 ("CONTRACT-TDD-004", "C-003", B+"Par.java",
  "        return runtime.whileOpen(() -> raceWhileOpen(k, elements, function, options));",
  "        return raceWhileOpen(k, elements, function, options);", "contractTdd004_*"),
 ("CONTRACT-TDD-005", "C-004", B+"SlidingWindowSubmitter.java",
  "            this.start = Math.min(size, parallelism());", "            this.start = size;", "contractTdd005_*"),
 ("CONTRACT-TDD-009", "C-013", B+"BatchRaceResult.java",
  '''            throw TaskBatchResult.selectedFailure(
                    Verify.verifyNotNull(termination.failure()), "race '" + batchName + "' failed");''',
  '''            throw new RuntimeException(Verify.verifyNotNull(termination.failure()));''', "contractTdd009_*"),
 ("CONTRACT-TDD-013", "C-014", B+"TaskBatch.java",
  '''                return ScopeTermination.cancelled(Verify.verifyNotNull(
                        TokenOutcomes.cancellationReason(raceToken, batchName, null),''',
  '''                return ScopeTermination.cancelled(Verify.verifyNotNull(
                        CancellationReason.cancelledByCaller(batchName),''', "contractTdd013_*"),
 ("CONTRACT-TDD-017", "C-024", B+"TaskBatch.java",
  '''            case QUORUM_REACHED:
                return ScopeTermination.succeeded();''',
  '''            case QUORUM_REACHED:
                return raceToken.deadlineExpired()
                        ? ScopeTermination.cancelled(CancellationReason.deadlineExceeded(batchName))
                        : ScopeTermination.succeeded();''', "contractTdd017_*"),
 ("CONTRACT-TDD-018", "C-026", B+"CancellationToken.java",
  '''                        transitionTo(won ? QUORUM_REACHED : FAIL_FAST);
                        return () -> cancelBoundWork(allFutures);''',
  '''                        transitionTo(won ? QUORUM_REACHED : FAIL_FAST);
                        CancellationToken enclosing = parent;
                        return () -> {
                            cancelBoundWork(allFutures);
                            if (enclosing != null) {
                                enclosing.cancel();
                            }
                        };''', "contractTdd018_*"),
 ("CONTRACT-TDD-020", "C-032", B+"CancellationReason.java",
  "        return new CancellationReason(Kind.QUORUM_REACHED, source);",
  "        return new CancellationReason(Kind.CANCELLED_BY_CALLER, source);", "contractTdd020_*"),
]
out = []
for cid, contract, path, find, repl, method in CASES:
    src = pathlib.Path(path); orig = src.read_text()
    assert orig.count(find) == 1, (cid, 'find')
    src.write_text(orig.replace(find, repl))
    log = RUN / 'reverse-verification' / f'{cid}.log'
    argv = ['mvn', '-o', 'test', f'-Dtest=ParRaceKContractCandidatesTest#{method}', '-Dspotless.check.skip=true', '-Dsurefire.failIfNoSpecifiedTests=false', '-Djacoco.skip=true']
    with open(log, 'w') as f:
        code = subprocess.call(argv, stdout=f, stderr=subprocess.STDOUT)
    src.write_text(orig)
    restored = subprocess.call(['git', 'diff', '--quiet', '--', path]) == 0
    text = log.read_text()
    failed = ('<<< FAIL' in text or '<<< ERR' in text or 'COMPILATION ERROR' in text) and code != 0
    compiled = 'COMPILATION ERROR' not in text
    out.append(dict(candidate=cid, contract=contract, file=path, argv=argv, exitCode=code, expectedFailure=failed and compiled, compiled=compiled, restored=restored, log=str(log.relative_to(RUN))))
    print(cid, 'exit', code, 'failed-as-expected', failed and compiled, 'compiled', compiled, 'restored', restored, flush=True)
(RUN / 'reverse-verification' / 'results.json').write_text(json.dumps(out, indent=2))
