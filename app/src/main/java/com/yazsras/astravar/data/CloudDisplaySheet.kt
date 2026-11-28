package com.yazsras.astravar.data

import kotlinx.serialization.json.*

/** Missing fields and explicit unknown values have different meanings in the sheet protocol. */
internal fun validateDisplaySheet(sheet: JsonObject, actor: String) {
    require(sheet.cloudText("actorId") == actor)
    fun number(obj: JsonObject, key: String) {
        val v = obj.getValue(key)
        require(v == JsonNull || v is JsonPrimitive && !v.isString && v.longOrNull != null)
    }
    listOf("currentHp", "maxHp", "temporaryHp").forEach { number(sheet,it) }
    listOf("ac","initiative","hpMaximum").forEach { number(sheet.getValue(it).jsonObject,"value") }
    for (ability in listOf("STR","DEX","CON","INT","WIS","CHA")) {
        val score = sheet.getValue("abilities").jsonObject.getValue(ability).jsonObject
        number(score,"effective"); number(score,"modifier")
        for (kind in listOf("saves","checks")) number(sheet.getValue(kind).jsonObject.getValue(ability).jsonObject,"value")
    }
    val skills = sheet.getValue("skills").jsonObject
    val standard = "acrobatics animal_handling arcana athletics deception history insight intimidation investigation medicine nature perception performance persuasion religion sleight_of_hand stealth survival".split(" ")
    require(skills.keys.containsAll(standard) && sheet.getValue("passives").jsonObject.keys == skills.keys &&
        sheet.getValue("skillDefinitions").jsonObject.keys == skills.keys)
    for (key in skills.keys) {
        number(skills.getValue(key).jsonObject,"value")
        number(sheet.getValue("passives").jsonObject.getValue(key).jsonObject,"value")
    }
    for (key in listOf("activeEffects","suppressedEffects","optionalChargedEffects")) require(sheet[key] is JsonArray)
    require(sheet.getValue("maxHp") == sheet.getValue("hpMaximum").jsonObject.getValue("value"))
}
