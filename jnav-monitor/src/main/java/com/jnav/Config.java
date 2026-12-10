package com.jnav;

/**
 * Settings come from environment variables (Docker-friendly) or -D system properties,
 * with defaults that work for a local run. Example: SITE_LAT=39.0465 or -DSITE_LAT=39.0465
 */
public final class Config {

    private Config() {}

    public static String str(String key, String def) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) v = System.getenv(key);
        return v == null || v.isBlank() ? def : v.trim();
    }

    public static int integer(String key, int def) { return Integer.parseInt(str(key, Integer.toString(def))); }

    public static double dbl(String key, double def) { return Double.parseDouble(str(key, Double.toString(def))); }

    public static boolean bool(String key, boolean def) { return Boolean.parseBoolean(str(key, Boolean.toString(def))); }

    // ---- field site (default: an open field near Fort Wright, Kentucky) ----
    public static double siteLat() { return dbl("SITE_LAT", 39.0465); }
    public static double siteLon() { return dbl("SITE_LON", -84.5394); }
    public static double siteHeight() { return dbl("SITE_HEIGHT", 220.0); }      // ellipsoidal height, m
    public static double geoidSeparation() { return dbl("GEOID_SEP", -33.4); }   // approx. geoid height there, m

    // ---- simulator ----
    public static int roverPort() { return integer("ROVER_PORT", 5017); }
    public static int casterPort() { return integer("CASTER_PORT", 2101); }
    public static int simApiPort() { return integer("SIM_API_PORT", 8081); }
    public static String mountpoint() { return str("MOUNTPOINT", "FTWRIGHT0"); }
    public static String ntripUser() { return str("NTRIP_USER", "surveyor"); }
    public static String ntripPassword() { return str("NTRIP_PASSWORD", "fieldwork"); }
    public static boolean online() { return bool("ONLINE", true); }
    public static String celestrakUrl() { return str("CELESTRAK_URL", com.jnav.core.orbit.Constellation.CELESTRAK_GPS); }
    public static double elevationMask() { return dbl("ELEVATION_MASK", 10.0); }
    public static int rtkInitSeconds() { return integer("RTK_INIT_SECONDS", 8); }

    // ---- monitor ----
    public static int monitorPort() { return integer("MONITOR_PORT", 8080); }
    public static String receiverHost() { return str("RECEIVER_HOST", "localhost"); }
    public static String casterHost() { return str("CASTER_HOST", "localhost"); }
    public static String simApiUrl() { return str("SIM_API_URL", "http://localhost:" + simApiPort()); }
}
