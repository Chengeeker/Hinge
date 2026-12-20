package com.hinge.office

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PhoneReceivedFileIndexTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun onlyThePublishedCopyIsScannedEvenAfterANameConflict() {
        val original = folder.newFile("收到的文件.txt").apply { writeText("original") }
        val temp = folder.newFile(".hinge-first.part").apply { writeText("incoming") }
        val paths = mutableListOf<String>()
        requestReceivedFileScan(temp) { paths.add(it) }
        val saved = PhoneWire.publish(temp, folder.root, original.name)
        requestReceivedFileScan(saved) { paths.add(it) }
        assertEquals(listOf(File(folder.root, "收到的文件 (1).txt").absolutePath), paths)
        assertEquals("original", original.readText())
        assertEquals("incoming", saved.readText())
    }

    @Test fun skipHiddenDirectoriesNoMediaAndMissingFiles() {
        val hidden = folder.newFolder(".private")
        val parent = folder.newFolder("album")
        val child = File(parent, "photos").apply { mkdir() }
        File(parent, ".nomedia").createNewFile()
        val paths = mutableListOf<String>()
        for (file in listOf(File(hidden, "private.jpg"), File(child, "photo.jpg"))) {
            file.writeText("saved")
            requestReceivedFileScan(file) { paths.add(it) }
        }
        requestReceivedFileScan(File(folder.root, "missing.txt")) { paths.add(it) }
        requestReceivedFileScan(folder.root) { paths.add(it) }
        assertTrue(paths.isEmpty())
    }

    @Test fun unavailableScannerCannotFailOrRemoveACompletedSave() {
        val saved = folder.newFile("empty.txt")
        var attempted = false
        requestReceivedFileScan(saved) {
            attempted = true
            throw SecurityException("scanner unavailable")
        }
        assertTrue(attempted)
        assertTrue(saved.isFile)
        assertEquals(0L, saved.length())
    }
}
