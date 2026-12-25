package eco.emergi.embit.android

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Asserts the dev flavor's cleartext allowance is scoped to the emulator host only, and that
 * staging/production ship no network_security_config at all (so they keep the platform default
 * of cleartext disabled). Reads the checked-in resource files directly rather than building an
 * APK per flavor.
 */
class NetworkSecurityConfigTest {

    private val devConfig = File("src/dev/res/xml/network_security_config.xml")

    @Test
    fun `dev flavor permits cleartext only to the emulator host and localhost`() {
        assertTrue(devConfig.exists(), "expected ${devConfig.path} to exist")
        val xml = devConfig.readText()

        assertTrue(xml.contains("cleartextTrafficPermitted=\"true\""))
        assertTrue(xml.contains("<domain includeSubdomains=\"false\">10.0.2.2</domain>"))
        assertTrue(xml.contains("<domain includeSubdomains=\"false\">localhost</domain>"))
    }

    @Test
    fun `staging and production ship no network_security_config`() {
        assertFalse(File("src/staging/res/xml/network_security_config.xml").exists())
        assertFalse(File("src/production/res/xml/network_security_config.xml").exists())
    }

    @Test
    fun `only the dev manifest overlay wires in the network security config`() {
        val devManifest = File("src/dev/AndroidManifest.xml").readText()
        assertTrue(devManifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))

        assertFalse(File("src/staging/AndroidManifest.xml").exists())
        assertFalse(File("src/production/AndroidManifest.xml").exists())
    }
}
