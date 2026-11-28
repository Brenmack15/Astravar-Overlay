package com.yazsras.astravar.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudProjectionSyncTest {
    private val origin = "https://fixture.example"
    private val binding = CloudBinding(origin,"test-campaign","device:fixture")
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actor = "test-actor"
    private val route = "sheet/$actor"
    private var now = 1000L
    private var revision = 0L
    private var grant = 1L
    private var epoch = 2L
    private var gatewayDenied = false
    private var denied = false
    private var brokenSheet = false
    private var offline = false
    private var sheetReads = 0
    private var stateReads = 0
    private var latch: CompletableDeferred<Unit>? = null
    private val entered = CompletableDeferred<Unit>()
    private val credential = OwnerSyncCredential("fixture",binding.continuity,origin,60000,"a".repeat(44))

    private fun sheet() = buildJsonObject {
        put("actorId",actor); put("currentHp",30); put("maxHp",30); put("temporaryHp",0)
        for (key in listOf("hpMaximum","ac","initiative")) putJsonObject(key) { put("value",if(key=="hpMaximum")30 else 2) }
        for (key in listOf("abilities","checks","saves")) putJsonObject(key) {
            for (stat in listOf("STR","DEX","CON","INT","WIS","CHA")) putJsonObject(stat) {
                put("effective",14);put("modifier",2);put("value",2)
            }
        }
        for (key in listOf("skills","passives","skillDefinitions")) putJsonObject(key) {
            for (skill in "acrobatics animal_handling arcana athletics deception history insight intimidation investigation medicine nature perception performance persuasion religion sleight_of_hand stealth survival".split(" "))
                putJsonObject(skill) { put("value",2) }
        }
        for (key in listOf("activeEffects","suppressedEffects","optionalChargedEffects")) putJsonArray(key) {}
    }
    private fun response(path:String) = buildJsonObject {
        put("authority","cloud");put("continuityId",binding.continuity);put("subject",binding.subject)
        put("epoch",epoch);put("revision",revision);put("grantRevision",grant);put("grantExpiresAt",50000)
        when {
            path.contains("/state?") -> {
                putJsonArray("records") { add(buildJsonObject {
                    put("id",actor);put("kind","actor");put("actorId",actor);put("title","Fixture");put("life","active")
                    put("revision",1);putJsonObject("data"){put("currentHp",30);put("maxHp",24)}
                }) };put("nextAfter",JsonNull)
            }
            path.endsWith(route) -> {
                sheetReads++
                val data=sheet()
                put("sheet",if(brokenSheet)JsonObject(data-"saves") else data)
            }
        }
    }
    private fun client(db:CloudSnapshotCache) = CloudCampaignClient(db,{CloudSession(credential,null)},
        OwnerConnectionTransport { _,path,_,_,_ ->
            if(path.contains("/state?")) { stateReads++;latch?.let{entered.complete(Unit);it.await()} }
            if(gatewayDenied) throw OwnerSyncFailure("SERVICE_AUTHORIZATION_REQUIRED")
            if(offline) throw OwnerSyncFailure("NETWORK_TIMEOUT")
            if(denied) OwnerSyncResponse(403,buildJsonObject {putJsonObject("error"){put("code","CLOUD_DEVICE_GRANT_REVOKED")}})
            else OwnerSyncResponse(200,response(path))
        },{now})

    @Test fun completeViewSurvivesPollingOfflineRestartAndPartialReplacement():Unit=runBlocking {
        val name="projection-${UUID.randomUUID()}.db"
        var db=CloudSnapshotCache(context,name)
        try {
            var c=client(db)
            val start=c.refresh(true)
            val original=c.displayProjection(start,route,false)
            assertNotNull(original)
            repeat(4){c.displayProjection(c.refresh(),route,false)}
            assertEquals(1,sheetReads)
            db.close();db=CloudSnapshotCache(context,name);c=client(db)
            offline=true
            val saved=requireNotNull(c.workspace())
            assertEquals(original,c.displayProjection(saved,route,true))
            assertTrue(runCatching {c.refresh()}.isFailure)
            assertEquals(original,c.displayProjection(saved,route,true))
            offline=false;revision++;brokenSheet=true
            val next=c.refresh()
            assertEquals(original,c.displayProjection(next,route,true))
            assertTrue(runCatching {c.displayProjection(next,route,false)}.isFailure)
            assertEquals(original,c.displayProjection(next,route,true))
            brokenSheet=false
            assertEquals(revision,c.displayProjection(next,route,false)!!.getValue("revision").jsonPrimitive.long)
            assertTrue(runCatching {c.displayProjection(saved,route,false)}.isFailure)
            assertTrue(runCatching {c.displayProjection(next,"sheet/other",true)}.isFailure)
            epoch++;val changed=c.refresh()
            assertNull(c.displayProjection(changed,route,true))
            c.displayProjection(changed,route,false)
            grant++;val narrowed=c.refresh()
            assertNull(c.displayProjection(narrowed,route,true))
            c.displayProjection(narrowed,route,false);now=50001
            assertFalse(requireNotNull(c.workspace()).visible)
            assertTrue(runCatching {c.displayProjection(narrowed,route,true)}.isFailure)
        } finally {db.close();context.deleteDatabase(name)}
    }

    @Test fun simultaneousRefreshesSharePublicationAndObservedRevocationConcealsSheet():Unit=runBlocking {
        val db=CloudSnapshotCache(context,null)
        try {
            val c=client(db);val initial=c.refresh(true);c.displayProjection(initial,route,false)
            val barrier=CompletableDeferred<Unit>();latch=barrier
            val first=async{c.refresh()};entered.await()
            val second=async(start=kotlinx.coroutines.CoroutineStart.UNDISPATCHED){c.refresh()}
            barrier.complete(Unit);assertEquals(first.await().version,second.await().version)
            assertEquals(2,stateReads)
            denied=true
            assertTrue(runCatching{c.refresh()}.isFailure)
            assertNull(db.projection(route));assertFalse(requireNotNull(c.workspace()).visible)
            denied=false
            val authorized=c.refresh();c.displayProjection(authorized,route,false)
            gatewayDenied=true
            assertTrue(runCatching{c.refresh()}.isFailure)
            assertNull(db.projection(route));assertFalse(requireNotNull(c.workspace()).visible)
        } finally {db.close()}
    }
}
