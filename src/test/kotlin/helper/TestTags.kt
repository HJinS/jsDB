package helper

/**
 * Kotest tag for specs that `./gradlew stressTest` repeats (CI's concurrency stress job).
 *
 * Put `@Tags(CONCURRENCY)` on a spec when its result depends on two or more threads touching the same buffer pool,
 * tree, or database at once - stress tests that let threads collide, tests that pin one thread on a latch to force
 * an interleaving, and race regressions that rebuild the state another thread would leave behind (e.g. a pin held
 * on a page a merge frees). Tag the whole spec, not single tests: kotest reads the annotation without creating the
 * spec, and a race test is usually the reason the spec exists.
 *
 * A spec that only has one concurrent case among many single-threaded ones (e.g. `BufferPoolManagerTest`) stays
 * untagged, so the stress job spends its time on races rather than on re-running unit tests.
 */
const val CONCURRENCY = "Concurrency"
