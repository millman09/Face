package com.example.carswitch

import org.json.JSONArray
import org.json.JSONObject

/**
 * One car profile.
 *
 * @property btAddress MAC address of the car's Bluetooth head unit / audio device.
 *   This is what lets the app recognise which car just connected.
 * @property checklist The Android Auto settings you want for this car, one item per line.
 *   The app can't change Android Auto itself, so this is your reminder list.
 */
data class Car(
    val id: String,
    val name: String,
    val btAddress: String,
    val btName: String,
    val checklist: List<String>,
    val notes: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("btAddress", btAddress)
        .put("btName", btName)
        .put("checklist", JSONArray(checklist))
        .put("notes", notes)

    companion object {
        fun fromJson(json: JSONObject): Car {
            val list = json.optJSONArray("checklist") ?: JSONArray()
            return Car(
                id = json.getString("id"),
                name = json.getString("name"),
                btAddress = json.getString("btAddress"),
                btName = json.optString("btName"),
                checklist = List(list.length()) { list.getString(it) },
                notes = json.optString("notes"),
            )
        }
    }
}
