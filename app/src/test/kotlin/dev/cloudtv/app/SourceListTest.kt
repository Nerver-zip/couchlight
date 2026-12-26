package dev.cloudtv.app

import org.junit.Assert.assertEquals
import org.junit.Test

class SourceListTest {
    private val films = SourceRef("1", "phone", "Films", "tree/films")
    private val series = SourceRef("2", "phone", "Series", "tree/series")
    private val videos = SourceRef("3", "phone", "", null, listOf("a", "b"))

    @Test
    fun aNewPlaceGoesLast() = assertEquals(listOf(films, series), listOf(films).adding(series))

    @Test
    fun thePlaceChosenTwiceIsListedOnceAndKeepsItsId() =
        assertEquals(listOf(films.copy(title = "Renamed"), series), listOf(films, series).adding(films.copy(id = "9", title = "Renamed")))

    @Test
    fun theSameFolderNameAtAnotherProviderIsAnotherPlace() {
        val cloud = SourceRef("4", "cloud", "Films", "tree/films")
        assertEquals(listOf(films, cloud), listOf(films).adding(cloud))
    }

    @Test
    fun singleVideosFormOnePlace() =
        assertEquals(listOf(videos.copy(videos = listOf("a", "b", "c"))), listOf(videos).adding(videos.copy(id = "9", videos = listOf("b", "c"))))

    @Test
    fun aRepairTakesThePositionAndTheIdOfTheBrokenPlace() {
        val moved = SourceRef("9", "phone", "Films", "tree/moved")
        assertEquals(listOf(moved.copy(id = "1"), series), listOf(films, series).adding(moved, insteadOf = "1"))
    }

    @Test
    fun repairedVideosReplaceTheUnreadableOnes() =
        assertEquals(listOf(videos.copy(videos = listOf("c"))), listOf(videos).adding(videos.copy(id = "9", videos = listOf("c")), insteadOf = "3"))

    @Test
    fun aRepairWithAPlaceThatIsAlreadyListedRemovesTheBrokenOne() =
        assertEquals(listOf(series), listOf(films, series).adding(series.copy(id = "9"), insteadOf = "1"))

    @Test
    fun aRepairOfAPlaceRemovedMeanwhileAddsIt() = assertEquals(listOf(series, films), listOf(series).adding(films, insteadOf = "7"))

    @Test
    fun sameFolderIdAcrossDifferentCloudAccountsIsIsolated() {
        val acc1 = SourceRef.folder("dropbox", "id:folder1", "Movies", account = "dbid:one")
        val acc2 = SourceRef.folder("dropbox", "id:folder1", "Movies", account = "dbid:two")
        assertEquals(listOf(acc1, acc2), listOf(acc1).adding(acc2))
    }

    @Test
    fun legacySourceWithoutAccountMatchesSameFolderWhenRepaired() {
        val legacy = SourceRef("1", "google-drive", "Movies", "root1")
        val renewed = SourceRef("9", "google-drive", "Movies", "root1", account = "user@example.com")
        assertEquals(listOf(renewed.copy(id = "1")), listOf(legacy).adding(renewed, insteadOf = "1"))
    }
}
