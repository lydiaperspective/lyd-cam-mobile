package com.lyd.cam
import org.junit.Assert.*
import org.junit.Test

class ImportAndFocusTest {
    @Test fun newFileIsCopiedUnderEitherPolicy() {
        for(policy in DuplicatePolicy.entries)
            assertEquals(ImportDecision.COPY,DuplicateRules.decision(false,false,false,policy))
    }
    @Test fun exactDuplicateCanBeSkippedOrOverwritten() {
        assertEquals(ImportDecision.SKIP,DuplicateRules.decision(false,true,true,DuplicatePolicy.SKIP))
        assertEquals(ImportDecision.OVERWRITE,DuplicateRules.decision(false,true,true,DuplicatePolicy.OVERWRITE))
    }
    @Test fun protectedOrRepeatedDuplicateCannotBeOverwritten() {
        assertEquals(ImportDecision.SKIP,DuplicateRules.decision(false,true,false,DuplicatePolicy.OVERWRITE))
        assertEquals(ImportDecision.SKIP,DuplicateRules.decision(true,false,false,DuplicatePolicy.OVERWRITE))
    }
    @Test fun sensorMappingAccountsForCenterCrop() {
        // 4:3 sensor with 16:9 preview crops height to 2250 centered in 3000.
        assertEquals(2000 to 1500,FocusMath.sensorPoint(0.5f,0.5f,0,0,4000,3000,1920,1080))
        assertEquals(0 to 375,FocusMath.sensorPoint(0f,0f,0,0,4000,3000,1920,1080))
        assertEquals(3999 to 2625,FocusMath.sensorPoint(1f,1f,0,0,4000,3000,1920,1080))
    }
    @Test fun sensorMappingClampsToCroppedRegionWithNonzeroOrigin() {
        assertEquals(200 to 300,FocusMath.sensorPoint(-0.4f,-0.3f,200,300,1000,1000,640,640))
        assertEquals(1199 to 1299,FocusMath.sensorPoint(1.4f,1.3f,200,300,1000,1000,640,640))
    }
    @Test fun automaticVideoFlashRespondsToLowLightWithoutAssumingMissingMetadata() {
        assertTrue(FlashMath.lowLight(33_000_000L,800,false))
        assertTrue(FlashMath.lowLight(null,null,true))
        assertFalse(FlashMath.lowLight(5_000_000L,100,false))
        assertFalse(FlashMath.lowLight(null,null,false))
    }
    @Test fun contentIdentityDoesNotDependOnName() {
        val first="original CR2 bytes".byteInputStream().use(GalleryRules::hash)
        val renamed="original CR2 bytes".byteInputStream().use(GalleryRules::hash)
        val different="different exposure".byteInputStream().use(GalleryRules::hash)
        assertEquals(first,renamed)
        assertNotEquals(first,different)
    }
}
