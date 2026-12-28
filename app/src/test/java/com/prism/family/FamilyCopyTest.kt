package com.prism.family

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The `com.prism.family` folder is copied into every Prism app as it is. This fails when it was changed here: raise
 * [FamilyDoor.CODE_VERSION], put the new sum below, and copy the folder and this test to the other apps.
 */
class FamilyCopyTest {
    @Test fun theSameInEveryPrismApp() {
        val dir = listOf("src/main/java", "app/src/main/java", "src/main/kotlin", "app/src/main/kotlin").map { File(it, "com/prism/family") }.first { it.isDirectory }
        val sum = MessageDigest.getInstance("SHA-256")
        dir.listFiles()!!.sortedBy { it.name }.forEach { f ->
            sum.update(f.name.toByteArray())
            sum.update(f.readText().replace("\r\n", "\n").toByteArray())
        }
        assertEquals("2 f6d36acfd398f17f5e6540576dbbb4c49e40bd91c235527c52ef67d327b6792e", "${FamilyDoor.CODE_VERSION} " + sum.digest().joinToString("") { "%02x".format(it) })
    }
}
