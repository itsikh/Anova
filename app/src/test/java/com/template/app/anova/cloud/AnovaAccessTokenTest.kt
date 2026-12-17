package com.template.app.anova.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnovaAccessTokenTest {
    @Test fun `accepts official personal access tokens`() {
        assertTrue(AnovaAccessToken.looksValid("anova-eyJ0eXAiOiJKV1QiLCJhbGciOiJIUzI1NiJ9.e30.sig"))
    }

    @Test fun `rejects things that are not access tokens`() {
        assertFalse(AnovaAccessToken.looksValid(""))
        assertFalse(AnovaAccessToken.looksValid("anova-"))
        assertFalse(AnovaAccessToken.looksValid("eyJ0eXAiOiJKV1QiLCJhbGciOiJIUzI1NiJ9.e30.sig"))  // Firebase/JWT, no prefix
        assertFalse(AnovaAccessToken.looksValid("anova-abc def ghi jkl mno pqr"))               // pasted with spaces
    }

    @Test fun `detects a cut-off paste`() {
        assertFalse(AnovaAccessToken.looksTruncated("anova-eyJhbGciOiJIUzI1NiJ9.e30.c2ln"))
        assertTrue(AnovaAccessToken.looksTruncated("anova-eyJhbGciOiJIUzI1NiJ9.e30"))
        assertTrue(AnovaAccessToken.looksTruncated("anova-eyJhbGciOiJIUzI1NiJ9.e30."))
        assertFalse(AnovaAccessToken.looksTruncated("anova-abcdef1234567890abcdef"))   // non-JWT format allowed
    }
}
