package com.jnav;

import com.jnav.monitor.MonitorApp;
import com.jnav.sim.FieldSimulator;

import java.util.concurrent.CountDownLatch;
import java.util.logging.ConsoleHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

/**
 * Entry point.
 *   java -jar jnav-monitor.jar demo        simulator + monitor in one process (quickest start)
 *   java -jar jnav-monitor.jar simulator   only the field simulator (base, caster, rover)
 *   java -jar jnav-monitor.jar monitor     only the monitor (point it at a simulator or a real receiver)
 */
public final class App {

    public static void main(String[] args) throws Exception {
        System.setProperty("java.util.logging.SimpleFormatter.format", "%1$tT %4$-7s %3$s - %5$s%n");
        Logger root = Logger.getLogger("");
        for (var h : root.getHandlers()) root.removeHandler(h);
        ConsoleHandler ch = new ConsoleHandler();
        ch.setFormatter(new SimpleFormatter());
        ch.setLevel(Level.INFO);
        root.addHandler(ch);

        String mode = args.length > 0 ? args[0].toLowerCase() : "demo";
        FieldSimulator sim = null;
        MonitorApp monitor = null;
        switch (mode) {
            case "simulator", "sim" -> { sim = new FieldSimulator(); sim.start(); }
            case "monitor" -> { monitor = new MonitorApp(); monitor.start(); }
            case "demo" -> {
                sim = new FieldSimulator(); sim.start();
                monitor = new MonitorApp(); monitor.start();
            }
            default -> {
                System.err.println("Usage: java -jar jnav-monitor.jar [demo|simulator|monitor]");
                System.exit(2);
            }
        }
        FieldSimulator s = sim;
        MonitorApp m = monitor;
        CountDownLatch stop = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { if (m != null) m.close(); if (s != null) s.close(); } catch (Exception ignored) { }
            stop.countDown();
        }));
        stop.await();
    }
}
