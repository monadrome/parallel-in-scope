# Reverse verification

All runs used the verification worktree `.worktrees/jpa-assurance-verify` at the frozen head
`9bbeee488fddde0706e8a17e64407ad1e82c4619`, with the eighteen candidates copied into
`core/src/test/java/io/github/monadrome/parallelinscope/assurance/`. The two new-coverage
candidates below are byte-identical to the sealed files under `candidates/`. Each step ran through
the gate wrapper, which recorded its argv, exit status, and logs in `logs/commands.jsonl`. Each
patch was applied with `git apply`, reverted with `git apply -R`, and followed by
`git diff --exit-code -- core/src/main`, which exited 0 every time.

## CONTRACT-TDD-013 / a shorter member deadline cancels an AWAIT_ALL group

`patches/013-member-deadline-does-not-escalate-under-await-all.patch` escalates a member's own
deadline to its group only under `FAIL_FAST`. The candidate failed
(`logs/015-reverse-candidate-tdd-013.stdout.log`, exit 1): the sibling kept blocking until the
candidate's 30-second timeout. Apply, restore, and clean: logs 014, 016, 017, all exit 0.

## CONTRACT-TDD-018 / the join policy is per scope

`patches/018-nested-batch-inherits-await-all.patch` makes a nested batch that declares no policy run
as `AWAIT_ALL`, as if it inherited an enclosing `AWAIT_ALL`. The candidate failed
(`logs/019-reverse-candidate-tdd-018.stdout.log`, exit 1): an inner sibling expected `CANCELLED`
ended `SUCCESS`. Apply, restore, and clean: logs 018, 020, 021, all exit 0.

## Restored head

Both candidates pass together on the restored head (`logs/022-reverse-restored-run.stdout.log`,
exit 0).
