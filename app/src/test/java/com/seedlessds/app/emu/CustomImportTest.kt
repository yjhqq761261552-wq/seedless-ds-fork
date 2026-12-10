package com.seedlessds.app.emu

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CustomImportTest {
    private val assets = File("src/main/assets")

    @Test
    fun actionReplayAndGroupedChtKeepTheirNamesAndUnsignedWords() {
        val plain = CheatImport.parseCodes("ffffffff 00000001", "Test")
        assertEquals("Test", plain.single().name)
        assertArrayEquals(intArrayOf(-1, 1), plain.single().words)

        val grouped = CheatImport.parseCodes(
            "[生命]+\n22004000 00000063\n\n[道具]\nD2000000 00000000", "Ignored",
        )
        assertEquals(listOf("生命", "道具"), grouped.map { it.name })
        assertArrayEquals(intArrayOf(0xD2000000.toInt(), 0), grouped.last().words)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsIncompleteActionReplayPair() {
        CheatImport.parseCodes("[Invalid]\n00000001", "Test")
    }

    @Test
    fun validatesBundledR4AndDisablesEnabledCodes() {
        val database = File(assets, "usrcheat.dat").readBytes()
        val original = database.copyOf()
        CheatImport.validateAndDisableDatabaseCodes(database)
        assertEquals(original.size, database.size)
        for (i in original.indices) {
            if (original[i] != database[i]) assertEquals(0.toByte(), database[i])
        }
        val disabled = database.copyOf()
        CheatImport.validateAndDisableDatabaseCodes(database)
        assertArrayEquals(disabled, database)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsTruncatedR4() {
        val database = File(assets, "usrcheat.dat").inputStream().use { it.readNBytes(0x130) }
        CheatImport.validateAndDisableDatabaseCodes(database)
    }

    @Test
    fun preparesStandaloneDsdAndNestedMultipassPreset() {
        val program = shader("linear.dsd")
        val standalone = linkedMapOf("custom.DSD" to program)
        assertEquals(listOf("custom.dfx"), FilterImport.prepare(standalone))
        assertTrue(standalone.getValue("custom.dfx").decodeImportText().contains("sampler:u_texture=0"))

        val files = (listOf("SMAA.dfx", "quilez.dsd") +
            File(assets, "shaders/smaa").listFiles()!!.map { "smaa/${it.name}" })
            .associate { "outer/$it" to shader(it) }.toMutableMap()
        assertEquals(listOf("outer/SMAA.dfx"), FilterImport.prepare(files))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRecipeWithMissingDependency() {
        FilterImport.prepare(mutableMapOf("zfast_lcd.dfx" to shader("zfast_lcd.dfx")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRecipeWithOutOfBoundsSampler() {
        val recipe = shader("zfast_lcd.dfx").decodeImportText().replace("sampler:u_texture=0", "sampler:u_texture=1")
        FilterImport.prepare(mutableMapOf(
            "zfast_lcd.dfx" to recipe.toByteArray(),
            "zfast_lcd.dsd" to shader("zfast_lcd.dsd"),
        ))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPathsOutsideTheImportFolder() {
        FilterImport.prepare(mutableMapOf("../linear.dsd" to shader("linear.dsd")))
    }

    private fun shader(name: String) = File(assets, "shaders/$name").readBytes()
}
