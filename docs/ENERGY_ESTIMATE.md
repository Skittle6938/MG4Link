# Energy estimate sent to Google Maps: follow-up

Last update: 11 December 2026. Main issue: #14 (also #19 model, #20 chargers, #92 battery at arrival).

This file tracks, over time, how MG4Link feeds Google Maps' "battery at arrival" forecast: what is sent, the current figures, every decision and the trips they rest on. Update it with each change to the model or to the start reserve.

## 1. Principle

- MG4Link does not work out the energy of a route. It describes the car to Maps (the vehicle energy model, sensor 23) and Google's servers compute the forecast stretch by stretch, with the speed they expect there (traffic included) and the climb.
- On the phone, Maps reads only the energy left (field 1.3) and the capacity (1.4). The rest goes to Google: air density, temperature, A (rolling), C (air), auxiliary power table, charging curve. There is no "losses" field.
- **Calibration rule**: the only truth is the arrival announced by Maps against the real arrival, on several drivers and trips of 30 km or more. Never drop fields, never refit on the internal model alone (the mistake of 2.2.6).
- A slightly pessimistic forecast is preferred to an optimistic one.

## 2. Current state

### Model (`Mg4MapsEnergyModel`)

| Parameter | Value | Note |
|---|---|---|
| Rolling A | mass × 9.81 × 0.0102 | under 20 °C divided by max(0.55, 0.72 + 0.0187 × (T − 5)); from 20 to 35 °C lowered by 0.8 % per °C (ISO 28580) |
| Air C | 0.445 at 20 °C | Cd 0.287 × 2.36 m², follows the air density |
| Battery to wheels | 0.88 | A and C are sent divided by 0.88 |
| Electronics | 400 W | climate off |
| Heating, no heat pump (Standard, Comfort) | 2500 / 1800 / 900 W at −10 / 0 / 10 °C | electronics included |
| Heating, heat pump (other versions) | 1800 / 1100 / 600 W at −10 / 0 / 10 °C | the same divided by an estimated COP of 1.5 / 2 / 2.5 |
| A/C when hot | 800 / 1200 W at 30 / 35 °C | same for all; only while the A/C itself is on |

### Start reserve (`StartReserve`, `DriveStart`)

Energy taken off field 1.3 when the car is switched on: bringing the cabin and the battery to temperature costs about the same whatever the trip.

- Whole reserve: 300 Wh + cabin while the climate is on (heating 75 Wh/°C with a heat pump, 112.5 Wh/°C without one, Standard and Comfort; cooling 15 Wh/°C, A/C on only) + battery under 5 °C (100 Wh/°C), capped at 3500 Wh. Where the cabin and pack temperatures cannot be read, the outside temperature stands in for both, with a 21 °C setpoint.
- It is spent over 15 km or 15 minutes, whichever comes first.
- With guidance on, only the part the route spends is set aside (distance ÷ 15 km), and less under 5 km: (d/15) × (d/5)².
- Switched on again within 30 minutes: share = min(1 − minutes on in the last 30 ÷ 30, share left at the stop + minutes off ÷ 30).
  - 30 minutes of driving: nothing. 15 minutes of driving: half, also 15 minutes later. A 5 minute trip 15 minutes ago: 83 %.
  - The second term is a cap: a stop gives back at most 1/30 of the reserve per minute. 15 minutes of driving then a 1 minute stop give 3 %, not 50 %.
- The share is spent at the pace of the whole (a half is gone in 7.5 km or 7.5 minutes).
- Not seen for more than 30 minutes: a new drive, the whole reserve, temperatures read again.
- The app or the head unit restarting on the road: the drive goes on.

### What the app keeps

One small file (`files/drive_start`): when the car was last seen, whether the head unit had announced its shutdown, the start and share of the leg in progress, the odometer, the temperatures at the drive's start, the legs of the last half hour (8 at most). Written on the shutdown signal and every 2 minutes at most; nothing in the first minute (a parked head unit boots for some 15 s now and then). An SWI69 head unit's clock restarts from 2019 at each boot and is set about 27 s later: the app waits up to 20 s for it and writes nothing by a clock that is not set.

### Battery at arrival shown by MG4Link (#92)

(energy left − start reserve − (A + C·v²)/0.88 × distance − auxiliaries × time) ÷ capacity, with v = distance ÷ time left (capped at 140 km/h). MG4Dash shows the same figure.

## 3. History

### October and early November: first versions

| Date | Version | Change |
|---|---|---|
| 4 Oct | v1.4 | Basic message: energy left and capacity from the state of charge |
| 29 Oct | 2.2.0-beta5 to 9 | First full model, choice of the message format |
| 31 Oct | 2.2.1-beta18/20 | Wheel force taken from MG4Dash's consumption map (trial) |
| 1 Nov | 2.2.1-beta26/29 | Own model (A, C, temperature, climate), 95 % state of health by default |
| 3 Nov | 2.2.2-beta5 | Model on by default, sent again when the climate changes |
| 13 Nov | 2.2.5-beta12 | The car always declared electric |
| 14 Nov | 2.2.5-beta18 | Cd 0.287 instead of 0.27, air density by temperature: cold motorway less underestimated |
| 14 Nov | 2.2.5-beta19 | Energy type and connectors in the right fields (#20): chargers in Maps |
| ~15 Nov | 2.2.5-beta23 | Reference: rolling 0.0095, full message |

### 15 to 17 November: the 2.2.6 mistake, then the drivetrain efficiency

- 15 Nov, 2.2.5-beta24 to 2.2.6: rolling 0.011 (+16 %) and fields dropped at the same time, fitted on the internal model of four trips. Maps about 4 points too optimistic on a 10 % trip. Two changes at once: nothing proven.
- 16 Nov, 2.2.7-beta2/3: back to the message and rolling of beta23. Maps still 10 to 15 % too optimistic on daily trips.
- 17 Nov, 2.2.7-beta16: A and C +2 % (0.0097, 0.424), from the measured energy of the long trips of #14. Measured state of health used from 3 samples on.
- 17 Nov, 2.2.7-beta17: A and C sent divided by 0.88 (+13.6 %). The efficiency was sent nowhere, which matched "10 to 15 % too optimistic".

### 17 November: the start reserve

Maps against ABRP, 13 °C, leaving at 89 %, a 51 kWh car:

| Distance | Maps arrival | ABRP arrival | Target | Gap |
|---|---|---|---|---|
| ~25 km | 83 % | 80 % | 81 % | 3 points |
| ~75 km | 66 % | 62 % | 64 % | 4 points |
| ~190 km, motorway | 6 % | 3 % | 4 % | 3 points |

- The gap is the same whatever the distance: a fixed energy per trip is missing (start-up, heating), not a percentage.
- A 0.9 kWh reserve fading over 15 km (beta18), then a reserve by temperature, worked out from the outside temperature alone, fading over 15 km or 15 minutes.
- 2.2.7-beta19 published: the climate state counts for as long as the reserve lasts.

### 19 to 26 November: short trips and +5 %

- 19 Nov: trips under 5 km lost about 2 points to the reserve. 2.2.7-beta27 sets aside only the share of the guided route.
- 24 Nov: a rain correction (rolling raised by wiper state) was studied and dropped, the wipers are not readable from the head unit. A wind correction was ruled out (wind direction unknown).
- 24 Nov: A and C +5 % (0.0102, 0.445): on six trips the forecast ÷ real ratio was 0.96 on average.
- 25 Nov, 2.2.8-beta3: +5 % and a smaller reserve under 5 km. A move to +2 % was considered, then cancelled on 26 Nov: +5 % stays.

### December

| Date | Decision | Version |
|---|---|---|
| 4 Dec | MG4Link's battery at arrival = the Maps model at the average speed (#92) | 2.2.8-beta28 |
| 10 Dec | First hot trip received on #14: Maps far too pessimistic | 2.3.1-beta1 |
| 11 Dec | Cooling part of the reserve: 50 to 15 Wh/°C | main |
| 11 Dec | Rolling lowered when warm; A/C rows only while the A/C is on; the A/C state really read (before, it answered on no MG4) | main |
| 11 Dec | Temperatures still empty at the start are asked again | main |
| 11 Dec | Drive kept across restarts, written on the shutdown signal, nothing during 15 s boots | main |
| 11 Dec | Reserve by the time on in the last 30 minutes, with the cap | main (b5e3bb95) |
| 11 Dec | Heating part of the reserve × 1.5 without a heat pump (Standard, Comfort), unchanged for the others | main |

## 4. Measures

Only trips of 30 km or more count. Forecast ÷ real: the battery drop announced by Maps divided by the real drop (under 1: Maps optimistic).

| Date | Version | Car | km | Temp. | Conditions | Maps | Real | Forecast ÷ real |
|---|---|---|---|---|---|---|---|---|
| 13 Nov | 2.2.5-beta14 | 64 kWh | 49.5 | 1 to 4 °C | | 65 % | 61.4 % | ~0.81 |
| 14 Nov | 2.2.5-beta14 | 64 kWh | 31.5 | −1 to 2 °C | | 35 % | 32.7 % | ~0.81 |
| 17 Nov | 2.2.7-beta19 | 64 kWh | 76.4 | 13 to 14 °C | | 57 % | 58 % | 1.04 |
| 18 Nov | 2.2.7-beta19 | 64 kWh | 30.6 | 11 to 12 °C | headwind | 29 % | 28.3 % | 0.95 |
| 19 Nov | 2.2.7-beta27 | 64 kWh | 33.6 | 11 to 18 °C | dry | 61 % | 60.5 % | 0.95 |
| 21 Nov | 2.2.7-beta27 | 64 kWh | 30.2 | 6 to 9 °C | heating, +118 m | 68 % | 67.8 % | 0.98 |
| 22 Nov | 2.2.7-beta27 | 64 kWh | 31.9 | 7 to 9 °C | 17 km at 110-130 km/h | 29 % | 28.5 % | 0.96 |
| 23 Nov | 2.2.7-beta27 | 64 kWh | 42.5 | 7 to 10 °C | rain and wind | 14 % | 12.1 % | 0.89 |
| 24 Nov | 2.2.8-beta2 | 64 kWh | 44.1 | 5 to 7 °C | dry, heating | 57 % | 56.7 % | 0.98 |
| 25 Nov | 2.2.8-beta2 | 64 kWh | 36.0 | 4 to 5 °C | dry, −74 m | 11 % | 11.9 % | 1.08 |
| 26 Nov | 2.2.8-beta3 | 64 kWh | 42 | 5 to 9 °C | drizzle, heating | 18 % | 17 % | ~0.94 |
| 10 Dec | 2.3.1-beta1 | 51 kWh | 125 | 29 to 35 °C | climate on | 8 % | 17.6 % | far too pessimistic |

- Cold trips (one 64 kWh car, −1 to 19 °C): the current model matches the measured energy (mean ratio 1.00).
- Hot trip of 10 Dec: 16.7 kWh measured for 19.7 modelled (138 Wh/km around 100 km/h for 169). With the changes of 11 Dec: 19.1 kWh (18.2 if its A/C was off). Heat and a different car cannot be told apart yet.
- A/C power measured by ADAC: 1.3 to 1.5 kW at 35 °C, so the 800 / 1200 W rows stay.
- Start reserve checked on a car on 11 Dec: 94 % set aside after a 27 minute stop, 62 % after a 4 minute stop (48 % was left), the whole after 75 minutes.

## 5. Open points

- 3 to 5 points left on the motorway in hot weather: waiting for more warm trips on #14.
- A/C state read as "on": not yet seen in a car's log.
- A phone that connects late after the start: the drive begins at the first reading of the car. Lead: count from the head unit's boot.
- Reserve figures are theoretical except 0.9 kWh at 13 °C, which was measured on a car without a heat pump and is now 1.2 kWh there: to be checked this winter.
- Sustained 130 km/h and trips of 150 km or more: no trip file yet.
- Idea kept aside: an advanced setting of a few percent for users who want to tune it.

## 6. Reporting a trip, checking on a car

For each trip of 30 km or more: version, date, km, kind of road, temperature, climate, % at the start, % announced by Maps at the start, real % at arrival. The trip file is enough when trip recording is on. The model written in a file is that of its version: recompute before comparing.

On the car (writes one line in the app's log file, `HUR_Log_*`):

```
adb shell am broadcast -a com.allgo.app.androidauto.MAPS_MODEL_TEST -n com.allgo.app.androidauto/com.andrerinas.openheadunit.vehicle.MapsModelTestReceiver --ei ac -1
```

Expected line: `start reserve ..Wh at climate= ac= set= cabin= outside= pack= share=NN%`. The `MG4Link drive start:` lines say what the app decided at each start.
