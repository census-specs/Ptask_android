package com.example.data

import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Optional Supabase REST & RPC client matching Ptask's exact `ptask` SQL schema (`sg_*` functions).
 * Reads SUPABASE_URL and SUPABASE_PUBLISHABLE_KEY from BuildConfig (.env / Secrets).
 */
class SupabaseService {
    private val baseUrl: String = BuildConfig.SUPABASE_URL.trimEnd('/')
    private val apiKey: String = BuildConfig.SUPABASE_PUBLISHABLE_KEY
    private val json = Json { ignoreUnknownKeys = true }
    private val mediaType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    val isConfigured: Boolean get() = baseUrl.startsWith("https://") && apiKey.isNotBlank()

    fun publicUrl(slug: String): String = "ptask://join?s=$slug"

    sealed class Result<out T> {
        data class Ok<T>(val data: T) : Result<T>()
        data class Err(val message: String, val unauthorized: Boolean = false) : Result<Nothing>()
    }

    suspend fun signIn(email: String, password: String): Result<AccountProfile> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext Result.Err("Configure SUPABASE_URL et SUPABASE_PUBLISHABLE_KEY dans les secrets AI Studio.")
        runCatching {
            val body = buildJsonObject {
                put("email", JsonPrimitive(email.trim()))
                put("password", JsonPrimitive(password))
            }.toString().toRequestBody(mediaType)
            val req = Request.Builder()
                .url("$baseUrl/auth/v1/token?grant_type=password")
                .addHeader("apikey", apiKey)
                .post(body)
                .build()
            client.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) return@withContext Result.Err(mapAuthError(raw), res.code == 401)
                val root = json.parseToJsonElement(raw).jsonObject
                Result.Ok(parseSession(root) ?: return@withContext Result.Err("Réponse invalide"))
            }
        }.getOrElse { Result.Err("Pas de connexion internet") }
    }

    suspend fun refreshSession(refreshToken: String): Result<AccountProfile> = withContext(Dispatchers.IO) {
        if (!isConfigured || refreshToken.isBlank()) {
            return@withContext Result.Err("Session expirée : reconnecte-toi", unauthorized = true)
        }
        runCatching {
            val body = buildJsonObject {
                put("refresh_token", JsonPrimitive(refreshToken))
            }.toString().toRequestBody(mediaType)
            val req = Request.Builder()
                .url("$baseUrl/auth/v1/token?grant_type=refresh_token")
                .addHeader("apikey", apiKey)
                .post(body)
                .build()
            client.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) return@withContext Result.Err("Session expirée : reconnecte-toi", unauthorized = true)
                val root = json.parseToJsonElement(raw).jsonObject
                Result.Ok(parseSession(root) ?: return@withContext Result.Err("Session invalide", unauthorized = true))
            }
        }.getOrElse { Result.Err("Pas de connexion internet") }
    }

    suspend fun signUp(
        firstName: String,
        lastName: String,
        username: String,
        email: String,
        phone: String,
        password: String
    ): Result<AccountProfile?> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext Result.Err("Configure SUPABASE_URL et SUPABASE_PUBLISHABLE_KEY dans les secrets AI Studio.")
        runCatching {
            val body = buildJsonObject {
                put("email", JsonPrimitive(email.trim()))
                put("password", JsonPrimitive(password))
                put("data", buildJsonObject {
                    put("ptask", buildJsonObject {
                        put("firstName", JsonPrimitive(firstName))
                        put("lastName", JsonPrimitive(lastName))
                        put("username", JsonPrimitive(username))
                        put("phone", JsonPrimitive(phone))
                    })
                })
            }.toString().toRequestBody(mediaType)
            val req = Request.Builder()
                .url("$baseUrl/auth/v1/signup")
                .addHeader("apikey", apiKey)
                .post(body)
                .build()
            client.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) return@withContext Result.Err(mapAuthError(raw))
                val root = json.parseToJsonElement(raw).jsonObject
                val session = parseSession(root)
                Result.Ok(session) // null if email confirmation is required
            }
        }.getOrElse { Result.Err("Pas de connexion internet") }
    }

    suspend fun resetPassword(email: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext Result.Err("Synchronisation non configurée.")
        runCatching {
            val body = buildJsonObject { put("email", JsonPrimitive(email.trim())) }
                .toString().toRequestBody(mediaType)
            val req = Request.Builder()
                .url("$baseUrl/auth/v1/recover")
                .addHeader("apikey", apiKey)
                .post(body)
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@withContext Result.Err(mapAuthError(res.body?.string().orEmpty()))
                Result.Ok(Unit)
            }
        }.getOrElse { Result.Err("Pas de connexion internet") }
    }

    suspend fun rpc(token: String?, fn: String, params: JsonObject = buildJsonObject {}): Result<String> =
        withContext(Dispatchers.IO) {
            if (!isConfigured) return@withContext Result.Err("Synchronisation non configurée.")
            runCatching {
                val req = Request.Builder()
                    .url("$baseUrl/rest/v1/rpc/$fn")
                    .addHeader("apikey", apiKey)
                    .addHeader("Content-Profile", "ptask")
                    .addHeader("Accept-Profile", "ptask")
                    .apply { if (!token.isNullOrBlank()) addHeader("Authorization", "Bearer $token") }
                    .post(params.toString().toRequestBody(mediaType))
                    .build()
                client.newCall(req).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    if (!res.isSuccessful) {
                        val isAuthErr = res.code == 401 || raw.contains("jwt expired", ignoreCase = true)
                        return@withContext Result.Err(mapAuthError(raw), unauthorized = isAuthErr)
                    }
                    Result.Ok(raw)
                }
            }.getOrElse { Result.Err("Connexion nécessaire pour les objectifs partagés") }
        }

    suspend fun fetchSharedGoals(token: String): Result<List<SharedGoal>> {
        return when (val r = rpc(token, "sg_mine")) {
            is Result.Ok -> runCatching {
                val arr = json.parseToJsonElement(r.data).jsonArray
                Result.Ok(arr.map { parseSharedGoal(it.jsonObject) })
            }.getOrElse { Result.Err("Erreur de lecture des objectifs partagés") }
            is Result.Err -> r
        }
    }

    suspend fun fetchPublicSharedGoal(slug: String): Result<SharedGoal> {
        val params = buildJsonObject { put("p_slug", JsonPrimitive(slug)) }
        return when (val r = rpc(null, "sg_public", params)) {
            is Result.Ok -> runCatching {
                val el = json.parseToJsonElement(r.data)
                if (el is JsonNull) Result.Err("Objectif introuvable")
                else Result.Ok(parseSharedGoal(el.jsonObject))
            }.getOrElse { Result.Err("Objectif introuvable") }
            is Result.Err -> r
        }
    }

    suspend fun callSharedGoalRpc(token: String, fn: String, params: JsonObject): Result<SharedGoal> {
        return when (val r = rpc(token, fn, params)) {
            is Result.Ok -> runCatching {
                Result.Ok(parseSharedGoal(json.parseToJsonElement(r.data).jsonObject))
            }.getOrElse { Result.Err("Réponse inattendue du serveur") }
            is Result.Err -> r
        }
    }

    suspend fun callVoidRpc(token: String, fn: String, params: JsonObject): Result<Unit> {
        return when (val r = rpc(token, fn, params)) {
            is Result.Ok -> Result.Ok(Unit)
            is Result.Err -> r
        }
    }

    fun parseSharedGoal(obj: JsonObject): SharedGoal {
        val members = (obj["members"] as? JsonArray)?.map {
            val m = it.jsonObject
            SharedMember(
                userId = m["user_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                name = m["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                role = m["role"]?.jsonPrimitive?.contentOrNull ?: "member",
                validated = m["validated"]?.jsonPrimitive?.intOrNull ?: 0
            )
        } ?: emptyList()
        val tasks = (obj["tasks"] as? JsonArray)?.map {
            val t = it.jsonObject
            SharedTask(
                id = t["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                title = t["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                notes = t["notes"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                dur = t["dur"]?.jsonPrimitive?.intOrNull,
                assigneeId = t["assignee_id"]?.jsonPrimitive?.contentOrNull,
                assigneeName = t["assignee_name"]?.jsonPrimitive?.contentOrNull,
                status = t["status"]?.jsonPrimitive?.contentOrNull ?: "todo",
                note = t["note"]?.jsonPrimitive?.contentOrNull.orEmpty()
            )
        } ?: emptyList()
        return SharedGoal(
            id = obj["id"]?.jsonPrimitive?.contentOrNull ?: obj["slug"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            slug = obj["slug"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            color = obj["color"]?.jsonPrimitive?.contentOrNull?.takeIf { PtaskLogic.okColor(it) } ?: "#65558F",
            due = obj["due"]?.jsonPrimitive?.contentOrNull,
            capacity = obj["capacity"]?.jsonPrimitive?.intOrNull ?: 2,
            status = obj["status"]?.jsonPrimitive?.contentOrNull ?: "open",
            doneAt = obj["done_at"]?.jsonPrimitive?.contentOrNull,
            role = obj["role"]?.jsonPrimitive?.contentOrNull ?: "member",
            members = members,
            tasks = tasks
        )
    }

    private fun parseSession(root: JsonObject): AccountProfile? {
        val token = root["access_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val user = root["user"]?.jsonObject ?: return null
        if (token.isBlank()) return null
        val refresh = root["refresh_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val expiresIn = root["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L
        val expiresAtMs = root["expires_at"]?.jsonPrimitive?.longOrNull?.let { it * 1000L }
            ?: (System.currentTimeMillis() + expiresIn * 1000L)
        return parseUser(user, token, refresh, expiresAtMs)
    }

    private fun parseUser(user: JsonObject, token: String, refresh: String, expiresAtMs: Long): AccountProfile {
        val m = user["user_metadata"] as? JsonObject
        val p = m?.get("ptask") as? JsonObject
        val full = m?.get("full_name")?.jsonPrimitive?.contentOrNull.orEmpty()
        return AccountProfile(
            userId = user["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            firstName = p?.get("firstName")?.jsonPrimitive?.contentOrNull
                ?: full.split(" ").firstOrNull().orEmpty(),
            lastName = p?.get("lastName")?.jsonPrimitive?.contentOrNull
                ?: full.split(" ").drop(1).joinToString(" "),
            username = p?.get("username")?.jsonPrimitive?.contentOrNull.orEmpty(),
            email = user["email"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            phone = p?.get("phone")?.jsonPrimitive?.contentOrNull.orEmpty(),
            accessToken = token,
            refreshToken = refresh,
            expiresAtMs = expiresAtMs
        )
    }

    private fun mapAuthError(raw: String): String {
        val lower = raw.lowercase()
        return when {
            "invalid login" in lower -> "E-mail ou mot de passe incorrect"
            "not confirmed" in lower -> "E-mail pas encore confirmé : ouvre le lien reçu par mail"
            "rate limit" in lower || "too many" in lower -> "Trop de tentatives : réessaie dans quelques minutes"
            "network" in lower || "failed to" in lower -> "Pas de connexion internet"
            "weak" in lower || "at least" in lower -> "Mot de passe trop faible (6 caractères minimum)"
            "jwt expired" in lower -> "Session expirée : reconnecte-toi"
            else -> runCatching {
                val o = json.parseToJsonElement(raw).jsonObject
                o["msg"]?.jsonPrimitive?.contentOrNull
                    ?: o["message"]?.jsonPrimitive?.contentOrNull
                    ?: o["error_description"]?.jsonPrimitive?.contentOrNull
                    ?: "Une erreur est survenue"
            }.getOrDefault("Une erreur est survenue")
        }
    }
}
