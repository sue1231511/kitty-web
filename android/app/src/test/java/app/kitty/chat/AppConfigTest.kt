package app.kitty.chat

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

class ServerConfigTest {
    @Test fun namesSubtitlesAndUrlsComeFromPublicConfig() {
        val result = parseConfig("https://chat.example.org/kit", JSONObject("""{
            "assistantName":"小岚","userName":"小禾","appTitle":"山风","userRef":"小禾同学","userPronoun":"TA",
            "loginSubtitle":"欢迎回来","assistantTagline":"随身伙伴","inputPlaceholder":"说点什么",
            "loginButton":"进入","loginPlaceholder":"口令","phoneAppName":"小舟","appName":"晴天",
            "callToolName":"call_he","avatarUrl":"/avatar.svg","voiceUrl":"https://voice.example.org/room/",
            "stickersEnabled":true,"searchEnabled":true,"drawEnabled":true,"ringEnabled":true,"version":"test"
        }"""), "应用")
        assertEquals("小岚", result.assistantName); assertEquals("小禾", result.userName)
        assertEquals("小禾同学", result.userRef); assertEquals("山风", result.appTitle)
        assertEquals("小舟", result.phoneAppName); assertEquals("晴天", result.appName)
        assertEquals("随身伙伴", result.assistantTagline); assertEquals("说点什么", result.inputPlaceholder)
        assertEquals("欢迎回来", result.loginSubtitle); assertEquals("进入", result.loginButton)
        assertEquals("口令", result.loginPlaceholder); assertEquals("call_he", result.callToolName)
        assertEquals("https://chat.example.org/avatar.svg", result.avatarUrl)
        assertEquals("https://voice.example.org/room", result.voiceUrl)
        assertTrue(result.ringEnabled && result.drawEnabled && result.searchEnabled && result.stickersEnabled)
    }

    @Test fun blankFieldsUseNeutralDefaultsAndNoVoice() {
        val config = parseConfig("https://a.example.org", JSONObject("""{"phoneAppName":" ","inputPlaceholder":"", "assistantName":null,"voiceUrl":"javascript:bad","avatarUrl":"file:///image"}"""), "应用")
        assertEquals(ServerConfig(phoneAppName = "应用"), config)
        assertEquals("发消息…", config.inputPlaceholder)
        assertEquals("助手", config.assistantName); assertEquals("我", config.userName)
        assertTrue(config.loginSubtitle.isEmpty() && config.assistantTagline.isEmpty())
        assertFalse(config.ringEnabled)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ConfigLoaderTest {
    private val app = RuntimeEnvironment.getApplication()
    private val a = "https://a.example.org"
    private val b = "https://b.example.org"
    @After fun reset() { AppConfig.current = ServerConfig() }

    @Test fun coldStartUsesCacheButFailureIsSilentAndNeutral() = runTest {
        val first = ConfigLoader(app, this, { JSONObject("""{"assistantName":"小岚","userName":"小禾","unrelated":"ignore"}""") }) {}
        first.select(a); advanceUntilIdle()
        assertEquals("小岚", AppConfig.current.assistantName)
        val cache = app.getSharedPreferences("kitty.public-config", Context.MODE_PRIVATE)
        assertFalse(cache.getString(a, "")!!.contains("unrelated"))
        AppConfig.current = ServerConfig()
        val retry = ConfigLoader(app, this, { throw java.io.IOException("offline") }) {}
        retry.select("$a/"); assertEquals("小岚", AppConfig.current.assistantName)
        advanceUntilIdle()
        assertEquals("助手", AppConfig.current.assistantName); assertEquals("我", AppConfig.current.userName)
        assertEquals(app.applicationInfo.loadLabel(app.packageManager).toString(), AppConfig.current.phoneAppName)
    }

    @Test fun changingServerDropsLateResponseAndEmptyInputDoesNotConnect() = runTest {
        val calls = mutableListOf<String>()
        val loader = ConfigLoader(app, this, { base ->
            calls += base
            if (base == a) withContext(NonCancellable) { delay(2000) }
            JSONObject().put("assistantName", if (base == a) "小岚" else "小雨")
        }) {}
        loader.select(""); loader.select("https://"); runCurrent()
        assertTrue(calls.isEmpty())
        loader.select(a); runCurrent(); loader.select(b, typing = true)
        assertEquals("助手", AppConfig.current.assistantName)
        advanceUntilIdle(); assertEquals(listOf(a, b), calls)
        assertEquals("小雨", AppConfig.current.assistantName)
    }

    @Test fun logoutRemembersServerButNotLoginToken() = runTest {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val old = ChatVault(app, key)
        assertEquals("", old.server)
        old.signIn(a, "fixture-token"); assertEquals(a, ChatVault(app, key).server)
        old.signOut(); assertNull(old.load("token:$a")); assertEquals(a, ChatVault(app, key).server)
        old.rememberServer(b); assertEquals(b, ChatVault(app, key).server)
    }
}
