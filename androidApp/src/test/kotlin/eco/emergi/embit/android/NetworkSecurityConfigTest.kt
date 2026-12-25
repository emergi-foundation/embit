package eco.emergi.embit.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Resource assertions for the per-flavor network security config: only the dev flavor may permit
 * cleartext HTTP, and only to the emulator host and localhost; staging/production rely on the
 * platform default (cleartext disabled for targetSdk 28+) by defining no override at all.
 */
class NetworkSecurityConfigTest {

    @Test
    fun `dev flavor permits cleartext only to the emulator host and localhost`() {
        val config = parseXml(File("src/dev/res/xml/network_security_config.xml"))

        val baseConfig = config.getElementsByTagName("base-config").item(0) as Element
        assertEquals("false", baseConfig.getAttribute("cleartextTrafficPermitted"))

        val domainConfig = config.getElementsByTagName("domain-config").item(0) as Element
        assertEquals("true", domainConfig.getAttribute("cleartextTrafficPermitted"))

        val domains = domainConfig.getElementsByTagName("domain")
        val allowedHosts = (0 until domains.length).map { domains.item(it).textContent.trim() }
        assertEquals(setOf("10.0.2.2", "localhost"), allowedHosts.toSet())
    }

    @Test
    fun `dev manifest references the network security config`() {
        val manifest = File("src/dev/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))
    }

    @Test
    fun `staging and production define no network security override`() {
        assertFalse(File("src/staging/res/xml/network_security_config.xml").exists())
        assertFalse(File("src/production/res/xml/network_security_config.xml").exists())
    }

    private fun parseXml(file: File): Document =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
}
