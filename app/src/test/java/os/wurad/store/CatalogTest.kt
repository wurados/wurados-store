package os.wurad.store

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogTest {
    private val hash = "a".repeat(64)
    private fun release(code: Int, channel: String) = """
        {"version":"1.$code","versionCode":$code,"apkUrl":"https://github.com/wurad/sample/releases/download/v1.$code/Sample.apk",
        "sha256":"$hash","size":12345,"channel":"$channel","changes":"Описание",
        "publishedAt":"2026-12-12T12:00:00Z"}
    """.trimIndent()
    private fun fixture() = """
        {"schema":1,"apps":[{"id":"sample","packageName":"os.wurad.sample","name":"Пример",
        "description":"Тест","icon":"","repository":"wurad/sample","certificateSha256":"$hash",
        "releases":[${release(1, "stable")},${release(2, "experimental")}]}]}
    """.trimIndent()

    @Test fun stableIsDefaultAndHistoryIsSorted() {
        val entry = parseCatalog(fixture()).apps.single()
        assertEquals(1L, entry.latest(false)?.code)
        assertEquals(2L, entry.latest(true)?.code)
        assertEquals(listOf(2L,1L), entry.releases.map { it.code })
    }
    @Test fun emptyCatalogIsValid() {
        assertTrue(parseCatalog("""{"schema":1,"apps":[]}""").apps.isEmpty())
    }
    @Test fun experimentalOnlyRequiresOptIn() {
        val root = JSONObject(fixture())
        root.getJSONArray("apps").getJSONObject(0).getJSONArray("releases").remove(0)
        val entry = parseCatalog(root.toString()).apps.single()
        assertNull(entry.latest(false))
        assertEquals(2L, entry.latest(true)?.code)
    }
    @Test fun rejectsDuplicateVersionCodes() {
        assertThrows(IllegalArgumentException::class.java) {
            parseCatalog(fixture().replace("\"versionCode\":2", "\"versionCode\":1"))
        }
    }
    @Test fun rejectsApkFromUnexpectedHostOrRepo() {
        for (replacement in listOf("https://example.org/wurad/sample", "https://github.com/other/sample")) {
            assertThrows(IllegalArgumentException::class.java) {
                parseCatalog(fixture().replace("https://github.com/wurad/sample", replacement))
            }
        }
    }
    @Test fun rejectsMissingCertificateAndBadHashes() {
        assertThrows(IllegalArgumentException::class.java) { parseCatalog(fixture().replace(hash, "bad")) }
    }
    @Test fun rejectsDuplicatePackages() {
        val root = JSONObject(fixture())
        val apps = root.getJSONArray("apps")
        val duplicate = JSONObject(apps.getJSONObject(0).toString()).put("id", "sample-two")
        apps.put(duplicate)
        assertThrows(IllegalArgumentException::class.java) { parseCatalog(root.toString()) }
    }
}
