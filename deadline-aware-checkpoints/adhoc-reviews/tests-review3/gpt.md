No findings.

All changed tests are deterministic for their controlled interleavings, detect the intended mutant, and do not over-specify. The earlier blocking finding is resolved: adapter completion inside the group commit is now recorded and asserted afterward, so listener timeout cannot be swallowed or allow normal propagation to mask the mutant.
