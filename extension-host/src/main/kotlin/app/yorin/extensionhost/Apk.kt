package app.yorin.extensionhost

import com.android.apksig.ApkVerifier
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * What an extension APK declares in its manifest, read the way Mihon's and Aniyomi's extension loaders read
 * PackageInfo. Both kinds are told apart by their feature: `tachiyomi.extension` (Mihon, manga) or
 * `tachiyomi.animeextension` (Aniyomi, anime); each kind has its own metadata keys.
 */
class ApkInfo(
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    /** The extension's kind from its `<uses-feature>`, null when the APK is not an extension. */
    val family: ExtensionFamily?,
    /**
     * `tachiyomix.name` (`aniyomix.name`), else the application label without "Tachiyomi: " ("Aniyomi: "), else null
     * (e.g. a resource label).
     */
    val name: String?,
    /** The application's meta-data, null when it has none (Android's `metaData` Bundle). */
    val metaData: Map<String, BinaryXml.Value>?,
) {
    val isExtension: Boolean get() = family != null

    private val keys get() =
        if (metaData?.containsKey(Keys.NOVEL.sourceClass) == true) Keys.NOVEL else Keys.of(family ?: ExtensionFamily.MANGA)

    /** The values the support check reads, typed as Android's Bundle getters return them. */
    val supportMetadata: ExtensionSupport.Metadata?
        get() = metaData?.let { m ->
            ExtensionSupport.Metadata(
                // Mihon reads Bundle.getFloat, Aniyomi Bundle.getInt: 0 when absent or of another type.
                extensionLib = when (family) {
                    ExtensionFamily.ANIME -> ((m[keys.extensionLib] as? BinaryXml.Value.IntValue)?.value ?: 0).toFloat()
                    else -> (m[keys.extensionLib] as? BinaryXml.Value.FloatValue)?.value ?: 0f
                },
                sourceClass = (m[keys.sourceClass] as? BinaryXml.Value.Str)?.value,
                nsfw = (m[keys.nsfw] as? BinaryXml.Value.IntValue)?.value ?: 0,
                contentWarning = m[keys.contentWarning]?.let { (it as? BinaryXml.Value.IntValue)?.value ?: 0 },
            )
        }

    /** The source classes in `tachiyomi.(anime)extension.class`, relative names completed with the package. */
    val sourceClasses: List<String>
        get() = (metaData?.get(keys.sourceClass) as? BinaryXml.Value.Str)?.value.orEmpty()
            .split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { if (it.startsWith(".")) packageName + it else it }

    /** The manifest names of one kind of extension. */
    class Keys(
        val feature: String,
        val sourceClass: String,
        val nsfw: String,
        val name: String,
        val extensionLib: String,
        val contentWarning: String,
        val labelPrefix: String,
    ) {
        companion object {
            val MANGA = Keys(
                feature = EXTENSION_FEATURE,
                sourceClass = METADATA_SOURCE_CLASS,
                nsfw = METADATA_NSFW,
                name = METADATA_NAME,
                extensionLib = METADATA_EXTENSION_LIB,
                contentWarning = METADATA_CONTENT_WARNING,
                labelPrefix = "Tachiyomi: ",
            )
            val NOVEL = Keys(
                feature = NOVEL_EXTENSION_FEATURE,
                sourceClass = "tachiyomi.novelextension.class",
                nsfw = "tachiyomi.novelextension.nsfw",
                name = METADATA_NAME,
                extensionLib = METADATA_EXTENSION_LIB,
                contentWarning = METADATA_CONTENT_WARNING,
                labelPrefix = "Tsundoku: ",
            )
            val ANIME = Keys(
                feature = "tachiyomi.animeextension",
                sourceClass = "tachiyomi.animeextension.class",
                nsfw = "tachiyomi.animeextension.nsfw",
                name = "aniyomix.name",
                extensionLib = "aniyomix.extensionLib",
                contentWarning = "aniyomix.contentWarning",
                labelPrefix = "Aniyomi: ",
            )

            fun of(family: ExtensionFamily) = when (family) {
                ExtensionFamily.MANGA -> MANGA
                ExtensionFamily.ANIME -> ANIME
            }
        }
    }

    companion object {
        const val EXTENSION_FEATURE = "tachiyomi.extension"
        const val NOVEL_EXTENSION_FEATURE = "tachiyomi.novelextension"
        const val ANIME_EXTENSION_FEATURE = "tachiyomi.animeextension"
        const val METADATA_SOURCE_CLASS = "tachiyomi.extension.class"
        const val METADATA_NSFW = "tachiyomi.extension.nsfw"
        const val METADATA_NAME = "tachiyomix.name"
        const val METADATA_EXTENSION_LIB = "tachiyomix.extensionLib"
        const val METADATA_CONTENT_WARNING = "tachiyomix.contentWarning"

        fun read(apk: File): ApkInfo {
            val manifestBytes = ZipFile(apk).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml") ?: throw IllegalArgumentException("Not an APK: no AndroidManifest.xml")
                zip.getInputStream(entry).use { it.readBytes() }
            }
            return fromManifest(BinaryXml.parse(manifestBytes))
        }

        fun fromManifest(manifest: BinaryXml.Element): ApkInfo {
            require(manifest.name == "manifest") { "Not an Android manifest" }
            val application = manifest.child("application")
            val metaData = application?.children("meta-data")
                ?.mapNotNull { e -> e.string("name")?.let { name -> e.attributes["value"]?.let { name to it } } }
                ?.toMap()
                ?.takeIf { it.isNotEmpty() }
            val label = application?.string("label")
            val features = manifest.children("uses-feature").mapNotNull { it.string("name") }.toSet()
            // Tsundoku's novel extensions are manga extensions under their own feature and keys.
            val novel = NOVEL_EXTENSION_FEATURE in features
            val family = when {
                EXTENSION_FEATURE in features || novel -> ExtensionFamily.MANGA
                ANIME_EXTENSION_FEATURE in features -> ExtensionFamily.ANIME
                else -> null
            }
            val keys = if (novel) Keys.NOVEL else Keys.of(family ?: ExtensionFamily.MANGA)
            return ApkInfo(
                packageName = manifest.string("package") ?: throw IllegalArgumentException("Manifest without package"),
                versionCode = manifest.int("versionCode")?.toLong() ?: 0L,
                versionName = manifest.string("versionName"),
                family = family,
                name = (metaData?.get(keys.name) as? BinaryXml.Value.Str)?.value
                    ?: label?.substringAfter(keys.labelPrefix),
                metaData = metaData,
            )
        }
    }
}

/** APK signatures, checked with apksig (the verifier of Android's own build tools). */
object ApkSignatures {

    class Result(
        /** SHA-256 of each signer certificate, lower-case hex: Mihon's signature hashes. Empty when not signed. */
        val signatures: List<String>,
        /** Why the APK does not verify, when it is signed but broken. */
        val error: String?,
    )

    fun verify(apk: File): Result {
        val result = try {
            ApkVerifier.Builder(apk).build().verify()
        } catch (e: Exception) {
            return Result(emptyList(), e.message ?: e.javaClass.simpleName)
        }
        if (!result.isVerified) {
            val errors = result.allErrors.map { it.toString() }
            return Result(emptyList(), errors.firstOrNull() ?: "signature does not verify")
        }
        return Result(result.signerCertificates.map { sha256(it.encoded) }, null)
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
