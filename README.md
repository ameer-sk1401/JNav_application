# JNav Monitor — GNSS receiver & RTK integrity monitor (with a field simulator)

A plain-Java 21 application that does what a surveyor's **data collector** does with a GNSS receiver: connects to the receiver over TCP, reads its NMEA position stream, logs in to an **NTRIP** caster, forwards **RTCM** corrections to the receiver, and shows the solution live. On top of that it runs **integrity checks** that catch the field problems that quietly ruin survey work: lost RTK, stale corrections, poor satellite geometry, a base set up over the wrong point, and signs of GNSS **spoofing**.

Because there is no real receiver to plug in, the project includes a **field simulator**. It plays a base station, an NTRIP caster and a rover that a surveyor carries around a job site near Fort Wright, Kentucky. The rover sees the **real GPS sky** for that place and time (orbits from CelesTrak's free satellite data). Field problems (tree canopy, radio loss, multipath, base set-up error, spoofing) can be switched on live from the dashboard.

![Dashboard during the CANOPY scenario](docs/dashboard.png)

*The dashboard during the canopy scenario: RTK has dropped to float, two satellites in the south-west are blocked (grey on the sky plot), and two alerts are active.*

---

## Contents

1. [The idea](#1-the-idea)
2. [Planning: scope and decisions](#2-planning-scope-and-decisions)
3. [Architecture](#3-architecture)
4. [Tools and protocols](#4-tools-and-protocols)
5. [What we built, step by step](#5-what-we-built-step-by-step)
6. [How to run it](#6-how-to-run-it)
7. [How to deploy it](#7-how-to-deploy-it)
8. [Configuration](#8-configuration)
9. [Testing](#9-testing)
10. [What we achieved (measured results)](#10-what-we-achieved-measured-results)
11. [Limitations and honest notes](#11-limitations-and-honest-notes)
12. [What I would build next](#12-what-i-would-build-next)
13. [Project layout](#13-project-layout)

---

## 1. The idea

**Problem.** In RTK surveying, a receiver can report a centimetre-level "RTK FIXED" solution that is still wrong. If the base station was set up over the wrong point, every rover point shifts by the same error while the receiver keeps saying everything is fine. Other failures are easier to see but still waste a day's work: corrections drop when the radio or cellular link fails, satellites disappear under trees, reflections near buildings keep breaking the fix, and spoofed signals can drag the position away.

**Idea.** Build the piece of software that sits between the surveyor and the receiver, the role of a data collection app, and give it a second job: **watch the receiver and the correction stream continuously and raise clear alerts** the moment the data stops being trustworthy.

**Why this project.** It exercises the same skills a GNSS data-collection role asks for:

| The job asks for | Where it shows up here |
| --- | --- |
| Data collection software for field devices | The monitor is a small data collector: connect, configure the stream, display, record, export |
| TCP/IP client-server networking | Receiver TCP client, NTRIP client, NTRIP caster server, rover TCP server, HTTP/SSE server |
| Java and design patterns | Plain Java 21: records, virtual threads, enums, strategy-like rules, builders, observer callbacks |
| Understanding of GNSS | NMEA, RTCM 3, NTRIP, fix types, DOP, orbit propagation, look angles, ECEF/ENU, spoofing indicators |
| Performance and ease of use | One-second epochs end to end, live dashboard, alerts written in plain field language |

---

## 2. Planning: scope and decisions

**Goal for a 1–2 day build:** a working end-to-end system that anyone can run on a laptop without hardware, with tests, and that is honest about what is simulated.

**Key decisions**

| Decision | Choice | Why |
| --- | --- | --- |
| Frameworks | **None.** JDK 21 only (`HttpServer`, sockets, virtual threads, `HttpClient`) | Field and device software is usually lean; zero dependencies means it builds anywhere with just a JDK, and every protocol is implemented by hand, which is the point of the exercise |
| Satellite data | **CelesTrak GP data** (free, no API key) + offline fallback | Real orbits make the sky plot and satellite counts match the real sky at the site; the fallback keeps the demo working offline |
| Orbit model | Two-body Keplerian propagation from TLE mean elements | Simple to implement and explain; accurate to about a degree for GPS over a few days, which is enough for visibility, DOP and a sky plot (SGP4 would be the upgrade) |
| Receiver protocol | **NMEA 0183** out, **RTCM 3** in, over one TCP port | This is how smart antennas and data collectors talk over Wi-Fi/Ethernet |
| Corrections | **NTRIP 1.0** caster + client, **RTCM 1005** with real framing and CRC-24Q | Shows the full correction path: base → caster → client → receiver |
| UI | One HTML page, canvas drawings, **Server-Sent Events** | Live, one-way updates without a front-end build; works offline (no map tiles or CDN) |
| Deployment | Single runnable jar, Dockerfile, docker-compose | Run locally in one command or as two containers |

**Plan (as executed)**

1. Core GNSS library: geodesy, DOP, TLE parsing, orbit propagation, NMEA writer/parser, RTCM 1005 + CRC-24Q.
2. Field simulator: base + caster, rover port, survey path, fix engine, scenarios, control API.
3. Monitor: receiver client, NTRIP client/forwarder, integrity rules, recorder/export, HTTP + SSE, dashboard.
4. Tests: unit tests for every protocol and calculation, one end-to-end test over real sockets.
5. Run every scenario, record results, write this README.

---

## 3. Architecture

```mermaid
flowchart LR
    subgraph SIM["Field simulator (simulator mode)"]
        CT["CelesTrak GPS orbits\n(or nominal fallback)"] --> SKY["Sky model\nKepler propagation, az/el, DOP"]
        BASE["Base station\nRTCM 1005 every second"] --> CASTER["NTRIP caster\n:2101 /FTWRIGHT0"]
        SKY --> ROVER["Rover receiver\nsurvey path + fix engine"]
        ROVER --> RPORT["Rover data port :5017\nNMEA out / RTCM in"]
        API["Control API :8081\nscenarios + state"]
    end

    subgraph MON["JNav Monitor (monitor mode)"]
        NC["NTRIP client"] -- "RTCM bytes" --> RC["Receiver client"]
        RC --> ASM["Epoch assembler\nGGA+RMC+GSA+GSV"]
        NC -- "1005 base position" --> INT["Integrity monitor\n10 rules"]
        ASM --> INT
        ASM --> REC["Session recorder\nCSV / KML"]
        INT --> WEB["HTTP :8080\nREST + SSE + dashboard"]
        REC --> WEB
    end

    CASTER -- "ICY 200 OK + RTCM stream" --> NC
    RPORT -- "NMEA sentences" --> RC
    RC -- "RTCM forwarded" --> RPORT
    WEB -- "scenario switch (proxy)" --> API
    USER(("Browser")) --> WEB
```

**How data flows each second**

1. The **base** encodes its antenna position as RTCM message 1005, wraps it in an RTCM frame with a CRC-24Q, and pushes it to the **caster**.
2. The caster sends the frame to every authenticated NTRIP subscriber, which here is the **monitor's NTRIP client**.
3. The NTRIP client **forwards the raw bytes to the rover** over the receiver TCP link, exactly as a data collector forwards corrections. It also decodes 1005 itself to learn the base position.
4. The **rover** de-frames the RTCM, checks the CRC, and records when the last correction arrived and which base coordinates it announced.
5. The rover computes its epoch: which satellites are above the horizon at its location right now, which are blocked, signal strength, DOP, and the solution type from the **fix engine** (satellites, PDOP, correction age, RTK initialization time, scenario). It then writes GGA, RMC, GSA and GSV sentences to the monitor.
6. The **monitor** validates every NMEA checksum, groups the sentences into one epoch, runs the **integrity rules**, records the epoch, and pushes a status update to every open browser over **SSE**.

The two halves only talk through real network protocols, so the monitor can be pointed at a real receiver and a real NTRIP caster without code changes (see [section 6.4](#64-using-a-real-receiver-or-caster)).

---

## 4. Tools and protocols

### Technology

| Tool | Used for |
| --- | --- |
| **Java 21** | Everything. Records for messages, `switch` expressions, **virtual threads** for every socket connection |
| `java.net.ServerSocket` / `Socket` | Rover data port, NTRIP caster, receiver client, NTRIP client |
| `com.sun.net.httpserver.HttpServer` | Monitor REST API + SSE + static dashboard; simulator control API |
| `java.net.http.HttpClient` | Download orbits from CelesTrak; dashboard → simulator proxy |
| HTML + Canvas + `EventSource` | Dashboard: track plot, sky plot, alerts; no build step, no external libraries |
| Bash `build.sh` | Compile, test and package with only `javac`/`jar` |
| Docker / docker-compose | Container images and a two-container deployment |

### Protocols and formats

**NMEA 0183** — the text sentences every GNSS receiver can output. Each is `$` + comma-separated fields + `*` + a two-hex-digit checksum (XOR of every character between `$` and `*`).

| Sentence | What it carries | Used for |
| --- | --- | --- |
| `GGA` | UTC time, lat/lon, **fix quality**, satellites used, HDOP, altitude, geoid separation, **correction age**, base station ID | Main position + solution type |
| `RMC` | Time, validity, position, speed, course, date, mode (A/D/F/R) | Speed and date |
| `GSA` | PRNs used in the solution, PDOP/HDOP/VDOP | Geometry |
| `GSV` | Satellites in view: PRN, elevation, azimuth, SNR (4 per sentence) | Sky plot, spoofing check |

Fix quality in GGA: `0` no fix, `1` standalone (metres), `2` DGPS (sub-metre), `4` **RTK fixed** (centimetres), `5` RTK float (decimetres).

**RTCM 3** — the binary standard for differential corrections. Frame = `0xD3` preamble, 6 reserved bits + 10-bit length, payload, **CRC-24Q** (3 bytes). We implement **message 1005** (Stationary RTK Reference Station ARP): message number, station ID, constellation flags and the antenna position in ECEF at 0.1 mm resolution (152 bits = 19 bytes). A real base also sends observation messages (MSM); those are outside this project's scope (see [Limitations](#11-limitations-and-honest-notes)).

**NTRIP** (Networked Transport of RTCM via Internet Protocol) — how corrections travel over the internet. A **caster** publishes **mountpoints**; a client sends an HTTP-like request with Basic authentication and receives a continuous binary stream:

```
GET /FTWRIGHT0 HTTP/1.0
User-Agent: NTRIP JNavMonitor/1.0
Authorization: Basic c3VydmV5b3I6ZmllbGR3b3Jr

ICY 200 OK
<binary RTCM stream...>
```

`GET /` returns the **source table** (list of mountpoints); a wrong password returns `401 Unauthorized`.

**CelesTrak GP data** — free orbital elements for active satellites, no account or key: `https://celestrak.org/NORAD/elements/gp.php?GROUP=gps-ops&FORMAT=tle`. The simulator downloads it once at start-up and never polls repeatedly. **TLE** (two-line element set) lines carry inclination, RAAN, eccentricity, argument of perigee, mean anomaly, mean motion and the epoch, each line protected by a mod-10 checksum.

**Server-Sent Events** — one long-lived HTTP response (`text/event-stream`) the server writes events into (`event: status`, `event: alert`). The browser's `EventSource` reconnects automatically. Chosen over WebSockets because updates only flow server → browser.

### GNSS concepts used

- **ECEF / geodetic / ENU:** satellites and the base position are in Earth-centred XYZ (ECEF); people work in latitude/longitude/height; local offsets (rover relative to base) are East-North-Up metres. `Geo.java` converts between them on the WGS84 ellipsoid.
- **Look angles:** satellite ECEF minus receiver ECEF, rotated into ENU, gives azimuth and elevation. Satellites below the **elevation mask** (10°) are ignored.
- **GMST:** converts orbit positions from the inertial frame to Earth-fixed by Earth's rotation angle.
- **DOP (dilution of precision):** from the geometry matrix of line-of-sight unit vectors, `Q = (HᵀH)⁻¹`; PDOP = √(qE+qN+qU). Satellites clustered in one part of the sky → high DOP → poor accuracy.
- **RTK:** the rover uses the base's corrections to reach centimetre accuracy, but only after an **initialization** period, with enough satellites, good geometry and fresh corrections. RTK positions are **relative to the coordinates the base announces**, which is why a wrong base set-up shifts everything.
- **Spoofing indicators:** real satellites' signal strengths vary with elevation; spoofed signals from one transmitter often arrive equally strong. Spoofing also produces physically impossible jumps.

---

## 5. What we built, step by step

### Step 1 — Geodesy and geometry (`core/geo`)

- `Geo.toEcef` / `Geo.toLla`: WGS84 conversions (iterative latitude, converges below 1 mm).
- `Geo.ecefDeltaToEnu` / `enuToEcefDelta`, `Geo.offset`, `Geo.enuOf`: move between global and local frames; used to walk the rover around the base and to plot the track.
- `Geo.lookAngle`: azimuth/elevation/range from an observer to a satellite.
- `Dop.compute`: builds `HᵀH`, inverts it with Gauss-Jordan elimination, returns PDOP/HDOP/VDOP.

### Step 2 — Satellites (`core/orbit`)

- `Tle.parse` / `parseAll`: reads the fixed-column TLE format, validates both line checksums, extracts the GPS **PRN** from the satellite name (`GPS BIIR-2 (PRN 13)`).
- `KeplerPropagator.positionEcef`: mean motion → semi-major axis, solves **Kepler's equation** with Newton iteration, computes the true anomaly and radius, rotates by argument of perigee, inclination and RAAN, then by **GMST** into ECEF.
- `Constellation.load`: downloads CelesTrak's GPS group; if that fails, builds a **nominal 24-satellite GPS constellation** (6 planes × 4 slots, 55° inclination, ~12-hour orbits).
- `SkyView.visible`: the satellites above the mask for a location and time.

### Step 3 — Receiver messages (`core/nmea`)

- `Nmea`: records `Gga`, `Rmc`, `Gsa`, `Gsv`; writers that format coordinates as `ddmm.mmmmmmm` (7 decimals of a minute ≈ 0.2 mm) and append the checksum; `gsvGroup` splits satellites into sentences of four.
- `NmeaParser`: checksum first, then fields; any malformed input returns `Optional.empty()` instead of throwing, because live streams always contain some garbage.

### Step 4 — Corrections (`core/rtcm`)

- `Rtcm.crc24q`: the RTCM CRC (polynomial `0x1864CFB`), verified against the standard check value `0xCDE703`.
- `Rtcm.encode1005` / `decode1005`: bit-level writer/reader (MSB first, two's-complement 38-bit coordinates).
- `Rtcm.frame` and `Rtcm.Framer`: wraps payloads and **incrementally de-frames a byte stream**, resynchronising after noise and rejecting frames with bad CRCs or non-zero reserved bits.

### Step 5 — The field simulator (`sim`)

- `SurveyPath`: the surveyor's day on site, relative to the base: occupy a control point, then walk the four corners of a lot at **1.3 m/s**, holding the pole still for **12 s** on each point.
- `NtripCaster`: accepts connections on `:2101`, answers the source table, checks Basic auth, replies `ICY 200 OK` and streams frames to every subscriber.
- `RoverReceiverPort`: TCP server on `:5017`; broadcasts NMEA each epoch and reads RTCM sent back by the client, decoding 1005 and recording correction time and base coordinates.
- `FixEngine`: decides the solution like a receiver would:

  | Condition | Result |
  | --- | --- |
  | < 4 satellites | NO FIX |
  | corrections ≤ 5 s old, ≥ 6 satellites, PDOP ≤ 3.5 | RTK FLOAT, then **RTK FIXED** after the init time (default 8 s) |
  | corrections 5–15 s old | RTK FLOAT |
  | corrections 15–60 s old | DGPS |
  | no or older corrections | STANDALONE |
  | spoofing | STANDALONE (RTK cannot survive) |

- `FieldSimulator`: every second, the base broadcasts; the rover takes its true position from the path, computes the real sky, applies the active **scenario**, chooses the fix, adds noise sized to the fix type, and writes NMEA. The reported position includes the error between the coordinates the base announced and where it really is, which is how a base set-up blunder propagates in real RTK.
- `Scenario` + control API (`:8081`):

  | Scenario | What the simulator does |
  | --- | --- |
  | `NORMAL` | Open sky, corrections every second |
  | `CANOPY` | Blocks the south-west sky below 55°, weakens low satellites |
  | `RADIO_LOSS` | Base stops sending corrections |
  | `MULTIPATH` | Noisy signal strength, fix randomly drops to float, larger errors |
  | `BASE_SETUP_ERROR` | Base announces coordinates **1.80 m** away from where it is |
  | `SPOOFING` | All satellites equally strong (51 dB-Hz); position pulled north at 3 m/s, then a 250 m jump after 20 s |

### Step 6 — The monitor (`monitor`)

- `ReceiverClient`: connects to the receiver, reconnects with **exponential backoff** (1 s → 10 s), validates and parses lines, and exposes `write()` so corrections can be sent back on the same socket.
- `NtripClient`: NTRIP login, header parsing, binary streaming, forwarding to the receiver, 1005 decoding, reconnect on silence (30 s read timeout) or disconnect.
- `Epoch.Assembler`: groups GGA/RMC/GSA/GSV of one second into an `Epoch`.
- `IntegrityMonitor`: ten rules, each raising an alert once when it starts and clearing it once when it ends (no alert spam):

  | Rule | Fires when | Severity |
  | --- | --- | --- |
  | `SOLUTION` | Not RTK fixed (message depends on float/DGPS/standalone/no fix) | Info → Critical |
  | `LOW_SATS` | Fewer than 6 satellites used | Warning |
  | `HIGH_PDOP` | PDOP above 4 | Warning |
  | `CORRECTION_AGE` | GGA correction age above 10 s | Warning |
  | `NTRIP` | Caster not streaming, or silent for more than 5 s | Warning |
  | `BASE_MOVED` | Base coordinates (RTCM 1005) change by more than 0.5 m during the session | **Critical** |
  | `POSITION_JUMP` | Implied speed above 15 m/s between epochs (held 30 s) | **Critical** |
  | `UNIFORM_SNR` | ≥ 6 satellites whose SNR spread is below 1 dB-Hz | **Critical** |
  | `RECEIVER_OFFLINE` | No receiver connection | Critical |
  | `NMEA_CHECKSUM` | Corrupted sentences in the last 10 s | Warning |

- `SessionRecorder`: keeps up to 20,000 epochs; exports **CSV** (for spreadsheets/QA) and **KML** (opens in Google Earth).
- `MonitorApp`: wires everything; HTTP endpoints, SSE broadcasting, 1 Hz housekeeping, and a proxy so the dashboard can switch simulator scenarios.

### Step 7 — The dashboard (`resources/web/index.html`)

A single page fed by SSE: solution badge (colour per fix type), satellites, DOP, correction age, speed, RTK-fixed percentage, position, decoded base station, link counters, a **track plot** relative to the base (coloured by fix type), a **sky plot** (used / tracked / blocked), active alerts, an alert log, scenario buttons and export links.

### Step 8 — Tests, packaging, containers

`build.sh` compiles with `javac`, runs the test suite and builds `target/jnav-monitor.jar`. The Dockerfile builds inside a JDK image and runs on a JRE image as a non-root user; docker-compose runs the simulator and monitor as separate containers.

---

## 6. How to run it

### 6.1 Requirements

- **JDK 21** (Temurin, Oracle, Corretto…). Nothing else.
- Internet is optional: with it, the simulator uses live GPS orbits; without it, the nominal constellation.

### 6.2 Quick start (one process)

```bash
./build.sh                                  # compile + unit tests + jar
java -jar target/jnav-monitor.jar demo      # simulator + monitor together
```

Open **http://localhost:8080**. Within about 10 seconds the badge goes STANDALONE → RTK FLOAT → **RTK FIXED** as corrections start flowing and the rover "initializes". Click the scenario buttons on the right and watch the badge, sky plot, track and alerts react.

On Windows, run the build commands from Git Bash or WSL; or compile with the same `javac`/`jar` commands shown in `build.sh`.

### 6.3 Two processes (like the field)

```bash
java -jar target/jnav-monitor.jar simulator       # terminal 1: base, caster, rover
java -jar target/jnav-monitor.jar monitor         # terminal 2: data collector + dashboard
```

Useful endpoints:

| URL | What |
| --- | --- |
| `http://localhost:8080/` | Dashboard |
| `GET  http://localhost:8080/api/status` | Current status as JSON |
| `GET  http://localhost:8080/api/stream` | Live SSE stream |
| `GET  http://localhost:8080/api/alerts` | Alert history |
| `GET  http://localhost:8080/api/export.csv` / `.kml` | Session export |
| `GET  http://localhost:8081/api/state` | Simulator state (truth position, scenario) |
| `POST http://localhost:8081/api/scenario?name=CANOPY` | Switch scenario |

You can also talk to the simulator with standard tools:

```bash
nc localhost 5017                                       # raw NMEA from the rover
printf 'GET / HTTP/1.0\r\n\r\n' | nc localhost 2101     # NTRIP source table
```

Sample rover output (two epochs, RTK fixed): see [`docs/sample-nmea.log`](docs/sample-nmea.log)

```
$GNGGA,193037.00,3902.7845903,N,08432.3362796,W,4,07,1.0,254.982,M,-33.400,M,1.0,0101*67
$GNRMC,193037.00,A,3902.7845903,N,08432.3362796,W,0.00,0.0,101226,,,R*75
$GNGSA,A,3,10,17,13,24,14,06,07,,,,,,1.9,1.0,1.5*26
$GPGSV,2,1,07,06,20,308,39,07,17,198,40,10,84,276,50,13,40,291,45*7B
$GPGSV,2,2,07,14,22,079,38,17,62,050,47,24,28,146,40*41
```

### 6.4 Using a real receiver or caster

The monitor only speaks standard protocols, so it can run against real equipment:

```bash
RECEIVER_HOST=192.168.1.50 ROVER_PORT=8002 \
CASTER_HOST=rtk2go.com CASTER_PORT=2101 MOUNTPOINT=<mountpoint> \
NTRIP_USER=<your-email> NTRIP_PASSWORD=none \
java -jar target/jnav-monitor.jar monitor
```

- The receiver must output GGA/RMC/GSA/GSV on a TCP port and accept RTCM on the same port.
- RTK2go is a free community caster; choose a mountpoint near you from its source table.
- The base-moved check needs the caster to send message 1005 (most do).

---

## 7. How to deploy it

### Docker Compose (two containers)

```bash
docker compose up --build
# dashboard: http://localhost:8080   simulator API: http://localhost:8081
```

`simulator` exposes 8081, 5017 and 2101; `monitor` connects to it by service name and exposes 8080.

### Single container

```bash
docker build -t jnav-monitor .
docker run -p 8080:8080 -p 8081:8081 jnav-monitor            # demo mode
docker run -p 8080:8080 -e RECEIVER_HOST=... jnav-monitor monitor
```

### Any server or VM

Copy `target/jnav-monitor.jar` and run it with Java 21, for example as a systemd service:

```ini
[Service]
ExecStart=/usr/bin/java -jar /opt/jnav/jnav-monitor.jar monitor
Environment=RECEIVER_HOST=10.0.0.20 CASTER_HOST=caster.example.com MOUNTPOINT=BASE1
Restart=always
```

The image is cloud-agnostic (AWS ECS, Azure Container Apps, Kubernetes). For anything public, put the dashboard behind authentication; it has none.

---

## 8. Configuration

Every setting is an environment variable (or `-DNAME=value`).

| Variable | Default | Meaning |
| --- | --- | --- |
| `SITE_LAT`, `SITE_LON`, `SITE_HEIGHT` | 39.0465, -84.5394, 220 | Base station position (Fort Wright, KY area), ellipsoidal height in m |
| `GEOID_SEP` | -33.4 | Approximate geoid separation at the site (m), used for MSL altitude in GGA |
| `ONLINE` | true | Try CelesTrak for live orbits |
| `CELESTRAK_URL` | GPS group, TLE format | Orbit source |
| `ELEVATION_MASK` | 10 | Degrees |
| `RTK_INIT_SECONDS` | 8 | Time from good conditions to RTK fixed |
| `ROVER_PORT` | 5017 | Rover data port (sim listens, monitor connects) |
| `CASTER_PORT` | 2101 | NTRIP caster port |
| `MOUNTPOINT` | FTWRIGHT0 | NTRIP mountpoint |
| `NTRIP_USER` / `NTRIP_PASSWORD` | surveyor / fieldwork | NTRIP credentials |
| `SIM_API_PORT` | 8081 | Simulator control API |
| `MONITOR_PORT` | 8080 | Dashboard |
| `RECEIVER_HOST`, `CASTER_HOST` | localhost | Where the monitor connects |
| `SIM_API_URL` | http://localhost:8081 | Where the dashboard proxy sends scenario changes |

---

## 9. Testing

```bash
./build.sh          # 16 unit tests
./build.sh --full   # + end-to-end integration test (~30 s)
```

The suite is a small dependency-free runner (`src/test/java/com/jnav/AllTests.java`):

| Area | What is checked |
| --- | --- |
| NMEA | Checksum against the well-known `$GPGGA,123519,...*47` example; GGA write→parse round trip within 1 mm; RMC/GSA/GSV round trips; corrupted input rejected |
| RTCM | CRC-24Q check value `0xCDE703`; 1005 encode→frame→deframe→decode within 0.2 mm; de-framer recovers from noise and drops a corrupted frame |
| Geodesy | LLA↔ECEF round trips at three latitudes; ENU offsets; zenith and east look angles |
| DOP | Spread-out satellites give PDOP < 3; clustered satellites give PDOP > 10 |
| Orbits | TLE parsing and checksums; GPS orbit radius ≈ 26,560 km; 4–14 satellites visible over a day |
| Simulator | Walking speed and point occupation; fix engine transitions (standalone → float → fixed → float → DGPS; spoofing kills RTK) |
| Integrity | Jump, uniform SNR and base-moved alerts raise and clear correctly |
| **End to end** | Starts simulator + monitor on spare ports, waits for **RTK FIXED over real sockets**, checks NTRIP streaming and 1005 decoding, the dashboard page, the radio-loss alert, the base-moved alert and the CSV export |

Result of the last run: **17 passed, 0 failed** (16 unit + 1 end-to-end).

---

## 10. What we achieved (measured results)

A run of the packaged jar (offline orbits), switching scenarios through the API and reading the monitor's status. "Error" is the distance between the reported position and the simulator's ground truth.

| Scenario (time after switch) | Fix | Sats used / in view | Error | Alerts raised by the monitor |
| --- | --- | --- | --- | --- |
| NORMAL | RTK FIXED | 7 / 7 | **0.05 m** | none |
| CANOPY (+8 s) | RTK FLOAT | 5 / 7 | 0.71 m | `SOLUTION`, `LOW_SATS` |
| back to NORMAL (+14 s) | RTK FIXED | 7 / 7 | 0.02 m | none (all cleared) |
| RADIO_LOSS (+9 s) | RTK FLOAT | 7 / 7 | 0.95 m | `NTRIP`, `SOLUTION` |
| RADIO_LOSS (+29 s) | DGPS | 7 / 7 | 0.48 m | `NTRIP`, `SOLUTION`, `CORRECTION_AGE` |
| back to NORMAL (+14 s) | RTK FIXED | 7 / 7 | 0.02 m | none |
| **BASE_SETUP_ERROR (+4 s)** | **RTK FIXED** | 7 / 7 | **1.81 m** | **`BASE_MOVED`** |
| SPOOFING (+2 s) | STANDALONE | 7 / 7 | 7.5 m | `SOLUTION`, **`UNIFORM_SNR`** |
| SPOOFING (+19 s) | STANDALONE | 7 / 7 | 55.8 m | `SOLUTION`, `UNIFORM_SNR` |
| SPOOFING (+22 s) | STANDALONE | 7 / 7 | 257.7 m | `SOLUTION`, `UNIFORM_SNR`, **`POSITION_JUMP`** ("jumped 249 m in 1 s") |
| back to NORMAL (+35 s) | RTK FIXED | 7 / 7 | 0.02 m | none |

**What this shows**

- **The monitor catches the error the receiver cannot see.** With a base set-up error the receiver still reports RTK FIXED, but every point is 1.81 m off. Only the `BASE_MOVED` rule flags it, within seconds.
- **Spoofing is flagged long before the big jump.** `UNIFORM_SNR` fires within 2 seconds, while the position is only 7.5 m off; `POSITION_JUMP` confirms it when the spoofer jumps 249 m about 20 seconds later.
- **Correction problems are explained, not just shown.** Radio loss produces a clear "no corrections for N s" alert while the solution degrades float → DGPS, and everything clears by itself when the link returns.
- **The full correction chain works over real sockets:** base → RTCM frame + CRC → NTRIP caster → NTRIP client → forwarded to the rover → decoded → RTK fixed.
- Zero external dependencies, ~2,850 lines of Java, one jar.

---

## 11. Limitations and honest notes

- **It is a simulation.** The rover does not compute positions from pseudoranges or carrier phase; it reports ground truth plus realistic noise for the chosen fix type. The value is in the protocols, the data flow and the integrity logic, which work the same against a real receiver.
- **Only RTCM 1005 is generated.** A real base also sends observation messages (MSM4/MSM7) and antenna descriptors. The monitor forwards whatever bytes the caster sends, so it works with real casters, but it only interprets 1005.
- **Orbits use two-body Kepler propagation, not SGP4.** Satellite directions are good to about a degree near the element epoch, which is fine for visibility, DOP and a sky plot.
- **GPS only.** GLONASS, Galileo and BeiDou would need their own PRN mapping and NMEA talkers.
- **Offline fallback constellation** has 24 nominal satellites, so you typically see 6–9 at once; live CelesTrak data gives about 31 real GPS satellites and 8–12 in view.
- **Not JAVAD's GREIS protocol.** JAVAD receivers have their own command language and binary messages (GREIS/JPS). This project uses the open standards (NMEA, RTCM, NTRIP) that their receivers also support.
- **Docker files were not run in the build environment** (no Docker daemon there); the jar and all tests were run.
- **Geoid separation is a single approximate value** for the site, not a geoid model.
- The dashboard has no login; keep it on a private network.

---

## 12. What I would build next

1. **GREIS support:** send GREIS commands to configure output rates and parse a few binary messages (position, time, satellite indices) from the published specification.
2. **SGP4 propagation** and multi-constellation (Galileo, GLONASS, BeiDou) with proper talker IDs.
3. **RTCM MSM decoding** to count satellites in the correction stream and compare them with the rover's satellites.
4. **Stake-out mode:** load design points (CSV), show distance and direction to the next point, and only accept a point after N RTK-fixed epochs within tolerance.
5. **Android client:** reuse the `core` package in an Android app talking to the receiver over Bluetooth.
6. **More spoofing checks:** receiver clock jumps, time vs. network time, inconsistent Doppler.
7. **Persistence:** store sessions and alerts in PostgreSQL/SQLite and add authentication to the dashboard.

---

## 13. Project layout

```
jnav-monitor/
├── build.sh                      # compile + test + package with only a JDK
├── pom.xml                       # optional Maven build / IDE import
├── Dockerfile, docker-compose.yml
├── docs/
│   ├── dashboard.png             # screenshot
│   └── sample-nmea.log           # two epochs of rover output
└── src/
    ├── main/java/com/jnav/
    │   ├── App.java              # entry point: demo | simulator | monitor
    │   ├── Config.java           # env / -D settings
    │   ├── core/
    │   │   ├── geo/Geo.java, Dop.java
    │   │   ├── orbit/Tle.java, KeplerPropagator.java, Constellation.java, SkyView.java
    │   │   ├── nmea/Nmea.java, NmeaParser.java
    │   │   ├── rtcm/Rtcm.java
    │   │   ├── Http.java, Json.java
    │   ├── sim/                  # FieldSimulator, NtripCaster, RoverReceiverPort, FixEngine, SurveyPath, Scenario
    │   └── monitor/              # MonitorApp, ReceiverClient, NtripClient, Epoch, IntegrityMonitor, SessionRecorder
    ├── main/resources/web/index.html
    └── test/java/com/jnav/AllTests.java
```
