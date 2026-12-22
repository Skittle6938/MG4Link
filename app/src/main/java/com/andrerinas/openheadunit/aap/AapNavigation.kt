package com.andrerinas.openheadunit.aap

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings

/**
 * Handles navigation messages from the ID_NAV channel from any Android Auto-enabled app
 * (Google Maps, Yandex Maps, etc.), for the instrument cluster and the apps that follow the guidance.
 */
class AapNavigation(
    private val context: Context,
    private val settings: Settings,
    /** Whether this session still runs. */
    private val alive: () -> Boolean = { true },
) {
    init {
        com.andrerinas.openheadunit.hud.SaicNavigationOutputs.start(context)
    }

    private val helper = AapNavigationHelper(context)
    private val snapshot = AapNavigationHelper.NavigationSnapshot()
    private val debounceHandler = Handler(Looper.getMainLooper())
    private var isBroadcastScheduled = false
    private var pendingNavEventType = NAV_EVENT_TYPE_TURN

    private val debouncedBroadcastEmitter = Runnable {
        isBroadcastScheduled = false
        send(pendingNavEventType)
    }

    private val arrivalRefresh: ArrivalFigureRefresh = ArrivalFigureRefresh(
        guiding = { alive() && com.andrerinas.openheadunit.hud.ArrivalBattery.remaining() != null },
        percent = { com.andrerinas.openheadunit.hud.ArrivalBattery.percent() },
        send = { send(NAV_EVENT_TYPE_CURRENT_POSITION) },
        following = {
            (alive() && followsRoute(snapshot) && hasGuidance(snapshot)).also {
                if (it) com.andrerinas.openheadunit.hud.ArrivalBattery.stillCurrent()
            }
        },
    )

    private fun send(navEventType: Int) =
        arrivalRefresh.onSent(helper.sendFullNavigationBroadcast(snapshot, navEventType))

    private val lastLogged = HashMap<String, String>()

    /** Logs a navigation line at info level, only when it differs from the last one of its kind (the phone repeats them). */
    private fun logOnChange(kind: String, text: String) {
        if (lastLogged[kind] == text) return
        lastLogged[kind] = text
        AppLog.i("NavDiag $kind: $text")
    }

    private val fragments = NavFragments()

    /**
     * A message of this channel cut in fragments: kept until its last piece, then processed whole.
     * Every piece is taken here, so a continuation never reaches the control path by the chance of
     * its first two bytes. True when the piece was taken.
     */
    fun processFragment(message: AapMessage): Boolean {
        if (message.channel != Channel.ID_NAV) return false
        val flags = message.flags.toInt() and 0xFF
        if (!fragments.isFragment(flags)) return false
        val first = flags and NavFragments.FIRST != 0
        val (type, payload) = fragments.onFragment(flags, message.type, message.data,
            if (first) message.dataOffset else 0, message.size) ?: return true
        if (AppLog.LOG_DEBUG) AppLog.d("Nav: 0x${type.toString(16)} put back together, ${payload.size} bytes")
        process(whole(type, payload))
        return true
    }

    fun process(message: AapMessage): Boolean {
        if (message.channel != Channel.ID_NAV) return false

        return when (message.type) {
            NavigationStatus.MsgType.INSTRUMENT_CLUSTER_START_VALUE -> {
                if (AppLog.LOG_DEBUG) AppLog.d("Nav: Instrument cluster start")
                NavFieldProbe.reset()
                clearAccumulatedData()
                // Maps' forecast is the route's: it is kept through a reroute, not a new guidance.
                com.andrerinas.openheadunit.vehicle.MapsEnergyForecast.clear()
                scheduleDebouncedBroadcast(NAV_EVENT_TYPE_START)
                true
            }
            NavigationStatus.MsgType.INSTRUMENT_CLUSTER_STOP_VALUE -> {
                if (AppLog.LOG_DEBUG) AppLog.d("Nav: Instrument cluster stop")
                clearAccumulatedData()
                com.andrerinas.openheadunit.vehicle.MapsEnergyForecast.clear()
                scheduleDebouncedBroadcast(NAV_EVENT_TYPE_STOP)
                true
            }
            NavigationStatus.MsgType.INSTRUMENT_CLUSTER_NAVIGATION_STATUS_VALUE -> {
                try {
                    val status = message.parse(NavigationStatus.NavigationClusterStatus.newBuilder()).build()
                    NavFieldProbe.check("status", status, helper.nowElapsedRealtimeMs())
                    if (AppLog.LOG_DEBUG) AppLog.d("Nav: Navigation status=${status.status}")
                    updateClusterStatus(status)
                    scheduleDebouncedBroadcast(NAV_EVENT_TYPE_STATUS)
                    true
                } catch (e: Exception) {
                    AppLog.e("Nav: failed to parse NavigationClusterStatus", e)
                    true
                }
            }
            NavigationStatus.MsgType.NEXTTURNDETAILS_VALUE -> {
                try {
                    val detail = message.parse(NavigationStatus.NextTurnDetail.newBuilder()).buildPartial()
                    NavFieldProbe.check("nextTurn", detail, helper.nowElapsedRealtimeMs())
                    logOnChange(
                        "legacy",
                        "nextTurn=${if (detail.hasNextTurn()) detail.nextTurn.name else "-"} " +
                            "side=${if (detail.hasSide()) detail.side.name else "-"} " +
                            "turnNumber=${if (detail.hasTurnNumber()) detail.turnNumber else "-"} " +
                            "turnAngle=${if (detail.hasTurnAngle()) detail.turnAngle else "-"} " +
                            "imageBytes=${if (detail.hasImage()) detail.image.size() else 0}"
                    )
                    snapshot.nextTurnDetail = AapNavigationHelper.TimedMessage(detail, helper.nowElapsedRealtimeMs())
                    val road = detail.road.takeIf { it.isNotBlank() }
                    road?.let {
                        snapshot.currentStreet = AapNavigationHelper.TimedMessage(it, helper.nowElapsedRealtimeMs())
                    }
                    if (AppLog.LOG_DEBUG) {
                        AppLog.d(
                            "Nav: NextTurnDetail " +
                                    "hasNextTurn=${detail.hasNextTurn()} nextTurn=${detail.nextTurn}"
                        )
                    }
                    scheduleDebouncedBroadcast(NAV_EVENT_TYPE_TURN)
                    true
                } catch (e: Exception) {
                    AppLog.e("Nav: failed to parse NextTurnDetail", e)
                    true
                }
            }
            NavigationStatus.MsgType.NEXTTURNDISTANCEANDTIME_VALUE -> {
                try {
                    val event = message.parse(NavigationStatus.NextTurnDistanceEvent.newBuilder()).buildPartial()
                    NavFieldProbe.check("nextTurnDistance", event, helper.nowElapsedRealtimeMs())
                    snapshot.nextTurnDistance = AapNavigationHelper.TimedMessage(event, helper.nowElapsedRealtimeMs())
                    if (AppLog.LOG_DEBUG) {
                        AppLog.d(
                            "Nav: NextTurnDistanceEvent hasDistance=${event.hasDistanceMeters()} " +
                                    "distance=${event.distanceMeters} hasTime=${event.hasTimeToTurnSeconds()} " +
                                    "time=${event.timeToTurnSeconds}"
                        )
                    }
                    scheduleDebouncedBroadcast(NAV_EVENT_TYPE_TURN)
                    true
                } catch (e: Exception) {
                    AppLog.e("Nav: failed to parse NextTurnDistanceEvent", e)
                    true
                }
            }
            NavigationStatus.MsgType.INSTRUMENT_CLUSTER_NAVIGATION_STATE_VALUE -> {
                try {
                    val state = message.parse(NavigationStatus.NavigationState.newBuilder()).build()
                    NavFieldProbe.check("state", state, helper.nowElapsedRealtimeMs())
                    val maneuver = state.stepsList.firstOrNull()?.takeIf { it.hasManeuver() }?.maneuver
                    logOnChange(
                        "state",
                        "steps=${state.stepsCount} type=${if (maneuver?.hasType() == true) maneuver.type.name else "-"} " +
                            "exitNumber=${if (maneuver?.hasRoundaboutExitNumber() == true) maneuver.roundaboutExitNumber else "-"} " +
                            "exitAngle=${if (maneuver?.hasRoundaboutExitAngle() == true) maneuver.roundaboutExitAngle else "-"}"
                    )
                    // How many stops the phone names, never where: log files are posted on GitHub.
                    logOnChange("destinations", "${state.destinationsCount}")
                    CarIntentProbe.onNavigationState(state.destinationsList.map { it.address })
                    snapshot.navigationState = AapNavigationHelper.TimedMessage(state, helper.nowElapsedRealtimeMs())
                    val firstStepRoad = state.stepsList.firstOrNull()
                        ?.takeIf { it.hasRoad() && it.road.hasName() }
                        ?.road
                        ?.name
                        ?.takeIf { it.isNotBlank() }
                    if (!firstStepRoad.isNullOrBlank()) {
                        snapshot.currentStreet = AapNavigationHelper.TimedMessage(firstStepRoad, helper.nowElapsedRealtimeMs())
                    }
                    scheduleDebouncedBroadcast(NAV_EVENT_TYPE_STATE)
                    true
                } catch (e: Exception) {
                    AppLog.e("Nav: failed to parse NavigationState", e)
                    true
                }
            }
            NavigationStatus.MsgType.INSTRUMENT_CLUSTER_NAVIGATION_CURRENT_POSITION_VALUE -> {
                try {
                    val position = message.parse(NavigationStatus.NavigationCurrentPosition.newBuilder()).build()
                    NavFieldProbe.check("position", position, helper.nowElapsedRealtimeMs())
                    snapshot.currentPosition = AapNavigationHelper.TimedMessage(position, helper.nowElapsedRealtimeMs())
                    // The distance and time to the next stop, for MG4Link's battery at arrival (#86, #92).
                    val nextStop = position.destinationDistancesList.firstOrNull()
                    com.andrerinas.openheadunit.hud.ArrivalBattery.onRemaining(
                        nextStop?.takeIf { it.hasDistance() && it.distance.hasMeters() }?.distance?.meters,
                        nextStop?.takeIf { it.hasTimeToArrivalSeconds() }?.timeToArrivalSeconds)
                    val road = position
                        .takeIf { it.hasCurrentRoad() && it.currentRoad.hasName() }
                        ?.currentRoad
                        ?.name
                        ?.takeIf { it.isNotBlank() }
                        ?: snapshot.currentStreet?.payload
                    if (!road.isNullOrBlank()) {
                        snapshot.currentStreet = AapNavigationHelper.TimedMessage(road, helper.nowElapsedRealtimeMs())
                    }
                    scheduleDebouncedBroadcast(NAV_EVENT_TYPE_CURRENT_POSITION)
                    true
                } catch (e: Exception) {
                    AppLog.e("Nav: failed to parse NavigationCurrentPosition", e)
                    true
                }
            }
            NavigationStatus.MsgType.INSTRUMENT_CLUSTER_VEHICLE_ENERGY_FORECAST_VALUE -> {
                // Maps' own battery forecast (only above protocol 5.0): the battery at the next stop,
                // the charges it plans. Logged as figures by the energy reporter.
                // One line a minute, to the Wh: what a bench of the model fields reads (docs/ENERGY_ESTIMATE.md).
                AppLog.i("Nav: Maps forecast 0x8008 " + hexPreview(message))
                try {
                    val forecast = message.parse(NavigationStatus.VehicleEnergyForecast.newBuilder()).buildPartial()
                    com.andrerinas.openheadunit.vehicle.MapsEnergyForecast.onMessage(forecast, helper.nowElapsedRealtimeMs())
                    scheduleDebouncedBroadcast(NAV_EVENT_TYPE_CURRENT_POSITION)
                } catch (e: Exception) {
                    AppLog.e("Nav: failed to parse the energy forecast: " + hexPreview(message), e)
                }
                true
            }
            else -> {
                if (AppLog.LOG_DEBUG) AppLog.d("Nav: passthrough type ${message.type}")
                // Kinds only sent to head units that ask for a newer protocol version: the 0x8009
                // route holds positions, so only the kind and the size are logged, never the content.
                AppLog.i("Nav: unknown message 0x${message.type.toString(16)} size ${(message.size - message.dataOffset).coerceAtLeast(0)}")
                // A message kind this app does not know at all (#86): all its fields are unknown ones.
                runCatching { message.parse(com.google.protobuf.Empty.newBuilder()).buildPartial() }.getOrNull()?.let {
                    NavFieldProbe.check("type ${message.type}", it, helper.nowElapsedRealtimeMs())
                }
                false
            }
        }
    }

    private fun clearAccumulatedData() {
        com.andrerinas.openheadunit.hud.ArrivalBattery.onRemaining(null, null)
        snapshot.clusterStatus = null
        snapshot.nextTurnDetail = null
        snapshot.nextTurnDistance = null
        snapshot.navigationState = null
        snapshot.currentPosition = null
        snapshot.currentStreet = null
    }

    private fun clearAccumulatedDataPreservingStatus(
        status: AapNavigationHelper.TimedMessage<NavigationStatus.NavigationClusterStatus>
    ) {
        clearAccumulatedData()
        snapshot.clusterStatus = status
    }

    private fun updateClusterStatus(status: NavigationStatus.NavigationClusterStatus) {
        val now = helper.nowElapsedRealtimeMs()
        val newStatus = AapNavigationHelper.TimedMessage(status, now)
        val previous = snapshot.clusterStatus?.payload?.status
        val changed = previous != null && previous != status.status
        if (changed) {
            clearAccumulatedDataPreservingStatus(newStatus)
        } else {
            snapshot.clusterStatus = newStatus
        }
    }

    private fun updatePreheat() {
        val status = snapshot.clusterStatus?.payload?.status
        // The route state alone says a route is followed: the cluster status does not always come.
        val navigating = status == NavigationStatus.NavigationClusterStatus.NavigationStatusEnum.ACTIVE ||
            status == NavigationStatus.NavigationClusterStatus.NavigationStatusEnum.REROUTING ||
            (snapshot.navigationState?.payload?.destinationsCount ?: 0) > 0
        val nextStop = snapshot.navigationState?.payload?.destinationsList?.firstOrNull()
            ?.takeIf { it.hasAddress() }?.address
        val seconds = snapshot.currentPosition?.payload?.destinationDistancesList?.firstOrNull()
            ?.takeIf { it.hasTimeToArrivalSeconds() }?.timeToArrivalSeconds?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt()
        // Maps sends two lines per stop (name, then address) but a time for the next stop only:
        // "A6 | Aire de l'Exemple, A6, km 100 | 1 rue de l'Exemple | 75000" is a charging stop then
        // the destination.
        val lines = snapshot.navigationState?.payload?.destinationsCount ?: 0
        val stopsAhead = maxOf(snapshot.currentPosition?.payload?.destinationDistancesCount ?: 0, (lines + 1) / 2)
        // The distance to the final destination, for the start reserve sent to Maps (#14).
        val toDestination = snapshot.currentPosition?.payload?.destinationDistancesList
            ?.mapNotNull { d -> d.takeIf { it.hasDistance() && it.distance.hasMeters() }?.distance?.meters }
            ?.maxOrNull()
        if (navigating) com.andrerinas.openheadunit.vehicle.RouteLeft.update(toDestination, android.os.SystemClock.elapsedRealtime())
        else com.andrerinas.openheadunit.vehicle.RouteLeft.clear()
        com.andrerinas.openheadunit.vehicle.ChargeStopPreheater.update(context, navigating, nextStop, seconds, stopsAhead)
    }

    private fun scheduleDebouncedBroadcast(navEventType: Int) {
        updatePreheat()
        val routeGuidance = com.andrerinas.openheadunit.hud.SaicNavigationMapper.from(snapshot, settings.rightHandDrive)
        // With the extra map or the advanced guidance on the cluster, the car's own guidance showed
        // through under it (#86). The same when another app shows its own page there (#116).
        val guidance = com.andrerinas.openheadunit.hud.SaicCallPlan.forCluster(routeGuidance, mapOnCluster =
            settings.extraMapDeclared && settings.mapTarget == com.andrerinas.openheadunit.utils.Settings.MAP_TARGET_CLUSTER ||
                com.andrerinas.openheadunit.hud.ClusterGuidance.on(settings) ||
                com.andrerinas.openheadunit.hud.ClusterYield.active(com.andrerinas.openheadunit.hud.ClusterYield.Page.NAVIGATION))
        logOnChange("cluster", guidance?.let { "icon=${it.icon.name} (${it.icon.id})" } ?: "none")
        com.andrerinas.openheadunit.hud.SaicNavigationOutputs.update(guidance)
        // Guidance over: the cluster's advanced guidance goes with it.
        if (routeGuidance == null) com.andrerinas.openheadunit.hud.ClusterGuidance.clear()
        pendingNavEventType = navEventType
        if (isBroadcastScheduled) return
        isBroadcastScheduled = true
        debounceHandler.postDelayed(debouncedBroadcastEmitter, BROADCAST_DEBOUNCE_MS)
    }

    companion object {
        /**
         * Whether the phone says a route is followed: its status when it sent one (Maps sends
         * INACTIVE at the end), otherwise a route with a destination.
         */
        internal fun followsRoute(snapshot: AapNavigationHelper.NavigationSnapshot): Boolean =
            when (snapshot.clusterStatus?.payload?.status) {
                NavigationStatus.NavigationClusterStatus.NavigationStatusEnum.ACTIVE,
                NavigationStatus.NavigationClusterStatus.NavigationStatusEnum.REROUTING -> true
                null -> (snapshot.navigationState?.payload?.destinationsCount ?: 0) > 0
                else -> false
            }

        /**
         * Whether there is anything to repeat: a manoeuvre, its distance or the distance left. A
         * reroute empties them all until the new route comes, and MG4Dash reads an empty message as
         * the end of the guidance.
         */
        internal fun hasGuidance(snapshot: AapNavigationHelper.NavigationSnapshot): Boolean =
            (snapshot.navigationState?.payload?.stepsCount ?: 0) > 0 ||
                snapshot.nextTurnDetail?.payload?.hasNextTurn() == true ||
                snapshot.nextTurnDistance?.payload?.hasDistanceMeters() == true ||
                snapshot.currentPosition?.payload?.let { it.hasStepDistance() || it.destinationDistancesCount > 0 } == true

        /** The payload of a message, as hex: the start of it only for large ones. */
        internal fun hexPreview(message: AapMessage): String {
            val length = (message.size - message.dataOffset).coerceAtLeast(0)
            val shown = minOf(length, if (message.type == 0x8008) 2048 else 256)
            return "size $length: " + message.data.copyOfRange(message.dataOffset, message.dataOffset + shown)
                .joinToString("") { "%02x".format(it) } + if (shown < length) " (cut)" else ""
        }

        /** A whole message of this channel rebuilt from a type and its payload. */
        internal fun whole(type: Int, payload: ByteArray): AapMessage {
            val data = ByteArray(2 + payload.size)
            data[0] = (type shr 8).toByte()
            data[1] = (type and 0xFF).toByte()
            System.arraycopy(payload, 0, data, 2, payload.size)
            return AapMessage(Channel.ID_NAV, 0x0B.toByte(), type, 2, data.size, data)
        }
        private const val BROADCAST_DEBOUNCE_MS = 1000L
        private const val NAV_EVENT_TYPE_TURN = 0
        private const val NAV_EVENT_TYPE_START = 1
        private const val NAV_EVENT_TYPE_STOP = 2
        private const val NAV_EVENT_TYPE_STATUS = 3
        private const val NAV_EVENT_TYPE_STATE = 4
        private const val NAV_EVENT_TYPE_CURRENT_POSITION = 5
    }
}