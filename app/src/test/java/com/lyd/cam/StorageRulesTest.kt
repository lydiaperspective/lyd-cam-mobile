package com.lyd.cam

import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class StorageRulesTest {
    @Test fun canonicalEndpoints(){
        assertEquals("https://immich.example.com/api",StorageRules.endpoint("https://immich.example.com/",false))
        assertEquals("https://immich.example.com/api",StorageRules.endpoint("https://immich.example.com/api/",false))
        assertEquals("http://192.168.1.4:2283/api",StorageRules.endpoint("http://192.168.1.4:2283",true))
        assertEquals("https://example.com/immich/api",StorageRules.endpoint("https://example.com/immich",false))
    }
    @Test fun unsafeEndpointsRejected(){
        for(s in listOf("http://example.com","ftp://example.com","https://user:pass@example.com","https://example.com?key=123","https://example.com#fragment","https://example.com/a/../b","https://example.com/%2e%2e/b")){
            assertTrue(s,runCatching{StorageRules.endpoint(s,false)}.isFailure)
        }
    }
    @Test fun originChecks(){
        val base=URI("https://example.com/api")
        assertTrue(StorageRules.sameOrigin(base,URI("https://EXAMPLE.com:443/api/assets")))
        assertFalse(StorageRules.sameOrigin(base,URI("https://example.com:2283/api")))
        assertFalse(StorageRules.sameOrigin(base,URI("http://example.com/api")))
        assertFalse(StorageRules.sameOrigin(base,URI("https://other.example/api")))
        assertFalse(StorageRules.sameOrigin(base,URI("https://user@example.com/api")))
    }
    @Test fun verificationRequiresBothExactDigestAndSize(){
        val digest="abc".byteInputStream().use(StorageRules::digest)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",digest.sha256)
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d",digest.sha1)
        assertTrue(StorageRules.verified(digest.sha256,3,digest))
        assertFalse(StorageRules.verified(digest.sha256,4,digest))
        assertFalse(StorageRules.verified("123",3,digest))
        assertFalse(StorageRules.verified(digest.sha256,0,digest))
        assertTrue(StorageRules.checksumMatches(digest.sha1.uppercase(),digest.sha1))
        assertTrue(StorageRules.checksumMatches("qZk+NkcGgWq6PiVxeFDCbJzQ2J0=",digest.sha1))
        assertFalse(StorageRules.checksumMatches("wrong",digest.sha1))
    }
    @Test fun storageLabels(){
        assertEquals("Immich only",StorageSummary(0,4,4,0,0,300).label)
        assertEquals("Mixed storage",StorageSummary(1,4,3,0,100,300).label)
        assertEquals("Local + Immich",StorageSummary(4,4,0,0,300,300).label)
        assertEquals("Partially backed up",StorageSummary(4,2,0,0,300,150).label)
        assertEquals("Missing originals",StorageSummary(1,2,1,1,100,100).label)
    }
}
