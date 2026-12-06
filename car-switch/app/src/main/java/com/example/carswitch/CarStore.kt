package com.example.carswitch

import android.content.Context
import org.json.JSONArray
import java.util.UUID

/** Saves car profiles and the active car in private SharedPreferences. */
class CarStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("car_switch", Context.MODE_PRIVATE)

    fun loadCars(): List<Car> {
        val raw = prefs.getString(KEY_CARS, null) ?: return emptyList()
        val array = JSONArray(raw)
        return List(array.length()) { Car.fromJson(array.getJSONObject(it)) }
    }

    fun saveCars(cars: List<Car>) {
        prefs.edit().putString(KEY_CARS, JSONArray(cars.map { it.toJson() }).toString()).apply()
    }

    fun upsert(car: Car) {
        val current = loadCars()
        val updated = if (current.any { it.id == car.id }) {
            current.map { if (it.id == car.id) car else it }
        } else {
            current + car
        }
        saveCars(updated)
    }

    fun delete(carId: String) {
        saveCars(loadCars().filterNot { it.id == carId })
        if (activeCarId == carId) activeCarId = null
    }

    var activeCarId: String?
        get() = prefs.getString(KEY_ACTIVE, null)
        set(value) {
            prefs.edit().putString(KEY_ACTIVE, value).apply()
        }

    fun newId(): String = UUID.randomUUID().toString()

    private companion object {
        const val KEY_CARS = "cars"
        const val KEY_ACTIVE = "active_car_id"
    }
}
