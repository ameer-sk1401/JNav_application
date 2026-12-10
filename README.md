# JNav Monitor

**A GNSS receiver and RTK integrity monitor in plain Java 21, with a field simulator so it runs without hardware.**

It works like a surveyor's data collector: it reads a receiver's NMEA stream over TCP, pulls RTK corrections from an NTRIP caster, forwards them to the receiver, and shows the solution live. While it runs, it watches for problems that quietly ruin field work: lost RTK, stale corrections, poor satellite geometry, a base set up over the wrong point, and GNSS spoofing.

![JNav Monitor dashboard](jnav-monitor/docs/dashboard.png)

## Highlights

- **Real protocols, implemented by hand:** NMEA 0183, RTCM 3 (message 1005, CRC-24Q), NTRIP caster and client, Server-Sent Events.
- **Real sky:** satellite positions come from free CelesTrak GPS orbit data, propagated in Java for the job site's location and time (with an offline fallback).
- **Field simulator:** a base station, a caster and a rover walking a survey lot. Switch scenarios live: tree canopy, radio loss, multipath, base set-up error and spoofing.
- **Integrity alerts:** 10 rules. One catches a base set-up error that shifts every point by 1.81 m while the receiver still reports RTK FIXED. Another flags spoofing within 2 seconds.
- **Zero dependencies:** one jar, 17 passing tests including an end-to-end test over real sockets, plus Docker and docker-compose files.

## Quick start

Requires **Java 21**.

```bash
cd jnav-monitor
./build.sh                                   # compile, test, package
java -jar target/jnav-monitor.jar demo       # simulator + monitor
```

Open **http://localhost:8080**. The rover reaches RTK FIXED in about 10 seconds; use the scenario buttons to trigger field problems.

## Documentation

The full write-up is in **[jnav-monitor/README.md](jnav-monitor/README.md)**. It covers the idea, architecture, protocols, a step-by-step build, deployment, configuration, test coverage, measured results and limitations.

## Tech

Java 21 (virtual threads, records) · TCP sockets · JDK HTTP server · NMEA 0183 · RTCM 3 · NTRIP · CelesTrak TLE · HTML Canvas · Docker

---

Built by **Ameer Shaik** · The simulator replaces real receivers for demonstration; the monitor itself speaks standard protocols and can connect to real equipment.
