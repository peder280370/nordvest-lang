package nv.tests

import nv.tools.CodePictures
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** The pictures of code that README.md shows are the ones made from the sources beside them. */
class CodePicturesTest {
    private val root = NvCompilerTestBase().projectDir()
    private val sources = File(root, "docs/readme").listFiles { f -> f.extension == "nv" }.orEmpty()

    @Test fun `each picture was made from its source`() {
        assertTrue(sources.isNotEmpty())
        for (source in sources) {
            val picture = File(source.parentFile, source.nameWithoutExtension + ".svg")
            assertTrue(picture.exists(), "$picture is missing: ./gradlew :tools:readmePictures")
            assertEquals(source.readText(), CodePictures.sourceOf(picture.readText()), "${picture.name} is stale: ./gradlew :tools:readmePictures")
        }
    }

    @Test fun `the README shows each picture and links to its source`() {
        val readme = File(root, "README.md").readText()
        for (source in sources) {
            val name = source.nameWithoutExtension
            assertTrue("](docs/readme/$name.svg)](docs/readme/$name.nv)" in readme, "README.md does not show docs/readme/$name.svg")
        }
    }
}
