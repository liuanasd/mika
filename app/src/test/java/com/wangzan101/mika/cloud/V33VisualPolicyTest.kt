package com.wangzan101.mika.cloud

import org.junit.Assert.*
import org.junit.Test

class V33VisualPolicyTest {
    @Test fun areaBoundsAreSymmetricAndNeverEnlarged() {
        assertEquals(576 to 1280,V33VisualPolicy.size(1080,2400))
        assertEquals(1280 to 576,V33VisualPolicy.size(2400,1080))
        assertEquals(720 to 1280,V33VisualPolicy.size(1440,2560))
        assertEquals(320 to 100,V33VisualPolicy.size(320,100))
        assertEquals(1280 to 40,V33VisualPolicy.size(8192,256))
        assertNull(V33VisualPolicy.size(1,720))
        assertNull(V33VisualPolicy.size(30000,1))
        assertNull(V33VisualPolicy.size(4097,4097))
        assertEquals(122880,V33VisualPolicy.MAX_BYTES)
    }
    @Test fun opaqueSurfaceOnlyEmitsClosedPublicVocabularyOrUIValues() {
        for(s in listOf("Help","帮助 / Help","帮助","可用 55.63 GB","60 Hz","79%","Used: 200.3 GB"))
            assertTrue(s,V33VisualPolicy.publicToken(s))
        for(s in listOf("Jane Roe","inbox from John","123456","pay now","invite/call","alice@example.test","验证码"))
            assertFalse(s,V33VisualPolicy.publicToken(s))
        assertFalse(V33VisualPolicy.publicToken("Help / jane@example.test"))
    }
    @Test fun privacyChecksRejectSecretAndAccountCluesBeforeProjection() {
        for(s in listOf("请输入短信验证码","Password login","mailbox@example.test","Bearer confidentialToken"))
            assertTrue(s,V33VisualPolicy.privateText(s))
        assertTrue(V33VisualPolicy.eligibleLabel("Help"))
        assertFalse(V33VisualPolicy.eligibleLabel("password"))
    }
}
