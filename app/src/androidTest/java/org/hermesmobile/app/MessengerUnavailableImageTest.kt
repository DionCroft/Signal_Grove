package org.hermesmobile.app

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.FakeHermesApiClient
import org.hermesmobile.app.network.HistoryReadProjection
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Exercise the history parser, normalized Room references and real timeline without a network. */
class MessengerUnavailableImageTest {
    @get:Rule val compose = createComposeRule()

    @Test fun unavailableImageOnlyReplyStaysVisibleAcrossHistoryReadsWithoutInventingAnAction() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, HermesDatabase::class.java).build()
        val directory = File(context.cacheDir, "missing-image-" + UUID.randomUUID())
        val chat = Conversation("fixture:earlier", "fixture", "earlier")
        val preferences = AppPreferences(chinese = true, pinyin = true)
        val warning = "messenger-image-unavailable"
        var reads = 0
        var browserOpens = 0
        val browser = object : UriHandler {
            override fun openUri(uri: String) { browserOpens++ }
        }
        val source = object : FakeHermesApiClient() {
            override suspend fun messages(id: String): List<RemoteMessage> {
                assertEquals(chat.remoteId, id)
                reads++
                val row = buildJsonObject {
                    put("id", "reply")
                    put("role", "assistant")
                    put("timestamp", 1_700_000_120L)
                    putJsonArray("content") {
                        for (source in listOf("file:///private/missing-photo", "data:image/png;base64,!")) {
                            addJsonObject { put("type", "image_url"); put("image_url", source) }
                        }
                    }
                }
                val hidden = JsonObject(row + ("display_kind" to JsonPrimitive("hidden")))
                assertNull(HistoryReadProjection.message(hidden, "hidden"))
                return listOf(checkNotNull(HistoryReadProjection.message(row, "visible")))
            }
        }
        try {
            val dao = database.dao()
            val repository = HermesSessionRepository(dao, ImageMedia(ImageBlobStore(directory)))
            runBlocking {
                dao.save(chat)
                repository.importMessages(source, chat, exactSession = true)
            }
            val active = mutableStateOf<String?>(null)
            val rows = mutableStateOf<List<MessengerBubble>>(emptyList())
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalPreferences provides preferences, LocalUriHandler provides browser) {
                        active.value?.let { key -> Column { MessageTimeline(rows.value, key) } }
                    }
                }
            }
            repeat(2) {
                val messages = runBlocking { dao.history(chat.key) }
                assertEquals("", messages.single().content)
                assertEquals(List(2) { ImageRef(unavailable = true) }, ImageContent.refs(messages.single().imagesJson))
                val timeline = storedBubbles(chat.key, messages)
                compose.runOnIdle { rows.value = timeline; active.value = chat.key }
                compose.onAllNodesWithTag("messenger-reply").assertCountEquals(1)
                compose.onNodeWithTag(warning).assertIsDisplayed().assertTextEquals(Words.ImageUnavailable.localized(preferences))
                    .assertHasNoClickAction()
                compose.onNodeWithTag("messenger-message-actions").assertDoesNotExist()
                compose.onNodeWithTag("messenger-link").assertDoesNotExist()
                compose.onNodeWithTag("messenger-regenerate").assertDoesNotExist()
                // Even a stale bubble still in composition cannot expose media in a different account.
                compose.runOnIdle { active.value = "other:earlier" }
                compose.onNodeWithTag(warning).assertDoesNotExist()
                compose.runOnIdle { active.value = null }
                compose.onNodeWithTag("messenger-reply").assertDoesNotExist()
            }
            assertEquals(1, reads)
            assertEquals(0, browserOpens)
            assertFalse(directory.exists())
        } finally {
            database.close()
        }
    }
}
