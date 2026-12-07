package dev.openstream.tv.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCompatibilityTest {
    private val pkg = "dev.openstream.tv.firetvpreview"
    private val cert = "ab".repeat(32)

    @Test fun acceptsTheSamePackageAndCertificateRegardlessOfHexCase() {
        assertTrue(UpdateCompatibility.matches(pkg, setOf(cert), pkg, cert.uppercase()))
    }

    @Test fun refusesOtherAppsOrKeys() {
        assertFalse(UpdateCompatibility.matches(pkg, setOf(cert), "dev.openstream.tv", cert))
        assertFalse(UpdateCompatibility.matches(pkg, setOf(cert), pkg, "12".repeat(32)))
    }

    @Test fun refusesMissingOrAmbiguousCertificateMetadata() {
        assertFalse(UpdateCompatibility.matches(pkg, setOf(cert), pkg, ""))
        assertFalse(UpdateCompatibility.matches(pkg, emptySet(), pkg, cert))
        assertFalse(UpdateCompatibility.matches(pkg, setOf(cert, "12".repeat(32)), pkg, cert))
    }
}
