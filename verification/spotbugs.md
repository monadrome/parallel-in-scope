# SpotBugs audit

SpotBugs is an opt-in static audit, not part of the default build. Error
Prone/NullAway already gate the default compile; SpotBugs is retained for the
detector families Error Prone does not implement:

- cross-thread access to ordinary fields (`AT_STALE_THREAD_WRITE_OF_PRIMITIVE`,
  `AT_NONATOMIC_64BIT_PRIMITIVE`)
- annotation versus runtime-contract mismatches
  (`NP_PARAMETER_MUST_BE_NONNULL_BUT_MARKED_AS_NULLABLE`)

The default CI build does not run this profile. The [reviewed baseline](spotbugs-exclude.xml)
excludes the defensive null check in the group member cast. Recheck the full output when
changing the baseline.

## Run

High-priority gate, using the reviewed baseline:

```bash
mvn -Pspotbugs -Dmaven.test.skip=true verify
```

Full report without failing the build:

```bash
mvn -Pspotbugs -Dspotbugs.threshold=Low -Dmaven.test.skip=true spotbugs:spotbugs
```

The report is written to `target/spotbugsXml.xml`. Triage a new finding before
adding an exclusion; the
baseline file is for reviewed false positives only, not for silencing whole
detector families.

## Why it is not a required gate

Error Prone covers the compile-time bug patterns this library relies on. The
SpotBugs high-priority findings on the current tree are the two reviewed
false positives above, so making the profile mandatory would add a build step
without a confirmed incremental defect. Keep the profile for periodic audits and
promote it to CI only after a scan finds a real high-priority defect that Error
Prone missed.
