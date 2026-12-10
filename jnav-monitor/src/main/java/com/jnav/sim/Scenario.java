package com.jnav.sim;

/** Field situations a surveyor actually runs into. Switchable live through the simulator API. */
public enum Scenario {
    NORMAL("Open sky, radio link to the base is good"),
    CANOPY("Walking under tree canopy: the south-west sky below 55 degrees is blocked"),
    RADIO_LOSS("Correction link to the base is down (radio out of range / cellular dead zone)"),
    MULTIPATH("Working next to a metal building: reflected signals, RTK keeps dropping to float"),
    BASE_SETUP_ERROR("Base set up over the wrong point: it broadcasts coordinates 1.8 m off"),
    SPOOFING("Spoofed GNSS signals: fake, uniformly strong satellites drag the position away");

    private final String description;

    Scenario(String description) { this.description = description; }

    public String description() { return description; }
}
