package com.andrerinas.openheadunit.contract

import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.view.KeyEvent

/**
 * @author algavris
 * *
 * @date 30/05/2016.
 */

object HeadUnit {
    const val packageName = "com.andrerinas.headunitrevived"
}

class ConnectedIntent: Intent(action) {
    companion object {
        const val action = "${HeadUnit.packageName}.ACTION_CONNECTED"
    }
}

class DisconnectIntent(isClean: Boolean = false) : Intent(action) {
    init {
        setPackage(HeadUnit.packageName)
        putExtra(EXTRA_CLEAN, isClean)
    }

    companion object {
        const val action = "${HeadUnit.packageName}.ACTION_DISCONNECT"
        const val EXTRA_CLEAN = "is_clean"
    }
}

class KeyIntent(event: KeyEvent): Intent(action) {
    init {
        putExtra(extraEvent, event)
    }

    companion object {
        const val extraEvent = "event"
        const val action = "${HeadUnit.packageName}.ACTION_KEYPRESS"
    }
}

class MediaKeyIntent(event: KeyEvent): Intent(action) {
    init {
        putExtra(KeyIntent.extraEvent, event)
    }

    companion object {
        const val action = "${HeadUnit.packageName}.ACTION_MEDIA_KEYPRESS"
    }
}

class LocationUpdateIntent(location: Location): Intent(action) {
    init {
        putExtra(LocationManager.KEY_LOCATION_CHANGED, location)
    }

    companion object {
        const val action = "${HeadUnit.packageName}.LOCATION_UPDATE"

        fun extractLocation(intent: Intent): Location {
            return intent.getParcelableExtra(LocationManager.KEY_LOCATION_CHANGED)!!
        }
    }
}

class ProjectionActivityRequest: Intent(action) {
    companion object {
        const val action = "${HeadUnit.packageName}.ACTION_REQUEST_PROJECTION"
    }
}

/**
 * Broadcast sent when Open Headunit receives navigation updates from Android Auto
 * (from any nav app: Google Maps, Yandex Maps, etc.). Do not setPackage() — implicit broadcast
 * so any app can receive by registering for [action] with RECEIVER_EXPORTED.
 *
 * Other apps: registerReceiver(receiver, IntentFilter(NavigationUpdateIntent.action), RECEIVER_EXPORTED)
 * No special permission required.
 *
 * @param nextEventType **Deprecated (legacy):** wire values for AA `NextTurnDetail.NextEvent` (see [EXTRA_NEXT_EVENT_TYPE]).
 *   Mapped from instrument-cluster `NavigationManeuver` when the old message is absent; scheduled for removal — migrate
 *   consumers to instrument-cluster maneuver types.
 * @param turnSide **Deprecated (legacy):** wire values for AA `NextTurnDetail.Side` 1/2/3 (see [EXTRA_TURN_SIDE]).
 *   Scheduled for removal together with [nextEventType].
 * @param totalDistanceMeters Remaining distance to destination along the route (meters), [EXTRA_TOTAL_DISTANCE_METERS], or null.
 * @param totalTimeSeconds Remaining time to destination (seconds), [EXTRA_TOTAL_TIME_SECONDS], or null.
 * @param estimatedArrival ETA string from the nav app (`estimated_time_at_arrival`), [EXTRA_ESTIMATED_ARRIVAL], or null.
 * @param arrivalBatteryPercent Battery % at that same destination as MG4Link estimates it, [EXTRA_ARRIVAL_BATTERY_PERCENT], or null.
 * @param routeStops The stops Google Maps plans to the destination, as JSON, [EXTRA_ROUTE_STOPS], or null.
 * @param batteryScale The scale of [arrivalBatteryPercent] and of the stops' percentages, [EXTRA_BATTERY_SCALE].
 */
class NavigationUpdateIntent(
    distanceMeters: Int?,
    timeSeconds: Int?,
    road: String,
    nextEventType: Int,
    actionText: String,
    turnSide: Int? = null,
    turnNumber: Int? = null,
    turnAngle: Int? = null,
    totalDistanceMeters: Int? = null,
    totalTimeSeconds: Long? = null,
    estimatedArrival: String? = null,
    roundaboutDirection: Int = ROUNDABOUT_UNKNOWN,
    arrivalBatteryPercent: Int? = null,
    routeStops: String? = null,
    batteryScale: String = BATTERY_SCALE_CAR,
) : Intent(action) {
    init {
        putExtra(EXTRA_DISTANCE_METERS, distanceMeters?.takeIf { it >= 0 } ?: -1)
        putExtra(EXTRA_TIME_SECONDS, timeSeconds?.takeIf { it >= 0 } ?: -1)
        putExtra(EXTRA_ROAD, road.ifBlank { "" })
        putExtra(EXTRA_NEXT_EVENT_TYPE, nextEventType.coerceIn(0, 31))
        putExtra(EXTRA_ACTION_TEXT, actionText.ifBlank { "" })
        putExtra(EXTRA_TURN_SIDE, turnSide?.coerceIn(1, 3) ?: TURN_SIDE_UNSPECIFIED)
        putExtra(EXTRA_TURN_NUMBER, turnNumber?.takeIf { it >= 0 } ?: -1)
        putExtra(EXTRA_TURN_ANGLE, turnAngle?.takeIf { it >= 0 } ?: -1)
        putExtra(EXTRA_TOTAL_DISTANCE_METERS, totalDistanceMeters?.takeIf { it >= 0 } ?: -1)
        putExtra(EXTRA_TOTAL_TIME_SECONDS, totalTimeSeconds?.takeIf { it >= 0 } ?: -1L)
        putExtra(EXTRA_ESTIMATED_ARRIVAL, estimatedArrival?.ifBlank { null } ?: "")
        putExtra(EXTRA_ROUNDABOUT_DIRECTION, roundaboutDirection)
        putExtra(EXTRA_ARRIVAL_BATTERY_PERCENT, arrivalBatteryPercent?.takeIf { it in 0..100 } ?: -1)
        putExtra(EXTRA_ROUTE_STOPS, routeStops ?: "")
        putExtra(EXTRA_BATTERY_SCALE, if (batteryScale == BATTERY_SCALE_TRUE) BATTERY_SCALE_TRUE else BATTERY_SCALE_CAR)
    }

    companion object {
        const val action = "${HeadUnit.packageName}.NAVIGATION_UPDATE"

        /** Distance to the next maneuver in meters, or -1 if not set. */
        const val EXTRA_DISTANCE_METERS = "distance_meters"

        /** Time to the next maneuver in seconds, or -1 if not set. */
        const val EXTRA_TIME_SECONDS = "time_seconds"

        /** Road/street name (e.g. current street or turn target). */
        const val EXTRA_ROAD = "road"

        /**
         * Legacy extra: NextTurnDetail.NextEvent wire values (0…19).
         * Scheduled for removal together with [NavigationUpdateIntent] `nextEventType` parameter; migrate to instrument-cluster maneuver types.
         */
        const val EXTRA_NEXT_EVENT_TYPE = "next_event_type"

        /** Human-readable action string (e.g. "Turn", "Exit ramp") in the app's locale. */
        const val EXTRA_ACTION_TEXT = "action_text"

        /**
         * Legacy extra: NextTurnDetail.Side (1=LEFT, 2=RIGHT, 3=UNSPECIFIED).
         * Scheduled for removal together with [NavigationUpdateIntent] `turnSide` parameter.
         */
        const val EXTRA_TURN_SIDE = "turn_side"
        const val TURN_SIDE_LEFT = 1
        const val TURN_SIDE_RIGHT = 2
        const val TURN_SIDE_UNSPECIFIED = 3

        /** Roundabout exit/turn number if provided, otherwise -1. */
        const val EXTRA_TURN_NUMBER = "turn_number"

        /**
         * Roundabout exit angle in degrees if provided, otherwise -1: the distance travelled around
         * the roundabout from its entry, in the direction of traffic (360 = back to the entry). So
         * 90 is the exit on the right in a counter-clockwise roundabout and on the left in a
         * clockwise one: read it with [EXTRA_ROUNDABOUT_DIRECTION]. The exit number counts the same way.
         */
        const val EXTRA_TURN_ANGLE = "turn_angle"

        /**
         * Which way the next roundabout turns: [ROUNDABOUT_CLOCKWISE] (traffic on the left, e.g. UK),
         * [ROUNDABOUT_COUNTER_CLOCKWISE] (traffic on the right), or [ROUNDABOUT_UNKNOWN] (not a
         * roundabout, or not known). Draw the exit of a clockwise roundabout mirrored (#74).
         */
        const val EXTRA_ROUNDABOUT_DIRECTION = "roundabout_direction"
        const val ROUNDABOUT_UNKNOWN = 0
        const val ROUNDABOUT_CLOCKWISE = 1
        const val ROUNDABOUT_COUNTER_CLOCKWISE = 2

        /**
         * Remaining distance to destination along the route (meters), from instrument-cluster
         * `NavigationDestinationDistance`, or -1 if not set.
         */
        const val EXTRA_TOTAL_DISTANCE_METERS = "total_distance_meters"

        /**
         * Remaining time to destination along the route (seconds), `time_to_arrival_seconds`, or -1 if not set.
         */
        const val EXTRA_TOTAL_TIME_SECONDS = "total_time_seconds"

        /**
         * Estimated time at arrival as provided by the nav app (`estimated_time_at_arrival` string), or empty.
         */
        const val EXTRA_ESTIMATED_ARRIVAL = "estimated_arrival"

        /**
         * Battery % left at the destination of [EXTRA_TOTAL_DISTANCE_METERS] (the next stop), 0…100,
         * or -1 when there is no figure (no guidance, no car reading yet, demo mode). MG4Link works
         * it out with the consumption model it sends Google Maps at the trip's average speed: the
         * same figure as its extra map's drop, which can differ a little from Maps' own (#92). In the
         * scale [EXTRA_BATTERY_SCALE] gives.
         */
        const val EXTRA_ARRIVAL_BATTERY_PERCENT = "arrival_battery_percent"

        /**
         * The stops Google Maps plans from here to the destination, from its battery forecast (sent
         * about once a minute while guiding), as a JSON object, or empty when there is none fresh:
         * `{"v":1,"stops":[…]}`, in order, the destination last. Each stop has
         * `leg_meters` and `leg_seconds` (from the stop before, or from here for the first; seconds
         * may be absent), `arrival_percent` (battery on arrival, may be absent), `destination`
         * (true for the last), `name` and `address` (Maps' two lines for the stop, may be absent), and for a charge Maps
         * plans, `charge`: `departure_percent` (battery to leave with), `charge_seconds` and
         * `max_power_kw` (each may be absent). Percentages are 0…100 of the battery's capacity, in the
         * scale [EXTRA_BATTERY_SCALE] gives.
         */
        const val EXTRA_ROUTE_STOPS = "route_stops"

        /**
         * The scale of [EXTRA_ARRIVAL_BATTERY_PERCENT] and of the percentages in [EXTRA_ROUTE_STOPS]:
         * [BATTERY_SCALE_TRUE] while MG4Link applies MG4Dash's True SOC (the share of the energy
         * really left, from the table MG4Dash publishes), else [BATTERY_SCALE_CAR], the car's own %.
         * A broadcast without it, from an older MG4Link, is in the car's %.
         */
        const val EXTRA_BATTERY_SCALE = "battery_scale"
        const val BATTERY_SCALE_CAR = "car"
        const val BATTERY_SCALE_TRUE = "true"

        /**
         * Signature-level permission required to receive or send [NavigationUpdateIntent] broadcasts.
         * Senders must call sendBroadcast(intent, BROADCAST_PERMISSION).
         * Receivers must request this permission using <uses-permission> and should enforce it in their manifest declaration.
         */
        const val BROADCAST_PERMISSION = "${HeadUnit.packageName}.permission.NAVIGATION_UPDATE"
    }
}