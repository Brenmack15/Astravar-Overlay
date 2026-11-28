package com.yazsras.astravar.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.util.UUID

private val cloudPrefix = Regex("/v3/continuities/[A-Za-z0-9][A-Za-z0-9._:-]{0,127}/")
private val cloudReadRoute = Regex("(?:capabilities|commands|review-status|settings|context|(?:receipts|sheet|links)/[A-Za-z0-9][A-Za-z0-9._:-]{0,127}|state\\?limit=[0-9]{1,3}(?:&after=[A-Za-z0-9][A-Za-z0-9._:-]{0,127}&atRevision=[0-9]+&atEpoch=[0-9]+&grantRevision=[0-9]+|&id=[A-Za-z0-9][A-Za-z0-9._:-]{0,127}&activeOnly=false&atRevision=[0-9]+&atEpoch=[0-9]+&grantRevision=[0-9]+)?)")

private const val linkedIdPattern = "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"
private val cloudLinkProjection = Regex("links/$linkedIdPattern(?:\\?after=${linkedIdPattern}~[a-z0-9_]{1,80}~${linkedIdPattern}&atEpoch=[0-9]+&atRevision=[0-9]+&grantRevision=[0-9]+)?")
private val formProjectionPath = Regex("forms/[A-Za-z0-9][A-Za-z0-9._:-]{0,127}/[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
private val actorProjectionPath = Regex("(?:spellbook|actions|pool-history)/[A-Za-z0-9][A-Za-z0-9._:-]{0,127}(?:\\?after=[A-Za-z0-9][A-Za-z0-9._:-]{0,127}&atRevision=[0-9]+&atEpoch=[0-9]+&grantRevision=[0-9]+)?")

internal fun validCloudDevicePath(path: String): Boolean {
    if (path.substringBefore('?').split('/').any { it == "." || it == ".." }) return false
    val prefix = cloudPrefix.matchAt(path, 0) ?: return false
    val route = path.substring(prefix.range.last + 1)
    return cloudReadRoute.matches(route) || cloudLinkProjection.matches(route) || primaryAssociationPath.matches(route) || formProjectionPath.matches(route) || actorProjectionPath.matches(route) || validRecordViewSuffix(route) || validArchiveSuffix(route) || validApprovalViewSuffix(route)
}

internal class CloudSession(val credential: OwnerSyncCredential, val access: String?) {
    val binding = CloudBinding(credential.origin, credential.campaignId, "device:${credential.credentialId}")
}

/** v3 uses one authenticated origin and a separately scoped cloud grant. There is deliberately no cutover request here. */
internal class CloudCampaignClient(
    internal val cache: CloudSnapshotCache,
    private val session: suspend () -> CloudSession?,
    private val transport: OwnerConnectionTransport,
    private val now: () -> Long = System::currentTimeMillis,
    private val mediaTransport: suspend (CloudSession,String,String,String?,ByteArray?) -> ByteArray = { s,id,kind,upload,bytes -> transferCloudImage(s,id,kind,upload,bytes) },
    private val waitForRead: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) }
) {
    private val lock = Mutex()
    @Volatile private var refreshGeneration = 0L
    private var rateLimit: Pair<CloudBinding, Long>? = null
    private val changed = MutableStateFlow(0L)
    val changes = changed.asStateFlow()
    private fun notifyCache() { changed.value++ }

    private suspend fun current(explicit: Boolean = false): CloudSession {
        val saved = cache.workspace()
        val current = session()
        if (current == null || current.credential.expiresAt <= now()) {
            if (saved?.visible == true) { cache.hide(); notifyCache() }
            throw OwnerSyncFailure("AUTHENTICATION_REQUIRED")
        }
        if (saved != null && saved.binding != current.binding) {
            if (saved.visible) { cache.hide(); notifyCache() }
            if (!explicit) throw OwnerSyncFailure("CLOUD_BINDING_CHANGED")
        }
        return current
    }

    private fun checkRateLimit(s: CloudSession) {
        rateLimit?.takeIf { it.first == s.binding }?.let { (_, until) ->
            val remaining = until - now()
            if (remaining > 0) throw OwnerSyncFailure("CLOUD_RATE_LIMITED", (remaining + 999) / 1000)
            rateLimit = null
        }
    }

    private fun rateFailure(s: CloudSession, supplied: Long?): OwnerSyncFailure {
        val retry = supplied?.takeIf { it in 1..86400 }
        if (retry != null) rateLimit = s.binding to (now() + retry * 1000)
        return OwnerSyncFailure("CLOUD_RATE_LIMITED", retry)
    }

    private suspend fun request(s: CloudSession, suffix: String, body: String? = null): JsonObject {
        val path = "/v3/continuities/${s.binding.continuity}/$suffix"
        require(validCloudDevicePath(path))
        checkRateLimit(s)
        val result = try {
            transport.request(s.binding.origin, path, s.credential, s.access, body)
        } catch (e: OwnerSyncFailure) {
            if (e.code == "SERVICE_AUTHORIZATION_REQUIRED" || e.code == "PRIVATE_GATEWAY_AUTH_REQUIRED") conceal()
            throw e
        }
        if (result.status in 200..299) return result.json
        if (result.status == 429) {
            throw rateFailure(s, (result.json["error"] as? JsonObject)?.get("retryAfterSeconds")?.jsonPrimitive?.longOrNull)
        }
        val baselineRequest=suffix=="capabilities" || suffix.startsWith("state?limit=20")
        if(result.status==401 || baselineRequest && result.status in setOf(403,404)) conceal()
        else if(result.status==403 && cache.workspace()?.visible==true) {
            // An operation-level denial may simply reflect a narrower grant. Verify the grant before retaining its old rows.
            try {
                val check=request(s,"capabilities")
                validateGrant(s,check)
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(_:Exception){conceal()}
        }
        val code = (result.json["error"] as? JsonObject)?.get("code")?.jsonPrimitive?.contentOrNull
        if (suffix == "commands" && body != null && result.status in setOf(400, 403, 404, 409, 422) &&
            code != null && code !in setOf("COMMAND_ID_REUSED", "COMMAND_ID_CONFLICT")) {
            val id = Json.parseToJsonElement(body).jsonObject.cloudText("commandId")
            cache.acknowledge(s.binding, id); notifyCache()
        }
        throw OwnerSyncFailure(code?.takeIf { it.matches(Regex("[A-Z0-9_]{1,80}")) } ?: "CLOUD_HTTP_${result.status}")
    }

    private fun conceal() {
        if(cache.workspace()?.visible==true){cache.hide();notifyCache()}
    }

    private fun validateGrant(s:CloudSession,proof:JsonObject) {
        val saved=cache.workspace() ?: throw OwnerSyncFailure("CLOUD_NOT_SELECTED")
        if(saved.binding!=s.binding || proof.cloudText("subject")!=s.binding.subject ||
            proof.cloudText("continuityId")!=s.binding.continuity || proof.getValue("grantRevision").jsonPrimitive.long!=saved.version.grantRevision ||
            proof.getValue("epoch").jsonPrimitive.long!=saved.version.epoch) {
            conceal();throw OwnerSyncFailure("CLOUD_GRANT_UNVERIFIED")
        }
    }

    suspend fun workspace(): CloudSnapshot? = withContext(Dispatchers.IO) {
        lock.withLock {
            if(cache.workspace()?.visible==true) {
                try { current() } catch (_: OwnerSyncFailure) { /* current() concealed the unbound snapshot */ }
                val checked=cache.workspace()
                if(checked?.visible==true && checked.version.grantExpiresAt<=now()){cache.hide();notifyCache()}
            }
            cache.workspace()
        }
    }

    suspend fun refresh(openExisting: Boolean = false): CloudSnapshot {
        val atStart = refreshGeneration
        return withContext(Dispatchers.IO) {
            lock.withLock {
                val s = current(explicit = openExisting)
                val previous = cache.workspace()
                if (!openExisting && previous?.binding != s.binding) throw OwnerSyncFailure("CLOUD_NOT_SELECTED")
                if (atStart != refreshGeneration && previous?.visible == true &&
                    previous.binding == s.binding && previous.version.grantExpiresAt > now()) return@withLock previous
                val result = try { refreshLocked(s, openExisting) }
                catch (failure: OwnerSyncFailure) {
                    if (failure.code != "SNAPSHOT_CHANGED") throw failure
                    refreshLocked(s, openExisting)
                }
                refreshGeneration++
                result
            }
        }
    }

    private suspend fun snapshotPage(s: CloudSession, path: String, explicit: Boolean): JsonObject {
        repeat(3) {
            try { return request(s, path) } catch (e: OwnerSyncFailure) {
                val seconds = e.retryAfterSeconds
                if (e.code != "CLOUD_RATE_LIMITED" || seconds == null || seconds !in 1..60) throw e
                waitForRead(seconds * 1000)
                if (current(explicit).binding != s.binding) throw OwnerSyncFailure("CLOUD_BINDING_CHANGED")
            }
        }
        return request(s, path)
    }

    private suspend fun refreshLocked(s: CloudSession, explicit: Boolean): CloudSnapshot {
        val token = UUID.randomUUID().toString()
        var expected: CloudVersion? = null
        var after: String? = null
        cache.clearIncomplete()
        try {
            do {
                val v = expected
                val path = if (v == null) "state?limit=20" else
                    "state?limit=20&after=$after&atRevision=${v.revision}&atEpoch=${v.epoch}&grantRevision=${v.grantRevision}"
                val response = snapshotPage(s, path, explicit)
                val page = cloudPage(response, s.binding, after, v, now())
                val old = cache.workspace()
                if(v==null && old?.visible==true && old.binding==s.binding && old.version==page.version) {
                    if(current(explicit).binding!=s.binding)throw OwnerSyncFailure("CLOUD_BINDING_CHANGED")
                    cache.checked(now())
                    notifyCache()
                    return requireNotNull(cache.workspace())
                }
                if (old?.visible == true && (old.binding != s.binding ||
                    page.version.grantRevision != old.version.grantRevision || page.version.epoch != old.version.epoch)) {
                    cache.hide(); notifyCache()
                }
                expected = page.version
                cache.stage(token, page)
                after = page.nextAfter
            } while (after != null)
            if (current(explicit).binding != s.binding) throw OwnerSyncFailure("CLOUD_BINDING_CHANGED")
            cache.publish(s.binding, requireNotNull(expected), now(), token, explicit)
            notifyCache()
            return requireNotNull(cache.workspace())
        } finally { cache.discard(token) }
    }

    /** Offline reads still require this installation's same, locally valid credential and last observed grant. */
    suspend fun validUntil(): Long = withContext(Dispatchers.IO) {
        val s = session() ?: return@withContext 0L
        val w = cache.workspace() ?: return@withContext 0L
        if (!w.visible || w.binding != s.binding) 0L else minOf(w.version.grantExpiresAt,s.credential.expiresAt)
    }

    private suspend fun <T> localRead(reviewed: CloudSnapshot?, read: (CloudSnapshot) -> T): T = withContext(Dispatchers.IO) {
        val s = session()
        if (s == null || s.credential.expiresAt <= now()) {
            workspace()
            throw OwnerSyncFailure("AUTHENTICATION_REQUIRED")
        }
        try { cache.readWorkspace(s.binding,reviewed,now(),read) }
        catch (failure: OwnerSyncFailure) {
            if (failure.code == "CLOUD_GRANT_UNVERIFIED") workspace()
            throw failure
        }
    }

    suspend fun record(id: String, reviewed: CloudSnapshot? = null): JsonObject? = try {
        localRead(reviewed) { w -> cache.record(w.binding,now(),id) }
    } catch (failure: OwnerSyncFailure) {
        if (reviewed != null || failure.code !in setOf("CLOUD_GRANT_UNVERIFIED","CLOUD_NOT_SELECTED")) throw failure
        null
    }

    suspend fun records(after: String = "", kinds: Set<String> = emptySet(), actorId: String? = null, query: String = ""): List<JsonObject> =
        localRead(null) { w -> cache.records(w.binding,now(),after,kinds=kinds,actorId=actorId,query=query) }

    suspend fun actorForms(actorId: String, reviewed: CloudSnapshot): List<JsonObject> = withContext(Dispatchers.IO) {
        lock.withLock {
            val session = current()
            val state = cache.workspace() ?: throw OwnerSyncFailure("CLOUD_NOT_SELECTED")
            if (!state.visible || state.version.grantExpiresAt <= now()) throw OwnerSyncFailure("CLOUD_GRANT_UNVERIFIED")
            if (reviewed.binding != state.binding || reviewed.version != state.version) throw OwnerSyncFailure("CLOUD_REVIEW_STALE")
            val forms = mutableListOf<JsonObject>()
            var cursor = ""
            do {
                val page = cache.records(session.binding, now(), cursor, 100, setOf("form"), actorId)
                forms.addAll(page)
                if (page.size < 100) break
                cursor = page.last().cloudText("id")
            } while (true)
            forms.sortedBy { (it["data"] as? JsonObject)?.get("orderKey")?.jsonPrimitive?.contentOrNull ?: it.cloudText("id") }
        }
    }

    suspend fun actorHistory(actorId: String, kinds: Set<String>, limit: Int = 50, before: CloudHistoryCursor? = null,
        reviewed: CloudSnapshot? = null): List<JsonObject> = withContext(Dispatchers.IO) {
        lock.withLock {
            val s = current()
            val w = cache.workspace() ?: throw OwnerSyncFailure("CLOUD_NOT_SELECTED")
            if (!w.visible || w.version.grantExpiresAt <= now()) throw OwnerSyncFailure("CLOUD_GRANT_UNVERIFIED")
            if (reviewed != null && (reviewed.binding != w.binding || reviewed.version != w.version)) throw OwnerSyncFailure("CLOUD_REVIEW_STALE")
            cache.actorHistory(s.binding,now(),actorId,kinds,limit,before)
        }
    }

    suspend fun pending(): List<JsonObject> = withContext(Dispatchers.IO) {
        lock.withLock {
            val s = current()
            val w = cache.workspace()
            if (w?.visible != true || w.version.grantExpiresAt <= now()) emptyList() else cache.pending(s.binding)
        }
    }

    suspend fun uncertain(operation: String? = null, actorId: String? = null): JsonObject? = withContext(Dispatchers.IO) {
        lock.withLock {
            val s = current()
            val w = cache.workspace()
            if (w?.visible != true || w.version.grantExpiresAt <= now()) null else cache.uncertain(s.binding, operation, actorId)
        }
    }

    /** Re-read the submitted command and current state separately. A dropped response leaves the original local intent for inspection. */
    suspend fun submit(operation: String, args: JsonObject, reviewed: CloudSnapshot, commandId:String=UUID.randomUUID().toString()): JsonObject = withContext(Dispatchers.IO) {
        lock.withLock {
            val s = current()
            require(cloudIdentifier.matches(commandId))
            val previous=cache.command(s.binding,commandId)
            if(previous!=null){
                require(previous.cloudText("operation")==operation && previous["args"]==args &&
                    previous.getValue("epoch").jsonPrimitive.long==reviewed.version.epoch &&
                    previous.getValue("expectedRevision").jsonPrimitive.long==reviewed.version.revision && reviewed.binding==s.binding)
                return@withLock retryLocked(s,previous)
            }
            val w = cache.workspace() ?: throw OwnerSyncFailure("CLOUD_NOT_SELECTED")
            if (!w.visible || w.version != reviewed.version || w.binding != reviewed.binding ||
                w.version.grantExpiresAt <= now()) throw OwnerSyncFailure("CLOUD_REVIEW_STALE")
            val actorId = args["actorId"]?.jsonPrimitive?.contentOrNull
            if (cache.uncertain(s.binding, operation, actorId) != null) throw OwnerSyncFailure("CLOUD_PRIOR_COMMAND_UNVERIFIED")
            val command = buildJsonObject {
                put("version", 1); put("commandId", commandId)
                put("epoch", w.version.epoch); put("expectedRevision", w.version.revision)
                put("operation", operation); put("args", args)
            }
            cache.remember(s.binding, command)
            notifyCache()
            val response = request(s, "commands", command.toString())
            require(response.cloudText("commandId") == command.cloudText("commandId"))
            if (response.cloudText("status") == "PENDING_APPROVAL") {
                verifyOriginalEnvelope(command, response)
                cache.acknowledge(s.binding, commandId); notifyCache(); response
            } else verifyLocked(s, commandId)
        }
    }

    suspend fun retry(id: String): JsonObject = withContext(Dispatchers.IO) {
        lock.withLock {
            val s = current()
            val command = cache.command(s.binding,id) ?: throw OwnerSyncFailure("COMMAND_UNKNOWN")
            retryLocked(s,command)
        }
    }

    private suspend fun retryLocked(s:CloudSession,command:JsonObject):JsonObject {
        val id=command.cloudText("commandId")
        try { return verifyLocked(s,id) } catch (failure: OwnerSyncFailure) {
            if (failure.code != "COMMAND_UNKNOWN") throw failure
        }
        val state = refreshLocked(s,false)
        if (state.version.epoch != command.getValue("epoch").jsonPrimitive.long ||
            state.version.revision != command.getValue("expectedRevision").jsonPrimitive.long) {
            // It could have committed between the first receipt lookup and reading the advanced state.
            // Only a second authoritative absence now proves the frozen envelope cannot spend anything.
            try { return verifyLocked(s, id) } catch (failure: OwnerSyncFailure) {
                if (failure.code != "COMMAND_UNKNOWN") throw failure
            }
            cache.acknowledge(s.binding, id); notifyCache()
            throw OwnerSyncFailure("CLOUD_UNSUBMITTED_STALE")
        }
        val result = request(s,"commands",command.toString())
        require(result.cloudText("commandId")==id)
        return if (result.cloudText("status") == "PENDING_APPROVAL") {
            verifyOriginalEnvelope(command, result)
            cache.acknowledge(s.binding, id); notifyCache(); result
        } else verifyLocked(s,id)
    }

    suspend fun reviewCount(): Int = withContext(Dispatchers.IO) {
        lock.withLock {
            val s = current()
            val response=request(s,"review-status")
            response.getValue("actionableCount").jsonPrimitive.int.also { require(it >= 0) }
        }
    }

    private fun verifyOriginalEnvelope(command: JsonObject, observed: JsonObject) {
        val actual = (observed["digest"] as? JsonPrimitive)?.contentOrNull
        val expected = OwnerSyncProtocol.hash(OwnerSyncProtocol.canonical(command))
        if (actual != expected) throw OwnerSyncFailure("CLOUD_RECEIPT_DIGEST_UNVERIFIED")
    }

    /** Read retained evidence using the current grant. Looking at an earlier epoch cannot resolve a current outbox entry. */
    suspend fun historicalReceipt(snapshot: CloudSnapshot, id: String): JsonObject = withContext(Dispatchers.IO) {
        lock.withLock {
            require(cloudIdentifier.matches(id))
            val s = current()
            val w = cache.workspace()
            if (w?.visible != true || w.binding != snapshot.binding || w.version != snapshot.version ||
                w.version.grantExpiresAt <= now()) throw OwnerSyncFailure("CLOUD_REVIEW_STALE")
            val observed = request(s, "receipts/$id")
            val receipt = observed["receipt"] as? JsonObject ?: throw OwnerSyncFailure("CLOUD_NO_TERMINAL_RECEIPT")
            val epoch = receipt.getValue("epoch").jsonPrimitive.long
            val revision = receipt.getValue("revision").jsonPrimitive.long
            require(receipt.cloudText("commandId") == id && observed.cloudText("commandId") == id &&
                receipt.cloudText("transactionId").isNotBlank() && observed["status"] == receipt["status"] &&
                observed["epoch"] == receipt["epoch"] && observed["revision"] == receipt["revision"] &&
                observed.cloudText("digest").matches(Regex("[0-9a-f]{64}")))
            cache.command(s.binding, id)?.let { verifyOriginalEnvelope(it, observed) }
            val grant = request(s, "capabilities")
            validateGrant(s, grant)
            val activeEpoch = grant.getValue("epoch").jsonPrimitive.long
            val activeRevision = grant.getValue("revision").jsonPrimitive.long
            require(epoch in 1..activeEpoch && revision >= 0 && (epoch < activeEpoch || revision <= activeRevision))
            observed
        }
    }

    suspend fun verify(id: String): JsonObject = withContext(Dispatchers.IO) {
        lock.withLock { verifyLocked(current(), id) }
    }

    private suspend fun verifyLocked(s: CloudSession, id: String): JsonObject {
        require(cloudIdentifier.matches(id))
        val response = request(s, "receipts/$id")
        require(response.cloudText("commandId") == id)
        cache.command(s.binding, id)?.let { verifyOriginalEnvelope(it, response) }
        if (response.cloudText("status") == "PENDING_APPROVAL") {
            cache.acknowledge(s.binding, id); notifyCache(); return response
        }
        val receipt = response["receipt"] as? JsonObject ?: throw OwnerSyncFailure("CLOUD_RECEIPT_UNVERIFIED")
        require(receipt.cloudText("commandId") == id && receipt.cloudText("status") == response.cloudText("status"))
        require(receipt.cloudText("transactionId").isNotBlank())
        val state = refreshLocked(s, false)
        val epoch = receipt.getValue("epoch").jsonPrimitive.long
        val revision = receipt.getValue("revision").jsonPrimitive.long
        require(state.version.epoch == epoch && state.version.revision >= revision)
        if (receipt.cloudText("status") == "COMMITTED") {
            val erased=receipt["deletedIds"] as? JsonArray ?: (receipt["outcome"] as? JsonObject)?.get("deletedIds") as? JsonArray
            for (marker in erased.orEmpty()) {
                val recordId=marker.jsonPrimitive.content
                require(cloudIdentifier.matches(recordId))
                val v=state.version
                val body=request(s,"state?limit=1&id=$recordId&activeOnly=false&atRevision=${v.revision}&atEpoch=${v.epoch}&grantRevision=${v.grantRevision}")
                require(cloudPage(body,s.binding,null,v,now()).records.isEmpty())
            }
            for (change in receipt.getValue("changes").jsonArray) {
                val after = change.jsonObject.getValue("after")
                val before = change.jsonObject["before"] as? JsonObject
                val expected = after as? JsonObject
                val recordId = (expected ?: requireNotNull(before)).cloudText("id")
                val actual = cache.record(s.binding, now(), recordId)
                if (expected == null) require(actual == null)
                else if (expected.cloudText("life") == "archived" && actual == null) {
                    val v = state.version
                    val page = request(s, "state?limit=1&id=$recordId&activeOnly=false&atRevision=${v.revision}&atEpoch=${v.epoch}&grantRevision=${v.grantRevision}")
                    val found = cloudPage(page, s.binding, null, v, now()).records.singleOrNull()
                    // The independent active view proves removal. Verify the archived body wherever lifecycle permission permits.
                    if (found != null) require(found.getValue("revision").jsonPrimitive.long > expected.getValue("revision").jsonPrimitive.long || found == expected)
                } else {
                    requireNotNull(actual)
                    val observed = actual.getValue("revision").jsonPrimitive.long
                    val recorded = expected.getValue("revision").jsonPrimitive.long
                    require(observed > recorded || actual == expected) { "Cloud readback differs from the command receipt." }
                }
            }
        }
        cache.forget(id); notifyCache()
        return response
    }

    suspend fun projection(snapshot: CloudSnapshot, suffix: String): JsonObject = withContext(Dispatchers.IO) {
        lock.withLock {
            val s = current()
            val w = cache.workspace() ?: throw OwnerSyncFailure("CLOUD_NOT_SELECTED")
            if (!w.visible || w.version.grantExpiresAt <= now() || snapshot.binding != s.binding || w.version != snapshot.version)
                throw OwnerSyncFailure("CLOUD_REVIEW_STALE")
            require(primaryAssociationPath.matches(suffix) || suffix == "context" || suffix == "settings" || formProjectionPath.matches(suffix) || suffix.startsWith("sheet/") || actorProjectionPath.matches(suffix) || cloudLinkProjection.matches(suffix) || validRecordViewSuffix(suffix) || validArchiveSuffix(suffix) || validApprovalViewSuffix(suffix))
            readProjection(s, w, suffix)
        }
    }

    private suspend fun readProjection(s: CloudSession, w: CloudSnapshot, suffix: String): JsonObject {
        val result = request(s, suffix)
        if (result.getValue("epoch").jsonPrimitive.long != w.version.epoch ||
            result.getValue("revision").jsonPrimitive.long != w.version.revision) throw OwnerSyncFailure("SNAPSHOT_CHANGED")
        val check = request(s, "capabilities")
        validateGrant(s,check)
        if(check.getValue("revision").jsonPrimitive.long!=w.version.revision)throw OwnerSyncFailure("SNAPSHOT_CHANGED")
        if (current().binding != w.binding || w.version.grantExpiresAt <= now()) throw OwnerSyncFailure("CLOUD_GRANT_UNVERIFIED")
        return result
    }

    /** Immutable, read-only actor views. Commands always use their own online revision checks. */
    suspend fun displayProjection(snapshot: CloudSnapshot, route: String, cachedOnly: Boolean): JsonObject? = withContext(Dispatchers.IO) {
        val path = route.substringBefore('?').split('/')
        require(path.size == 2 && path.first() in setOf("sheet","actions","spellbook") &&
            validCloudDevicePath("/v3/continuities/${snapshot.binding.continuity}/$route"))
        fun cached(w: CloudSnapshot): JsonObject? {
            val actor = cache.record(w.binding, now(), path.last())
            if (actor?.cloudText("kind") != "actor" || actor.cloudText("life") != "active")
                throw OwnerSyncFailure("CLOUD_GRANT_DENIED")
            return cache.projection(route)
        }
        val previous = localRead(snapshot,::cached)
        if (previous?.get("revision")?.jsonPrimitive?.long == snapshot.version.revision) return@withContext previous
        if (cachedOnly) return@withContext previous?.takeIf { path.first() == "sheet" }
        lock.withLock {
            val s = current()
            val w = cache.workspace() ?: throw OwnerSyncFailure("CLOUD_NOT_SELECTED")
            if (!w.visible || w.binding != s.binding || w.binding != snapshot.binding || w.version != snapshot.version ||
                w.version.grantExpiresAt <= now()) throw OwnerSyncFailure("CLOUD_REVIEW_STALE")
            val existing = cached(w)
            if (existing?.get("revision")?.jsonPrimitive?.long == w.version.revision) return@withLock existing
            val body = try { readProjection(s,w,route) } catch (e: OwnerSyncFailure) {
                if (e.code in setOf("CLOUD_GRANT_DENIED","CLOUD_ACTOR_DENIED","AUTHENTICATION_REQUIRED"))
                    cache.forgetProjection(route)
                throw e
            }
            require(body.getValue("grantRevision").jsonPrimitive.long == w.version.grantRevision)
            if (path.first() == "sheet") validateDisplaySheet(body.getValue("sheet").jsonObject, path.last())
            else {
                require(body.cloudText("actorId") == path.last() && body["rows"] is JsonArray && "nextAfter" in body)
                val next = body.getValue("nextAfter")
                require(next == JsonNull || cloudIdentifier.matches(next.jsonPrimitive.content))
                body.getValue("rows").jsonArray.forEach { require(it is JsonObject) }
                if (path.first() == "spellbook") require(body["slots"] is JsonArray)
            }
            cache.saveProjection(w,route,body,now())
            body
        }
    }

    suspend fun cachedImage(id:String):ByteArray? = withContext(Dispatchers.IO) {
        lock.withLock { cache.image(current().binding,id,now()) }
    }

    suspend fun image(snapshot: CloudSnapshot, target: String, kind: String, uploadId: String? = null, bytes: ByteArray? = null): ByteArray =
        withContext(Dispatchers.IO) { lock.withLock {
            val s=current()
            val w=cache.workspace() ?: throw OwnerSyncFailure("CLOUD_NOT_SELECTED")
            if (!w.visible || w.binding!=snapshot.binding || w.version!=snapshot.version || w.version.grantExpiresAt<=now())
                throw OwnerSyncFailure("CLOUD_REVIEW_STALE")
            checkRateLimit(s)
            val result=try { mediaTransport(s,target,kind,uploadId,bytes) } catch(err:OwnerSyncFailure) {
                if(err.code=="CLOUD_RATE_LIMITED")throw rateFailure(s,err.retryAfterSeconds)
                if(err.code=="MEDIA_HTTP_401")conceal()
                if(err.code in setOf("MEDIA_HTTP_403","MEDIA_HTTP_404")) {
                    if(uploadId==null)cache.evictImage(w,target)
                    validateGrant(s,request(s,"capabilities"))
                }
                throw err
            }
            val read=request(s,"capabilities")
            validateGrant(s,read)
            if(read.getValue("epoch").jsonPrimitive.long!=w.version.epoch || read.getValue("revision").jsonPrimitive.long!=w.version.revision)
                throw OwnerSyncFailure("SNAPSHOT_CHANGED")
            if(uploadId==null)cache.saveImage(w,target,result)
            result
        } }

    suspend fun capabilities(): JsonObject = withContext(Dispatchers.IO) { lock.withLock { request(current(), "capabilities") } }

    companion object {
        @Volatile private var instance: CloudCampaignClient? = null
        fun open(context: Context): CloudCampaignClient = instance ?: synchronized(this) {
            instance ?: run {
                val app = context.applicationContext
                val enrollment = CampaignConnectionDb.open(app).connection()
                val vault = OwnerSyncCredentialVault(app)
                CloudCampaignClient(CloudSnapshotCache(app), {
                    val local = enrollment.settings()
                    if (local == null || local.revokePending || local.deviceId.isBlank()) null
                    else vault.credential(local.origin, local.campaignId)?.takeIf { it.credentialId == local.deviceId }
                        ?.let { CloudSession(it, vault.serviceAccess(local.origin, local.campaignId)) }
                }, OwnerConnectionHttpsTransport()).also { instance = it }
            }
        }

        fun fencesLegacy(context: Context, continuity: String): Boolean =
            continuity.isNotBlank() && open(context).cache.fenced(continuity)
    }
}
