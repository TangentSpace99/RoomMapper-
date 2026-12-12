package com.roommapper.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class OpeningKind { DOOR, WINDOW, OPENING }

/** Categories mirror Apple RoomPlan's CapturedRoom.Object.Category (plus [OTHER]). */
enum class Category(val label: String) {
    STORAGE("Storage"), REFRIGERATOR("Refrigerator"), STOVE("Stove"), BED("Bed"), SINK("Sink"),
    WASHER_DRYER("Washer/Dryer"), TOILET("Toilet"), BATHTUB("Bathtub"), OVEN("Oven"),
    DISHWASHER("Dishwasher"), TABLE("Table"), SOFA("Sofa"), CHAIR("Chair"), FIREPLACE("Fireplace"),
    TELEVISION("Television"), STAIRS("Stairs"), OTHER("Object")
}

enum class Confidence { LOW, MEDIUM, HIGH }

/** Opening in a wall in wall-local coordinates: u along the wall from [Wall.start], v height above the floor. */
@Serializable
data class Opening(
    val id: String,
    val kind: OpeningKind,
    val u0: Double, val u1: Double,
    val v0: Double, val v1: Double,
    val confidence: Confidence = Confidence.MEDIUM,
) {
    val width get() = u1 - u0
    val height get() = v1 - v0
}

/** Wall directed so that the room interior is on its left side (when the room outline is closed). */
@Serializable
data class Wall(
    val id: String,
    val start: Vec2, val end: Vec2,
    val height: Double,
    val thickness: Double = 0.1,
    val openings: List<Opening> = emptyList(),
    val confidence: Confidence = Confidence.MEDIUM,
    /** Fraction [0,1] of the wall surface that has been observed. */
    val coverage: Double = 0.0,
) {
    val length get() = start.dist(end)
    val dir get() = (end - start).norm()
    /** Unit normal pointing into the room. */
    val normal get() = dir.perp()
    fun at(u: Double) = start + dir * u
}

@Serializable
data class RoomObject(
    val id: String,
    val category: Category,
    /** Box center in world coordinates (meters). */
    val center: Vec3,
    /** Extents: x = along yaw direction, y = height, z = across. */
    val width: Double, val height: Double, val depth: Double,
    /** Rotation about +Y in the (x,z) plane (radians): local x axis = (cos yaw, sin yaw). */
    val yaw: Double,
    val confidence: Confidence = Confidence.MEDIUM,
)

@Serializable
data class CapturedRoom(
    val id: String,
    val name: String = "Room",
    val floorY: Double,
    val ceilingY: Double,
    val walls: List<Wall>,
    val objects: List<RoomObject>,
    /** Floor outline (CCW). Empty when the outline could not be closed. */
    val floorPolygon: List<Vec2> = emptyList(),
    val closed: Boolean = false,
    val createdAt: Long = 0L,
) {
    val height get() = ceilingY - floorY
    val floorArea get() = if (floorPolygon.size >= 3) kotlin.math.abs(Geom.polygonArea(floorPolygon)) else 0.0
    val doors get() = walls.flatMap { w -> w.openings.filter { it.kind == OpeningKind.DOOR } }
    val windows get() = walls.flatMap { w -> w.openings.filter { it.kind == OpeningKind.WINDOW } }

    fun toJson(): String = JSON.encodeToString(this)
    companion object {
        val JSON = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
        fun fromJson(s: String): CapturedRoom = JSON.decodeFromString(s)
    }
}

/** Several rooms in one shared world frame (one continuous ARCore session). */
@Serializable
data class CapturedStructure(val id: String, val name: String, val rooms: List<CapturedRoom>) {
    fun toJson(): String = CapturedRoom.JSON.encodeToString(this)
    companion object { fun fromJson(s: String): CapturedStructure = CapturedRoom.JSON.decodeFromString(s) }
}

/** Live scanning hints, equivalent to RoomCaptureSession.Instruction. */
enum class Instruction(val text: String) {
    NORMAL(""), MOVE_CLOSER("Move closer to the wall"), MOVE_AWAY("Move away from the wall"),
    SLOW_DOWN("Slow down"), TURN_ON_LIGHT("More light needed"), LOW_TEXTURE("Point at textured surfaces"),
    MOVE_SIDEWAYS("Step or sway sideways: depth needs motion"), SCAN_CEILING("Tilt up to scan the ceiling"), SCAN_FLOOR("Tilt down to scan the floor"),
}
