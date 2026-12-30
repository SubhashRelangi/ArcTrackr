package com.subhashrelangi.arctrackr.engine.category

import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide generation counter hub keeping cached category rules, merchant aliases,
 * and active category IDs consistent across manager instances without querying Room on
 * every transaction.
 *
 * Callers must bump the relevant version ONLY after a database mutation succeeds.
 * Cache readers capture the version before querying and commit results only if the
 * version has not changed in the meantime, preventing stale repopulation under concurrency.
 */
object CategoryKnowledgeCache {
    private val rulesGen = AtomicLong(0L)
    private val aliasesGen = AtomicLong(0L)
    private val categoriesGen = AtomicLong(0L)

    fun rulesVersion(): Long = rulesGen.get()
    fun aliasesVersion(): Long = aliasesGen.get()
    fun categoriesVersion(): Long = categoriesGen.get()

    fun invalidateRules(): Long = rulesGen.incrementAndGet()
    fun invalidateAliases(): Long = aliasesGen.incrementAndGet()
    fun invalidateCategories(): Long = categoriesGen.incrementAndGet()

    fun invalidateAll() {
        rulesGen.incrementAndGet()
        aliasesGen.incrementAndGet()
        categoriesGen.incrementAndGet()
    }
}
