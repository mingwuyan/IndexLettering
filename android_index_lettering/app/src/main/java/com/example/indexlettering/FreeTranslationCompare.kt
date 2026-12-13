package com.example.indexlettering

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object FreeTranslationCompare {
    enum class Provider(val label: String, val strategy: String) {
        BILIBILI("B站翻译", "整段按行合批，要求保持行数"),
        TENCENT("腾讯交互翻译", "原文数组原生合批"),
        VOLCENGINE("火山翻译", "整段一次发送"),
        ALIBABA("阿里翻译", "整段 multipart 一次发送"),
        YOUDAO("有道网页翻译", "整段一次发送，AES 解密"),
        ICIBA("金山词霸", "整段一次发送，AES 签名/解密"),
        IFLYREC("讯飞听见", "原文数组原生合批"),
        SO360("360翻译", "仅中英，日语不支持")
    }

    data class Result(
        val provider: Provider,
        val text: String,
        val elapsedMs: Long,
        val error: String? = null
    ) {
        val ok: Boolean get() = error == null && text.isNotBlank()
    }

    fun translateOne(provider: Provider, lines: List<String>): Result {
        val started = System.currentTimeMillis()
        val cleanLines = lines.map { it.trim() }.filter { it.isNotBlank() }
        return try {
            if (cleanLines.isEmpty()) throw IllegalStateException("没有可翻译文字")
            val text = cleanLines.joinToString("\n")
            val translated = when (provider) {
                Provider.BILIBILI -> translateBilibili(cleanLines)
                Provider.TENCENT -> translateTencent(cleanLines)
                Provider.VOLCENGINE -> translateVolcengine(text)
                Provider.ALIBABA -> translateAlibaba(text)
                Provider.YOUDAO -> translateYoudao(text)
                Provider.ICIBA -> translateIciba(text)
                Provider.IFLYREC -> translateIflyrec(cleanLines)
                Provider.SO360 -> throw IllegalStateException("360 免费网页接口只支持中英方向，日语已跳过")
            }
            Result(provider, translated, System.currentTimeMillis() - started)
        } catch (e: Throwable) {
            Result(
                provider,
                "",
                System.currentTimeMillis() - started,
                e.message?.take(220) ?: e.javaClass.simpleName
            )
        }
    }

    fun translateWithFallback(
        lines: List<String>,
        providers: List<Provider>,
        rejectSameAs: String? = null
    ): Result? {
        for (provider in providers) {
            val result = translateOne(provider, lines)
            if (result.ok && (rejectSameAs == null || result.text.trim() != rejectSameAs.trim())) {
                return result
            }
            val reason = if (!result.ok) {
                result.error ?: "未知错误"
            } else {
                "返回与原文相同"
            }
            InpaintLogger.add(
                "免费翻译",
                "${provider.label}失败: $reason, 输入=[${lines.joinToString(" / ").take(80)}]，自动换下一个"
            )
        }
        return null
    }

    fun translateAll(
        lines: List<String>,
        onResult: ((Result) -> Unit)? = null
    ): List<Result> {
        val results = mutableListOf<Result>()
        Provider.values().forEach { provider ->
            val result = translateOne(provider, lines)
            results.add(result)
            onResult?.invoke(result)
        }
        return results
    }

    private fun translateBilibili(lines: List<String>): String {
        val prompt = buildString {
            append("请把下面的日语按行翻译成自然通顺的简体中文。")
            append("必须严格保持与原文相同的行数和换行顺序，每行只输出对应译文，不要合并、拆分或解释。\n\n")
            append(lines.joinToString("\n"))
        }
        val body = JSONObject()
            .put("model", "Index-Translate-35B-A3B")
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
            .put("temperature", 0)
            .put("max_tokens", 4096)
            .put("stream", false)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            .toString()
        val response = JSONObject(requestString(
            "https://index-translate.bilibili.com/v1/chat/completions",
            "POST",
            body.toByteArray(Charsets.UTF_8),
            mapOf("Content-Type" to "application/json")
        ))
        val content = response.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optString("content", "").orEmpty()
        val cleaned = content.replace(Regex("<think>[\\s\\S]*?</think>"), "").trim()
        if (cleaned.isBlank()) throw IllegalStateException("B站返回空译文")
        val translatedLines = cleaned.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        if (translatedLines.size != lines.size) throw IllegalStateException(
            "B站返回行数=${translatedLines.size}，原文行数=${lines.size}"
        )
        return translatedLines.joinToString("\n")
    }

    private fun translateTencent(lines: List<String>): String {
        val clientKey = "browser-chrome-116.0.0-Android-${UUID.randomUUID()}-${System.currentTimeMillis()}"
        val body = JSONObject()
            .put("header", JSONObject()
                .put("fn", "auto_translation")
                .put("session", "")
                .put("client_key", clientKey)
                .put("user", ""))
            .put("type", "plain")
            .put("model_category", "normal")
            .put("text_domain", "")
            .put("source", JSONObject().put("lang", "ja").put("text_list", JSONArray(lines)))
            .put("target", JSONObject().put("lang", "zh"))
            .toString()
        val response = JSONObject(requestString(
            "https://transmart.qq.com/api/imt",
            "POST",
            body.toByteArray(Charsets.UTF_8),
            mapOf("Content-Type" to "application/json")
        ))
        val array = response.optJSONArray("auto_translation")
            ?: throw IllegalStateException(response.optString("error", "腾讯返回格式异常"))
        val result = (0 until array.length()).map { array.optString(it, "") }.filter { it.isNotBlank() }
        if (result.isEmpty()) throw IllegalStateException("腾讯返回空译文")
        return result.joinToString("\n")
    }

    private fun translateVolcengine(text: String): String {
        val body = JSONObject()
            .put("source_language", "ja")
            .put("target_language", "zh")
            .put("text", text)
            .toString()
        val response = JSONObject(requestString(
            "https://translate.volcengine.com/crx/translate/v1/",
            "POST",
            body.toByteArray(Charsets.UTF_8),
            mapOf("Content-Type" to "application/json")
        ))
        val status = response.optJSONObject("base_resp")?.optInt("status_code", -1) ?: -1
        if (status != 0) throw IllegalStateException("火山业务错误 status=$status")
        val translated = response.optString("translation", "")
        if (translated.isBlank()) throw IllegalStateException("火山返回空译文")
        return translated.trim()
    }

    private fun translateAlibaba(text: String): String {
        val tokenJson = JSONObject(requestString(
            "https://translate.alibaba.com/api/translate/csrftoken", "GET"
        ))
        val token = tokenJson.optString("token", "")
        val headerName = tokenJson.optString("headerName", "")
        if (token.isBlank() || headerName.isBlank()) throw IllegalStateException("阿里 CSRF 获取失败")
        val boundary = "----IndexLettering${System.currentTimeMillis()}"
        val fields = linkedMapOf(
            "query" to text,
            "srcLang" to "ja",
            "tgtLang" to "zh",
            "domain" to "general",
            "_csrf" to token
        )
        val bytes = buildMultipart(boundary, fields)
        val response = JSONObject(requestString(
            "https://translate.alibaba.com/api/translate/text",
            "POST",
            bytes,
            mapOf(
                "Content-Type" to "multipart/form-data; boundary=$boundary",
                headerName to token
            )
        ))
        if (!response.optBoolean("success", false)) {
            throw IllegalStateException(response.optString("message", "阿里业务错误"))
        }
        val translated = response.optJSONObject("data")?.optString("translateText", "").orEmpty()
        if (translated.isBlank()) throw IllegalStateException("阿里返回空译文")
        return translated.trim()
    }

    private fun translateYoudao(text: String): String {
        val ts = System.currentTimeMillis().toString()
        val keySign = md5Hex("client=fanyideskweb&mysticTime=$ts&product=webfanyi&key=asdjnjfenknafdfsdfsd")
        val keyParams = mapOf(
            "keyid" to "webfanyi-key-getter",
            "client" to "fanyideskweb",
            "product" to "webfanyi",
            "appVersion" to "1.0.0",
            "vendor" to "web",
            "pointParam" to "client,mysticTime,product",
            "mysticTime" to ts,
            "keyfrom" to "fanyi.web",
            "mid" to "1",
            "screen" to "1",
            "model" to "1",
            "network" to "wifi",
            "abtest" to "0",
            "yduuid" to "abcdefg",
            "sign" to keySign
        )
        val keyResponse = JSONObject(requestString(
            "https://dict.youdao.com/webtranslate/key?${query(keyParams)}", "GET"
        ))
        if (keyResponse.optInt("code", -1) != 0) throw IllegalStateException("有道密钥请求失败")
        val data = keyResponse.optJSONObject("data") ?: throw IllegalStateException("有道密钥为空")
        val secretKey = data.optString("secretKey", "")
        if (secretKey.isBlank()) throw IllegalStateException("有道 secretKey 为空")
        val aesKey = md5Bytes(data.optString("aesKey", ""))
        val aesIv = md5Bytes(data.optString("aesIv", ""))

        val ts2 = System.currentTimeMillis().toString()
        val sign = md5Hex("client=fanyideskweb&mysticTime=$ts2&product=webfanyi&key=$secretKey")
        val guest = "-${System.currentTimeMillis().toString().takeLast(10)}@10.108.162.139"
        val form = mapOf(
            "i" to text,
            "from" to "ja",
            "to" to "zh-CHS",
            "domain" to "0",
            "dictResult" to "false",
            "keyid" to "webfanyi",
            "sign" to sign,
            "client" to "fanyideskweb",
            "product" to "webfanyi",
            "appVersion" to "1.0.0",
            "vendor" to "web",
            "pointParam" to "client,mysticTime,product",
            "mysticTime" to ts2,
            "keyfrom" to "fanyi.web",
            "mid" to "1",
            "screen" to "1",
            "model" to "1",
            "network" to "wifi",
            "abtest" to "0",
            "yduuid" to "abcdefg"
        )
        val cipher = requestString(
            "https://dict.youdao.com/webtranslate",
            "POST",
            query(form).toByteArray(Charsets.UTF_8),
            mapOf(
                "Content-Type" to "application/x-www-form-urlencoded",
                "Origin" to "https://fanyi.youdao.com",
                "Referer" to "https://fanyi.youdao.com/",
                "Cookie" to "OUTFOX_SEARCH_USER_ID=$guest"
            )
        )
        val plain = aesCbcDecryptBase64Url(cipher, aesKey, aesIv)
        val translated = JSONObject(plain)
        if (translated.optInt("code", -1) != 0) throw IllegalStateException("有道业务错误")
        val resultArray = translated.optJSONArray("translateResult")
            ?: throw IllegalStateException("有道返回格式异常")
        val paragraphs = mutableListOf<String>()
        for (i in 0 until resultArray.length()) {
            val segments = resultArray.optJSONArray(i) ?: continue
            val sb = StringBuilder()
            for (j in 0 until segments.length()) {
                sb.append(segments.optJSONObject(j)?.optString("tgt", "").orEmpty())
            }
            if (sb.isNotBlank()) paragraphs.add(sb.toString())
        }
        if (paragraphs.isEmpty()) throw IllegalStateException("有道返回空译文")
        return paragraphs.joinToString("\n").trim()
    }

    private fun translateIciba(text: String): String {
        val digest = md5Hex("6key_web_new_fanyi6dVjYLFyzfkFkk$text").take(16)
        val sign = aesEcbEncryptBase64(digest, "L4fBtD5fLC9FQw22")
        val form = mapOf(
            "from" to "ja",
            "to" to "zh",
            "q" to text,
            "client" to "6",
            "auth_user" to "key_web_new_fanyi",
            "sign" to sign
        )
        val response = JSONObject(requestString(
            "https://ifanyi.iciba.com/index.php?c=trans&m=fyV2",
            "POST",
            query(form).toByteArray(Charsets.UTF_8),
            mapOf("Content-Type" to "application/x-www-form-urlencoded")
        ))
        val encrypted = response.optString("content", "")
        if (encrypted.isBlank()) throw IllegalStateException("词霸返回为空")
        val plain = JSONObject(aesEcbDecryptBase64(encrypted, "aahc3TfyfCEmER33"))
        if (plain.optInt("err_no", -1) != 0) throw IllegalStateException("词霸业务错误")
        val out = plain.optString("out", "")
        if (out.isBlank()) throw IllegalStateException("词霸返回空译文")
        return out.trim()
    }

    private fun translateIflyrec(lines: List<String>): String {
        val contents = JSONArray()
        lines.forEach { contents.put(JSONObject().put("text", it).put("frontBlankLine", 0)) }
        val body = JSONObject()
            .put("from", "3")
            .put("to", "1")
            .put("contents", contents)
            .toString()
        val response = JSONObject(requestString(
            "https://www.iflyrec.com/TranslationService/v1/textTranslation",
            "POST",
            body.toByteArray(Charsets.UTF_8),
            mapOf("Content-Type" to "application/json")
        ))
        if (response.optString("code", "") != "000000") {
            throw IllegalStateException("讯飞业务错误 code=${response.optString("code", "")}")
        }
        val biz = response.optJSONArray("biz") ?: throw IllegalStateException("讯飞返回格式异常")
        val result = (0 until biz.length()).mapNotNull { i ->
            biz.optJSONObject(i)?.optString("translateResult", "")?.takeIf { it.isNotBlank() }
        }
        if (result.isEmpty()) throw IllegalStateException("讯飞返回空译文")
        return result.joinToString("\n")
    }

    private fun requestString(
        url: String,
        method: String = "GET",
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap()
    ): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 12_000
        connection.readTimeout = 20_000
        connection.instanceFollowRedirects = true
        headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) IndexLettering")
        if (body != null) {
            connection.doOutput = true
            DataOutputStream(connection.outputStream).use { it.write(body) }
        }
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("HTTP $code: ${text.take(160)}")
            return text
        } finally {
            connection.disconnect()
        }
    }

    private fun buildMultipart(boundary: String, fields: Map<String, String>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        DataOutputStream(out).use { writer ->
            fields.forEach { (name, value) ->
                writer.writeBytes("--$boundary\r\n")
                writer.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                writer.write(value.toByteArray(Charsets.UTF_8))
                writer.writeBytes("\r\n")
            }
            writer.writeBytes("--$boundary--\r\n")
        }
        return out.toByteArray()
    }

    private fun query(params: Map<String, String>): String =
        params.entries.joinToString("&") { (key, value) ->
            "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }

    private fun md5Bytes(text: String): ByteArray =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))

    private fun md5Hex(text: String): String =
        md5Bytes(text).joinToString("") { "%02x".format(it) }

    private fun aesEcbEncryptBase64(text: String, key: String): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"))
        return Base64.getEncoder().encodeToString(cipher.doFinal(text.toByteArray(Charsets.UTF_8)))
    }

    private fun aesEcbDecryptBase64(text: String, key: String): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"))
        return String(cipher.doFinal(Base64.getDecoder().decode(text)), Charsets.UTF_8)
    }

    private fun aesCbcDecryptBase64Url(text: String, key: ByteArray, iv: ByteArray): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            IvParameterSpec(iv)
        )
        val cleaned = text.trim().replace("\n", "")
        val decoded = Base64.getUrlDecoder().decode(cleaned)
        return String(cipher.doFinal(decoded), Charsets.UTF_8)
    }
}
