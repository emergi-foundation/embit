package eco.emergi.embit.android

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Device identity and the emrgi bearer token must never ride along in an Android backup or
 * device-to-device transfer — cloning either onto a new device would let it impersonate this
 * install or reuse a signed-in session that belongs to the old one. Reads the checked-in
 * resource files directly rather than building an APK.
 */
class BackupRulesTest {

    private val excludedNames = listOf("embit_token_store", "embit_device_identity")

    @Test
    fun `fullBackupContent excludes the device identity and token store prefs`() {
        val xml = File("src/main/res/xml/backup_rules.xml").readText()

        excludedNames.forEach { name ->
            assertTrue(xml.contains(name), "expected backup_rules.xml to exclude $name")
        }
    }

    @Test
    fun `dataExtractionRules excludes the device identity and token store prefs from both cloud-backup and device-transfer`() {
        val xml = File("src/main/res/xml/data_extraction_rules.xml").readText()

        assertTrue(xml.contains("<cloud-backup>"))
        assertTrue(xml.contains("<device-transfer>"))
        excludedNames.forEach { name ->
            assertTrue(xml.contains(name), "expected data_extraction_rules.xml to exclude $name")
        }
    }

    @Test
    fun `the manifest wires both backup rule resources into the application`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()

        assertTrue(manifest.contains("android:fullBackupContent=\"@xml/backup_rules\""))
        assertTrue(manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""))
    }
}
