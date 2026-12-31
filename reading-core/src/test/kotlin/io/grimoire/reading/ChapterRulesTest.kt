package io.grimoire.reading

import org.junit.Test

class ChapterRulesTest {
    private val vectors = ChapterRuleVectors()

    @Test fun gates() = vectors.gates()
    @Test fun correctedListings() = vectors.correctedListings()
    @Test fun ordinary() = vectors.ordinary()
    @Test fun doubts() = vectors.doubts()
    @Test fun conflictingChanges() = vectors.conflictingChanges()
    @Test fun protectedRefresh() = vectors.protectedRefresh()
    @Test fun pagingAndRefusals() = vectors.pagingAndRefusals()
    @Test fun movesAndNotices() = vectors.movesAndNotices()
    @Test fun exchangeCases() = vectors.exchangeCases()
    @Test fun exchangeOrder() = vectors.exchangeOrder()
    @Test fun growth() = vectors.growth()
}
