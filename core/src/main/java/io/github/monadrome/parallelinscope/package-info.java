/**
 * Structured parallel execution, task groups, cooperative cancellation, observation, and extension
 * callbacks.
 */
@NullMarked
package io.github.monadrome.parallelinscope;

/* The execution kernel shares this package with the public types and stays package-private:
 * keep the library in one package rather than widening kernel visibility for a cross-package
 * call. PackageBoundaryTest keeps the single package; scripts/check-api-surface.py locks the
 * public surface. */

import org.jspecify.annotations.NullMarked;
