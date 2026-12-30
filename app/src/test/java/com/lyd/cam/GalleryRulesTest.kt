package com.lyd.cam
import org.junit.Test
import org.junit.Assert.*
import java.time.LocalDate
class GalleryRulesTest {
    @Test fun typesAreCaseInsensitive() {
        assertEquals(FileKind.RAW,FileKind.of("IMG_1234.CR2"))
        assertEquals(FileKind.RAW,FileKind.of("IMG_1234.CR3"))
        assertEquals(FileKind.PHOTO,FileKind.of("IMG_1234.JPG"))
        assertEquals(FileKind.PHOTO,FileKind.of("image.png"))
        assertEquals(FileKind.VIDEO,FileKind.of("MVI_9876.MOV"))
        assertNull(FileKind.of("readme.txt"))
    }
    @Test fun importPathUsesImportDayAndCaptureDay() {
        assertEquals("Import/2026-12-30/2025/03/09",GalleryRules.importPath(LocalDate.of(2026,12,30),LocalDate.of(2025,3,9)))
    }
    @Test fun filenamesCannotEscapeDestination() {
        assertFalse(GalleryRules.safeName("../../a\\b.jpg").contains('/'))
        assertFalse(GalleryRules.safeName("../../a\\b.jpg").contains('\\'))
        assertEquals("untitled",GalleryRules.safeName(".."))
    }
    @Test fun passwordVerificationUsesRandomSalt() {
        val first=GalleryRules.passwordHash("123456")
        val second=GalleryRules.passwordHash("123456")
        assertNotEquals(first,second)
        assertTrue(GalleryRules.matches("123456",first))
        assertFalse(GalleryRules.matches("wrong password",first))
    }
    @Test fun verifiedHashIsStable() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","abc".byteInputStream().use(GalleryRules::hash))
    }
}
