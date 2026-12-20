package com.lagradost.cloudstream3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Extensions link against these app classes by binary name and method descriptor; a missing one fails the load with
 * ClassNotFoundException or NoSuchMethodError. Descriptors are JVM descriptors (name + "(" params ")" return).
 */
class SyncLinkTest {
    private val p = "com.lagradost.cloudstream3."
    private val sp = "Lcom/lagradost/cloudstream3/syncproviders/"
    private val ani = "${sp}providers/AniListApi"

    private fun descriptor(c: Class<*>): String = when {
        c == Void.TYPE -> "V"
        c == Integer.TYPE -> "I"
        c == java.lang.Boolean.TYPE -> "Z"
        c == java.lang.Long.TYPE -> "J"
        c.isArray -> "[" + descriptor(c.componentType)
        else -> "L" + c.name.replace('.', '/') + ";"
    }

    private fun methodsOf(name: String): Set<String> {
        val c = Class.forName(p + name)
        return (c.methods.toList() + c.declaredMethods.toList()).map {
            it.name + "(" + it.parameterTypes.joinToString("") { t -> descriptor(t) } + ")" + descriptor(it.returnType)
        }.toSet() + c.declaredConstructors.map {
            "<init>(" + it.parameterTypes.joinToString("") { t -> descriptor(t) } + ")V"
        }
    }

    private val members = mapOf(
        "syncproviders.SyncRepo" to listOf("<init>(${sp}SyncAPI;)V", "authUser()${sp}AuthUser;"),
        "syncproviders.SyncAPI\$LibraryList" to listOf("getName()Lcom/lagradost/cloudstream3/utils/UiText;", "getItems()Ljava/util/List;"),
        "syncproviders.SyncAPI\$LibraryMetadata" to listOf("getAllLibraryLists()Ljava/util/List;"),
        "syncproviders.AccountManager\$Companion" to listOf("getAniListApi()$ani;"),
        "plugins.PluginManager" to listOf("getPluginsOnline()[Lcom/lagradost/cloudstream3/plugins/PluginData;", "unloadPlugin(Ljava/lang/String;)V"),
        "plugins.PluginData" to listOf("getInternalName()Ljava/lang/String;", "getFilePath()Ljava/lang/String;"),
        "MainActivity\$Companion" to listOf("getAfterPluginsLoadedEvent()Lcom/lagradost/cloudstream3/utils/Event;"),
        "utils.Event" to listOf("invoke(Ljava/lang/Object;)V"),
        "utils.UiText" to listOf("asString(Landroid/content/Context;)Ljava/lang/String;"),
        "syncproviders.providers.AniListApi\$Title" to listOf("getRomaji()Ljava/lang/String;", "getEnglish()Ljava/lang/String;"),
        "syncproviders.providers.AniListApi\$CoverImage" to listOf("getExtraLarge()Ljava/lang/String;", "getLarge()Ljava/lang/String;", "getMedium()Ljava/lang/String;"),
        "syncproviders.providers.AniListApi\$SeasonNextAiringEpisode" to listOf("getEpisode()Ljava/lang/Integer;"),
        "syncproviders.providers.AniListApi\$RecommendationConnection" to listOf("getEdges()Ljava/util/List;"),
        "syncproviders.providers.AniListApi\$RecommendationEdge" to listOf("getNode()$ani\$Recommendation;"),
        "syncproviders.providers.AniListApi\$Recommendation" to listOf("getMediaRecommendation()$ani\$RecommendedMedia;"),
        "syncproviders.providers.AniListApi\$RecommendedMedia" to listOf(
            "getId()Ljava/lang/Integer;", "getTitle()$ani\$MediaTitle;", "getCoverImage()$ani\$MediaCoverImage;",
        ),
        "syncproviders.providers.AniListApi\$MediaTitle" to listOf("getRomaji()Ljava/lang/String;", "getEnglish()Ljava/lang/String;"),
        "syncproviders.providers.AniListApi\$MediaCoverImage" to listOf("getLarge()Ljava/lang/String;"),
        "syncproviders.providers.AniListApi\$LikePageInfo" to listOf("getHasNextPage()Ljava/lang/Boolean;"),
    )

    @Test
    fun everyClassAndMemberResolvesByName() {
        for ((cls, wanted) in members) {
            val have = methodsOf(cls)
            for (m in wanted) assertTrue("$cls is missing $m (has ${have.sorted()})", m in have)
        }
    }

    @Test
    fun classesExtensionsReadOrSubclass() {
        for (n in listOf("syncproviders.AuthUser", "syncproviders.AccountManager", "syncproviders.providers.AniListApi", "utils.UiText\$DynamicString")) {
            assertNotNull(Class.forName(p + n))
        }
        // Compose's stability marker is read from the data classes by extensions built with Compose.
        for (n in listOf("Title", "CoverImage", "SeasonNextAiringEpisode", "RecommendationConnection", "LikePageInfo")) {
            val f = Class.forName("${p}syncproviders.providers.AniListApi\$$n").getField("\$stable")
            assertEquals(Integer.TYPE, f.type)
        }
        assertNotNull(Class.forName(p + "plugins.PluginManager").getField("INSTANCE"))
        assertNotNull(Class.forName(p + "MainActivity").getField("Companion"))
        assertNotNull(Class.forName(p + "syncproviders.AccountManager").getField("Companion"))
    }

    @Test
    fun loggedOutBehaviour() {
        val api = com.lagradost.cloudstream3.syncproviders.AccountManager.aniListApi
        val repo = com.lagradost.cloudstream3.syncproviders.SyncRepo(api)
        assertNull(repo.authUser())
        kotlinx.coroutines.runBlocking {
            assertNull(repo.library().getOrNull())
            assertEquals(false, repo.updateStatus("1", com.lagradost.cloudstream3.syncproviders.SyncAPI.SyncStatus(
                com.lagradost.cloudstream3.ui.SyncWatchType.NONE, null, null,
            )).getOrNull())
        }
        assertEquals(0, com.lagradost.cloudstream3.plugins.PluginManager.getPluginsOnline().size)
        var seen: Boolean? = null
        val observer: (Boolean) -> Unit = { seen = it }
        MainActivity.afterPluginsLoadedEvent += observer
        MainActivity.afterPluginsLoadedEvent(true)
        MainActivity.afterPluginsLoadedEvent -= observer
        assertEquals(true, seen)
    }
}
